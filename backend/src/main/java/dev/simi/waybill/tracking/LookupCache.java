package dev.simi.waybill.tracking;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

import tools.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The public lookup's answers, cached in Redis as the response JSON per number
 * (architecture.md, "Cache"). Scans invalidate after their commit; the TTL only bounds an
 * invalidation that got lost. Fails open: with Redis down every lookup reads Postgres.
 */
class LookupCache {

	static final String PREFIX = "tracking:lookup:";

	/**
	 * Stored for a number with no item, which is still worth caching: labels go out
	 * before the first scan.
	 */
	static final String UNKNOWN = "-";

	/**
	 * How long an invalidation's generation bump is remembered. Only a fill that is still
	 * running needs it, so anything well past a slow query is enough.
	 */
	static final Duration GENERATION_TTL = Duration.ofMinutes(1);

	// A fill that read generation g before its query writes only if the generation is
	// still g: otherwise a scan committed meanwhile and what the query read may be the
	// old view, which would then be served for a whole TTL. No generation key reads as 0,
	// and the first bump makes it 1.
	private static final RedisScript<Long> FILL = RedisScript.of("""
			if (redis.call('GET', KEYS[2]) or '0') ~= ARGV[1] then
			    return 0
			end
			redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
			return 1
			""", Long.class);

	// One round trip for a whole batch: a bag chunk changes up to 1000 numbers.
	private static final RedisScript<Long> INVALIDATE = RedisScript.of("""
			for i = 1, #KEYS, 2 do
			    redis.call('INCR', KEYS[i + 1])
			    redis.call('PEXPIRE', KEYS[i + 1], ARGV[1])
			    redis.call('DEL', KEYS[i])
			end
			return 1
			""", Long.class);

	private static final Logger log = LoggerFactory.getLogger(LookupCache.class);

	private final StringRedisTemplate redis;

	private final TrackingRepository repository;

	private final ObjectMapper objectMapper;

	private final LookupCacheProperties properties;

	// One load per number at a time on this replica, the rest wait for it. Across
	// replicas that is at most one query per replica, which keeps Postgres flat
	// without a distributed lock.
	private final ConcurrentHashMap<String, CompletableFuture<String>> loading = new ConcurrentHashMap<>();

	private final Counter hits;

	private final Counter unknownHits;

	private final Counter misses;

	private final Counter coalesced;

	private final Counter fillsSkipped;

	private final Counter invalidations;

	private final Counter readErrors;

	private final Counter fillErrors;

	private final Counter invalidateErrors;

	LookupCache(StringRedisTemplate redis, TrackingRepository repository, ObjectMapper objectMapper,
			LookupCacheProperties properties, MeterRegistry meterRegistry) {
		this.redis = redis;
		this.repository = repository;
		this.objectMapper = objectMapper;
		this.properties = properties;
		this.hits = lookups(meterRegistry, "hit");
		this.unknownHits = lookups(meterRegistry, "unknown_hit");
		this.misses = lookups(meterRegistry, "miss");
		this.coalesced = lookups(meterRegistry, "coalesced");
		this.fillsSkipped = Counter.builder("tracking.lookup.cache.fills.skipped")
			.description("Fills not written because a scan invalidated the number while it was read")
			.register(meterRegistry);
		this.invalidations = Counter.builder("tracking.lookup.cache.invalidations")
			.description("Numbers invalidated after a scan changed them")
			.register(meterRegistry);
		this.readErrors = errors(meterRegistry, "read");
		this.fillErrors = errors(meterRegistry, "fill");
		this.invalidateErrors = errors(meterRegistry, "invalidate");
	}

	private static Counter lookups(MeterRegistry meterRegistry, String result) {
		return Counter.builder("tracking.lookup.cache")
			.description("Lookups by how the cache answered. Coalesced ones waited for another's load.")
			.tag("result", result)
			.register(meterRegistry);
	}

	private static Counter errors(MeterRegistry meterRegistry, String operation) {
		return Counter.builder("tracking.lookup.cache.errors")
			.description("Cache operations skipped because Redis failed")
			.tag("operation", operation)
			.register(meterRegistry);
	}

	/** The response JSON for the number, empty when there is no such item. */
	Optional<String> lookup(AwbNumber number) {
		String code = number.code();
		String generation;
		try {
			List<String> found = redis.opsForValue().multiGet(List.of(key(code), generationKey(code)));
			String cached = found.get(0);
			if (UNKNOWN.equals(cached)) {
				unknownHits.increment();
				return Optional.empty();
			}
			if (cached != null) {
				hits.increment();
				return Optional.of(cached);
			}
			generation = found.get(1) == null ? "0" : found.get(1);
		}
		catch (RuntimeException ex) {
			readErrors.increment();
			log.warn("lookup cache read skipped, Redis unavailable: {}", ex.getMessage());
			generation = null;
		}
		return Optional.of(load(number, generation)).filter(json -> !UNKNOWN.equals(json));
	}

	// The JSON or UNKNOWN. A null generation means Redis failed on the read, so
	// don't try to write either.
	private String load(AwbNumber number, String generation) {
		String code = number.code();
		CompletableFuture<String> mine = new CompletableFuture<>();
		CompletableFuture<String> running = loading.putIfAbsent(code, mine);
		if (running != null) {
			coalesced.increment();
			try {
				return running.join();
			}
			catch (CompletionException ex) {
				if (ex.getCause() instanceof RuntimeException cause) {
					throw cause;
				}
				throw ex;
			}
		}
		misses.increment();
		try {
			long started = System.nanoTime();
			String json = repository.findByNumber(number)
				.map(item -> objectMapper.writeValueAsString(TrackingResponse.of(item)))
				.orElse(UNKNOWN);
			// Past the generation's TTL, an expired bump would look like no bump at all.
			if (generation != null && System.nanoTime() - started < GENERATION_TTL.toNanos() / 2) {
				fill(code, generation, json);
			}
			mine.complete(json);
			return json;
		}
		catch (RuntimeException ex) {
			mine.completeExceptionally(ex);
			throw ex;
		}
		finally {
			loading.remove(code, mine);
		}
	}

	private void fill(String code, String generation, String json) {
		Duration ttl = UNKNOWN.equals(json) ? unknownTtl() : properties.foundTtl();
		try {
			Long written = redis.execute(FILL, List.of(key(code), generationKey(code)), generation, json,
					String.valueOf(ttl.toMillis()));
			if (written == null || written == 0) {
				fillsSkipped.increment();
			}
		}
		catch (RuntimeException ex) {
			fillErrors.increment();
			log.warn("lookup cache fill skipped, Redis unavailable: {}", ex.getMessage());
		}
	}

	// Jittered, so numbers that missed together don't all come back to Postgres together.
	private Duration unknownTtl() {
		long min = properties.unknownTtlMin().toMillis();
		long max = properties.unknownTtlMax().toMillis();
		return Duration.ofMillis(min == max ? min : ThreadLocalRandom.current().nextLong(min, max + 1));
	}

	/**
	 * Drops the numbers once the current transaction commits, or now outside one. Before
	 * the commit a lookup could refill from the old rows.
	 */
	void invalidateAfterCommit(Collection<String> codes) {
		if (codes.isEmpty()) {
			return;
		}
		if (!TransactionSynchronizationManager.isSynchronizationActive()) {
			invalidate(codes);
			return;
		}
		List<String> copy = List.copyOf(codes);
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCommit() {
				invalidate(copy);
			}
		});
	}

	// Never throws: after the commit, a failure here would reach the consumer as a
	// failed batch and get redelivered for nothing. A lost invalidation lasts a TTL.
	void invalidate(Collection<String> codes) {
		List<String> keys = new ArrayList<>(codes.size() * 2);
		for (String code : codes) {
			keys.add(key(code));
			keys.add(generationKey(code));
		}
		try {
			redis.execute(INVALIDATE, keys, String.valueOf(GENERATION_TTL.toMillis()));
			invalidations.increment(codes.size());
		}
		catch (RuntimeException ex) {
			invalidateErrors.increment();
			log.warn("lookup cache invalidation of {} numbers lost, Redis unavailable: {}", codes.size(),
					ex.getMessage());
		}
	}

	static String key(String code) {
		return PREFIX + code;
	}

	static String generationKey(String code) {
		return PREFIX + code + ":gen";
	}

}
