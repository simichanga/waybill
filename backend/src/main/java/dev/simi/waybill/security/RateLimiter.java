package dev.simi.waybill.security;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import tools.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;

import dev.simi.waybill.error.ProblemDetailResponses;

// Fixed-window counters in Redis, so a limit holds across replicas. Shared by the
// per-IP filter in front of authentication and the per-caller one after it.
//
// Fails open: with Redis down the request goes through (auth still applies),
// logged and counted in ratelimit.redis.errors. Better than taking the API down.
class RateLimiter {

	// Increment and expiry in one atomic script, so a crash in between can't leave a
	// counter with no TTL; it also repairs one that has none. Returns the count and
	// the milliseconds left in the window, which is the honest Retry-After.
	@SuppressWarnings("rawtypes")
	private static final RedisScript<List> COUNT = RedisScript.of("""
			local count = redis.call('INCR', KEYS[1])
			local ttl = redis.call('PTTL', KEYS[1])
			if ttl < 0 then
			    redis.call('PEXPIRE', KEYS[1], ARGV[1])
			    ttl = tonumber(ARGV[1])
			end
			return {count, ttl}
			""", List.class);

	private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

	private final StringRedisTemplate redis;

	private final Duration window;

	private final ObjectMapper objectMapper;

	private final MeterRegistry meterRegistry;

	private final Counter redisErrors;

	RateLimiter(StringRedisTemplate redis, Duration window, ObjectMapper objectMapper, MeterRegistry meterRegistry) {
		this.redis = redis;
		this.window = window;
		this.objectMapper = objectMapper;
		this.meterRegistry = meterRegistry;
		this.redisErrors = Counter.builder("ratelimit.redis.errors")
			.description("Rate-limit checks skipped because Redis failed")
			.register(meterRegistry);
	}

	/** Seconds until the window resets when rejected, or 0 when the request may go on. */
	long check(String bucket, String key, int capacity) {
		List<?> result;
		try {
			result = redis.execute(COUNT, List.of("ratelimit:" + bucket + ":" + key),
					String.valueOf(window.toMillis()));
		}
		catch (DataAccessException ex) {
			redisErrors.increment();
			log.warn("rate limit check skipped, Redis unavailable: {}", ex.getMessage());
			return 0;
		}
		long count = ((Number) result.get(0)).longValue();
		if (count <= capacity) {
			return 0;
		}
		Counter.builder("ratelimit.rejected")
			.description("Requests rejected by a rate limit")
			.tag("bucket", bucket)
			.register(meterRegistry)
			.increment();
		long ttlMillis = ((Number) result.get(1)).longValue();
		return Math.max(1, (ttlMillis + 999) / 1000);
	}

	void reject(HttpServletRequest request, HttpServletResponse response, long retryAfterSeconds) throws IOException {
		response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
		ProblemDetailResponses.write(request, response, objectMapper, HttpStatus.TOO_MANY_REQUESTS,
				"Rate limit exceeded.");
	}

}
