package dev.simi.waybill.security;

import java.time.Duration;
import java.util.List;

import tools.jackson.databind.json.JsonMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// Mocked Redis: the script itself runs for real in the integration tests. These are
// the decisions around it, and the failure branch a real Redis won't produce.
@ExtendWith(MockitoExtension.class)
@SuppressWarnings({ "unchecked", "rawtypes" })
class RateLimiterTest {

	@Mock
	private StringRedisTemplate redis;

	private SimpleMeterRegistry meters;

	private RateLimiter limiter;

	@BeforeEach
	void setUp() {
		meters = new SimpleMeterRegistry();
		limiter = new RateLimiter(redis, Duration.ofSeconds(10), JsonMapper.builder().build(), meters);
	}

	@Test
	void underCapacityGoesOn() {
		when(redis.execute(any(RedisScript.class), any(List.class), anyString())).thenReturn(List.of(20L, 9000L));

		assertThat(limiter.check("anonymous", "10.0.0.1", 20)).isZero();
	}

	@Test
	void overCapacityAnswersWithTheTimeLeftInTheWindow() {
		when(redis.execute(any(RedisScript.class), any(List.class), anyString())).thenReturn(List.of(21L, 4200L));

		assertThat(limiter.check("anonymous", "10.0.0.1", 20)).isEqualTo(5);
		assertThat(meters.get("ratelimit.rejected").tag("bucket", "anonymous").counter().count()).isEqualTo(1);
	}

	@Test
	void retryAfterIsNeverZero() {
		when(redis.execute(any(RedisScript.class), any(List.class), anyString())).thenReturn(List.of(21L, 0L));

		assertThat(limiter.check("anonymous", "10.0.0.1", 20)).isEqualTo(1);
	}

	@Test
	void keysAreNamespacedByBucketAndTheWindowIsPassedInMillis() {
		when(redis.execute(any(RedisScript.class), any(List.class), anyString())).thenReturn(List.of(1L, 10000L));

		limiter.check("integrator", "awb-backend", 20);

		verify(redis).execute(any(RedisScript.class), eq(List.of("ratelimit:integrator:awb-backend")), eq("10000"));
	}

	@Test
	void redisFailureLetsTheRequestThroughAndIsCounted() {
		when(redis.execute(any(RedisScript.class), any(List.class), anyString()))
			.thenThrow(new RedisConnectionFailureException("down"));

		assertThat(limiter.check("flood", "10.0.0.1", 200)).isZero();
		assertThat(meters.counter("ratelimit.redis.errors").count()).isEqualTo(1);
	}

	@Test
	void rejectionIsAProblemWithRetryAfter() throws Exception {
		MockHttpServletResponse response = new MockHttpServletResponse();

		limiter.reject(new MockHttpServletRequest("GET", "/api/v1/me"), response, 7);

		assertThat(response.getStatus()).isEqualTo(429);
		assertThat(response.getHeader("Retry-After")).isEqualTo("7");
		assertThat(response.getContentType()).isEqualTo("application/problem+json");
	}

}
