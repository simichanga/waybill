package dev.simi.waybill.security;

import java.util.List;

import jakarta.servlet.FilterChain;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import dev.simi.waybill.security.CallerRateLimitFilter.Caller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// Which bucket and key each filter picks. The counting itself is RateLimiterTest.
class RateLimitFilterTest {

	private static final RateLimitProperties.Capacity CAPACITY = new RateLimitProperties.Capacity(200, 100, 20, 30, 40);

	private final RateLimiter limiter = mock(RateLimiter.class);

	private final FilterChain chain = mock(FilterChain.class);

	private final RateLimitFilter perIp = new RateLimitFilter(limiter, CAPACITY,
			request -> request.getRequestURI().startsWith("/actuator/"));

	private final CallerRateLimitFilter perCaller = new CallerRateLimitFilter(limiter, CAPACITY,
			request -> request.getRequestURI().startsWith("/actuator/"));

	@Test
	void apiRequestsCountAgainstTheFloodGuard() throws Exception {
		perIp.doFilterInternal(request("/api/v1/tracking/X"), new MockHttpServletResponse(), chain);

		verify(limiter).check("flood", "10.0.0.1", 200);
		verify(chain).doFilter(any(), any());
	}

	@Test
	void docsHaveTheirOwnBucket() throws Exception {
		perIp.doFilterInternal(request("/docs/swagger-ui/index.html"), new MockHttpServletResponse(), chain);

		verify(limiter).check("docs", "10.0.0.1", 100);
	}

	@Test
	void docsSkipThePerCallerLimit() throws Exception {
		perCaller.doFilterInternal(request("/docs/openapi/integrators"), new MockHttpServletResponse(), chain);

		verify(limiter, never()).check(anyString(), anyString(), anyInt());
		verify(chain).doFilter(any(), any());
	}

	@Test
	void exemptRequestsSkipBothLimits() throws Exception {
		perIp.doFilterInternal(request("/actuator/health"), new MockHttpServletResponse(), chain);
		perCaller.doFilterInternal(request("/actuator/health"), new MockHttpServletResponse(), chain);

		verify(limiter, never()).check(anyString(), anyString(), anyInt());
	}

	@Test
	void overTheLimitIsRejectedWithoutReachingTheChain() throws Exception {
		when(limiter.check(anyString(), anyString(), anyInt())).thenReturn(4L);
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockHttpServletRequest request = request("/api/v1/me");

		perIp.doFilterInternal(request, response, chain);

		verify(limiter).reject(request, response, 4L);
		verify(chain, never()).doFilter(any(), any());
	}

	@Test
	void perCallerUsesTheSignedInCaller() throws Exception {
		SecurityContextHolder.getContext().setAuthentication(authenticated(jwt("sub", "user-1")));
		try {
			perCaller.doFilterInternal(request("/api/v1/me"), new MockHttpServletResponse(), chain);
		}
		finally {
			SecurityContextHolder.clearContext();
		}

		verify(limiter).check("user", "user-1", 30);
	}

	@Test
	void anonymousCallersAreKeyedByAddress() {
		assertThat(Caller.of(null, "10.0.0.1")).isEqualTo(new Caller("anonymous", "10.0.0.1"));
		assertThat(Caller.of(new AnonymousAuthenticationToken("key", "anonymousUser",
				AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")), "10.0.0.1"))
			.isEqualTo(new Caller("anonymous", "10.0.0.1"));
	}

	@Test
	void serviceAccountTokensAreIntegratorsKeyedByClient() {
		JwtAuthenticationToken token = authenticated(
				Jwt.withTokenValue("t").header("alg", "none").subject("sa-1").claim("client_id", "platform-x").build());

		assertThat(Caller.of(token, "10.0.0.1")).isEqualTo(new Caller("integrator", "platform-x"));
		assertThat(new Caller("integrator", "platform-x").capacity(CAPACITY)).isEqualTo(40);
	}

	@Test
	void peopleAreKeyedBySubject() {
		assertThat(Caller.of(authenticated(jwt("sub", "user-1")), "10.0.0.1")).isEqualTo(new Caller("user", "user-1"));
		// Anything else authenticated falls back to its name.
		assertThat(Caller.of(UsernamePasswordAuthenticationToken.authenticated("someone", null, List.of()), "10.0.0.1"))
			.isEqualTo(new Caller("user", "someone"));
	}

	// Spring's converter always passes authorities, which marks the token
	// authenticated; the one-argument constructor doesn't.
	private static JwtAuthenticationToken authenticated(Jwt jwt) {
		return new JwtAuthenticationToken(jwt, List.of());
	}

	private static Jwt jwt(String claim, String value) {
		return Jwt.withTokenValue("t").header("alg", "none").claim(claim, value).build();
	}

	private static MockHttpServletRequest request(String path) {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
		request.setRemoteAddr("10.0.0.1");
		return request;
	}

}
