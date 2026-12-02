package dev.simi.waybill.tracking;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import tools.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

import dev.simi.waybill.TestcontainersConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static dev.simi.waybill.tracking.EventType.ANNOUNCED_ELECTRONICALLY;
import static dev.simi.waybill.tracking.EventType.ARRIVED_AT_SORTING_CENTRE;
import static dev.simi.waybill.tracking.EventType.POSTED;
import static dev.simi.waybill.tracking.ScanIngestionTests.newNumber;
import static dev.simi.waybill.tracking.ScanIngestionTests.scan;

// Against both real Redis instances and Postgres. The race, coalescing and fail-open
// tests build their own cache around a stubbed repository, to control when a load runs.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class LookupCacheTests {

	private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);

	private static final Duration WAIT = Duration.ofSeconds(15);

	private static final LookupCacheProperties PROPERTIES = new LookupCacheProperties(Duration.ofMinutes(5),
			Duration.ofSeconds(30), Duration.ofSeconds(60), null);

	// Its own threads: the common pool may have fewer than the coalescing test needs.
	private static final ExecutorService THREADS = Executors.newVirtualThreadPerTaskExecutor();

	@Autowired
	private LookupCache cache;

	@Autowired
	private LookupCacheRedis cacheRedis;

	// Boot's, on the session Redis.
	@Autowired
	private StringRedisTemplate sessionRedis;

	@Autowired
	private ScanIngestion ingestion;

	@Autowired
	private ScanPublisher publisher;

	@Autowired
	private BagIngestion bags;

	@Autowired
	private ObjectMapper objectMapper;

	@Test
	void anAnswerIsCachedInTheCacheRedisOnly() {
		AwbNumber number = announced();

		assertThat(cache.lookup(number)).isPresent();

		assertThat(cacheRedis.template().opsForValue().get(LookupCache.key(number.code()))).contains(number.code());
		assertThat(sessionRedis.hasKey(LookupCache.key(number.code()))).isFalse();
	}

	@Test
	void aScanReplacesTheCachedAnswer() {
		AwbNumber number = announced();
		assertThat(events(number)).isEqualTo(1);

		ingestion.ingest(List.of(scan(number, POSTED, NOW)));

		assertThat(events(number)).isEqualTo(2);
	}

	@Test
	void aScanFromTheQueueReplacesTheCachedAnswer() {
		AwbNumber number = announced();
		assertThat(events(number)).isEqualTo(1);

		publisher.publish(List.of(scan(number, POSTED, NOW)));

		await().atMost(WAIT).untilAsserted(() -> assertThat(events(number)).isEqualTo(2));
	}

	@Test
	void aBagScanReplacesEveryItemsCachedAnswer() {
		List<AwbNumber> items = List.of(announced(), announced());
		String bag = "TESTBAG" + ThreadLocalRandom.current().nextLong(1_000_000_000_000L);
		bags.close(new BagClosing(EventSource.HANDHELD, UuidV7.now(), bag, NOW.minusSeconds(600), 120, "RO-B-SC", NOW,
				items));
		items.forEach(number -> assertThat(events(number)).isEqualTo(1));

		bags.scan(new BagScan(EventSource.HANDHELD, UuidV7.now(), bag, ARRIVED_AT_SORTING_CENTRE, NOW, 120, "RO-B-SC",
				NOW));

		items.forEach(number -> assertThat(events(number)).isEqualTo(2));
	}

	@Test
	void anUnknownNumberIsCachedUntilItIsCreated() {
		AwbNumber number = newNumber();

		assertThat(cache.lookup(number)).isEmpty();
		assertThat(cacheRedis.template().opsForValue().get(LookupCache.key(number.code())))
			.isEqualTo(LookupCache.UNKNOWN);
		assertThat(cacheRedis.template().getExpire(LookupCache.key(number.code()))).isBetween(1L, 60L);

		ingestion.ingest(List.of(scan(number, ANNOUNCED_ELECTRONICALLY, NOW)));

		assertThat(cache.lookup(number)).isPresent();
	}

	@Test
	void aHitDoesNotQueryAgain() {
		TrackingRepository repository = repositoryAnswering(Optional.empty());
		LookupCache own = new LookupCache(cacheRedis.template(), repository, objectMapper, PROPERTIES,
				new SimpleMeterRegistry());
		AwbNumber number = newNumber();

		own.lookup(number);
		own.lookup(number);

		verify(repository, times(1)).findByNumber(number);
	}

	// A scan committing while a miss is reading must not let the miss put the old view
	// back for a whole TTL.
	@Test
	void anInvalidationDuringALoadStopsItsFill() throws Exception {
		AwbNumber number = newNumber();
		CountDownLatch loading = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		TrackingRepository repository = mock(TrackingRepository.class);
		when(repository.findByNumber(any())).thenAnswer(invocation -> {
			loading.countDown();
			release.await();
			return Optional.empty();
		});
		LookupCache own = new LookupCache(cacheRedis.template(), repository, objectMapper, PROPERTIES,
				new SimpleMeterRegistry());

		CompletableFuture<Optional<String>> lookup = CompletableFuture.supplyAsync(() -> own.lookup(number), THREADS);
		assertThat(loading.await(10, TimeUnit.SECONDS)).isTrue();
		own.invalidate(List.of(number.code()));
		release.countDown();

		assertThat(lookup.get(10, TimeUnit.SECONDS)).isEmpty();
		assertThat(cacheRedis.template().hasKey(LookupCache.key(number.code()))).isFalse();
	}

	@Test
	void concurrentMissesShareOneQuery() throws Exception {
		AwbNumber number = newNumber();
		CountDownLatch release = new CountDownLatch(1);
		TrackingRepository repository = mock(TrackingRepository.class);
		when(repository.findByNumber(any())).thenAnswer(invocation -> {
			release.await();
			return Optional.empty();
		});
		MeterRegistry meters = new SimpleMeterRegistry();
		LookupCache own = new LookupCache(cacheRedis.template(), repository, objectMapper, PROPERTIES, meters);

		List<CompletableFuture<Optional<String>>> lookups = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			lookups.add(CompletableFuture.supplyAsync(() -> own.lookup(number), THREADS));
		}
		// Every other lookup is waiting on the first one's load before it is let go.
		await().atMost(WAIT)
			.until(() -> meters.counter("tracking.lookup.cache", "result", "coalesced").count() == lookups.size() - 1);
		release.countDown();

		for (CompletableFuture<Optional<String>> lookup : lookups) {
			assertThat(lookup.get(10, TimeUnit.SECONDS)).isEmpty();
		}
		verify(repository, times(1)).findByNumber(number);
	}

	@Test
	void withRedisDownLookupsReadPostgresAndNothingThrows() {
		LookupCacheRedis dead = new LookupCacheRedis(
				new LookupCacheProperties.Redis("127.0.0.1", 1, null, Duration.ofMillis(500)));
		try {
			TrackingRepository repository = repositoryAnswering(Optional.empty());
			MeterRegistry meters = new SimpleMeterRegistry();
			LookupCache own = new LookupCache(dead.template(), repository, objectMapper, PROPERTIES, meters);
			AwbNumber number = newNumber();

			assertThat(own.lookup(number)).isEmpty();
			own.lookup(number);
			own.invalidate(List.of(number.code()));

			verify(repository, times(2)).findByNumber(number);
			assertThat(meters.counter("tracking.lookup.cache.errors", "operation", "read").count()).isEqualTo(2);
			assertThat(meters.counter("tracking.lookup.cache.errors", "operation", "invalidate").count()).isEqualTo(1);
		}
		finally {
			dead.destroy();
		}
	}

	private AwbNumber announced() {
		AwbNumber number = newNumber();
		ingestion.ingest(List.of(scan(number, ANNOUNCED_ELECTRONICALLY, NOW.minusSeconds(3600))));
		return number;
	}

	private int events(AwbNumber number) {
		return objectMapper.readTree(cache.lookup(number).orElseThrow()).get("events").size();
	}

	private static TrackingRepository repositoryAnswering(Optional<TrackedItem> answer) {
		TrackingRepository repository = mock(TrackingRepository.class);
		when(repository.findByNumber(any())).thenReturn(answer);
		return repository;
	}

}
