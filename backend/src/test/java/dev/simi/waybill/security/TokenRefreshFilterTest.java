package dev.simi.waybill.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import jakarta.servlet.FilterChain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.ClientAuthorizationException;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// The refresh against a real Keycloak is in WaybillApplicationTests. These are
// the failure branches, which need Keycloak misbehaving.
@ExtendWith(MockitoExtension.class)
class TokenRefreshFilterTest {

	private static final Instant NOW = Instant.parse("2026-11-10T08:00:00Z");

	private static final Duration GRACE = Duration.ofMinutes(30);

	private static final ClientRegistration REGISTRATION = ClientRegistration.withRegistrationId("keycloak")
		.clientId("awb-web")
		.authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
		.redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
		.authorizationUri("http://keycloak/auth")
		.tokenUri("http://keycloak/token")
		.build();

	@Mock
	private OAuth2AuthorizedClientManager clientManager;

	@Mock
	private OAuth2AuthorizedClientRepository clientRepository;

	@Mock
	private FilterChain chain;

	private SimpleMeterRegistry meterRegistry;

	private OAuth2AuthenticationToken login;

	@BeforeEach
	void setUp() {
		meterRegistry = new SimpleMeterRegistry();
		OidcIdToken idToken = new OidcIdToken("id-token", NOW.minusSeconds(600), NOW.plusSeconds(300),
				Map.of("sub", "user-1"));
		login = new OAuth2AuthenticationToken(new DefaultOidcUser(List.of(), idToken), List.of(), "keycloak");
		SecurityContextHolder.getContext().setAuthentication(login);
	}

	@AfterEach
	void clearContext() {
		SecurityContextHolder.clearContext();
	}

	@Test
	void successfulRefreshKeepsTheSession() throws Exception {
		when(clientManager.authorize(any())).thenReturn(clientWithTokenExpiringAt(NOW.plusSeconds(600)));
		MockHttpServletRequest request = requestWithSession();

		filterAt(NOW).doFilter(request, new MockHttpServletResponse(), chain);

		assertSessionKept(request);
	}

	@Test
	void refusedRefreshEndsTheSession() throws Exception {
		when(clientManager.authorize(any())).thenThrow(failure("invalid_grant"));
		MockHttpServletRequest request = requestWithSession();

		filterAt(NOW).doFilter(request, new MockHttpServletResponse(), chain);

		assertSessionEnded(request);
		assertThat(meterRegistry.counter("auth.refresh.errors").count()).isZero();
	}

	@Test
	void keycloakUnreachableKeepsTheSessionWithinTheGrace() throws Exception {
		when(clientManager.authorize(any())).thenThrow(failure("invalid_token_response"));
		when(clientRepository.loadAuthorizedClient(any(), any(), any()))
			.thenReturn(clientWithTokenExpiringAt(NOW.minus(GRACE).plusSeconds(60)));
		MockHttpServletRequest request = requestWithSession();

		filterAt(NOW).doFilter(request, new MockHttpServletResponse(), chain);

		assertSessionKept(request);
		assertThat(meterRegistry.counter("auth.refresh.errors").count()).isEqualTo(1);
	}

	@Test
	void keycloakUnreachablePastTheGraceEndsTheSession() throws Exception {
		when(clientManager.authorize(any())).thenThrow(failure("invalid_token_response"));
		when(clientRepository.loadAuthorizedClient(any(), any(), any()))
			.thenReturn(clientWithTokenExpiringAt(NOW.minus(GRACE).minusSeconds(60)));
		MockHttpServletRequest request = requestWithSession();

		filterAt(NOW).doFilter(request, new MockHttpServletResponse(), chain);

		assertSessionEnded(request);
	}

	// One failed attempt per backoff per replica, not one per request.
	@Test
	void afterAFailureTheNextRequestsSkipKeycloakForAWhile() throws Exception {
		when(clientManager.authorize(any())).thenThrow(failure("invalid_token_response"));
		when(clientRepository.loadAuthorizedClient(any(), any(), any()))
			.thenReturn(clientWithTokenExpiringAt(NOW.plusSeconds(60)));
		MutableClock clock = new MutableClock(NOW);
		TokenRefreshFilter filter = new TokenRefreshFilter(clientManager, clientRepository, GRACE, clock,
				meterRegistry);

		filter.doFilter(requestWithSession(), new MockHttpServletResponse(), chain);
		clock.now = NOW.plusSeconds(5);
		MockHttpServletRequest duringBackoff = requestWithSession();
		filter.doFilter(duringBackoff, new MockHttpServletResponse(), chain);
		verify(clientManager, times(1)).authorize(any());
		assertThat(((MockHttpSession) duringBackoff.getSession(false)).isInvalid()).isFalse();

		clock.now = NOW.plusSeconds(11);
		filter.doFilter(requestWithSession(), new MockHttpServletResponse(), chain);
		verify(clientManager, times(2)).authorize(any());
	}

	@Test
	void sessionWithoutTokensEnds() throws Exception {
		when(clientManager.authorize(any())).thenReturn(null);
		MockHttpServletRequest request = requestWithSession();

		filterAt(NOW).doFilter(request, new MockHttpServletResponse(), chain);

		assertSessionEnded(request);
	}

	@Test
	void requestsWithoutALoginAreLeftAlone() throws Exception {
		SecurityContextHolder.clearContext();

		filterAt(NOW).doFilter(requestWithSession(), new MockHttpServletResponse(), chain);

		verify(clientManager, never()).authorize(any());
		verify(chain).doFilter(any(), any());
	}

	private TokenRefreshFilter filterAt(Instant now) {
		return new TokenRefreshFilter(clientManager, clientRepository, GRACE, Clock.fixed(now, ZoneOffset.UTC),
				meterRegistry);
	}

	private static MockHttpServletRequest requestWithSession() {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.setSession(new MockHttpSession());
		return request;
	}

	private void assertSessionKept(MockHttpServletRequest request) throws Exception {
		assertThat(((MockHttpSession) request.getSession(false)).isInvalid()).isFalse();
		assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(login);
		verify(chain).doFilter(any(), any());
	}

	private void assertSessionEnded(MockHttpServletRequest request) throws Exception {
		assertThat(request.getSession(false)).isNull();
		assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
		// Still passed on, so authorization answers with the usual 401.
		verify(chain).doFilter(any(), any());
	}

	private static OAuth2AuthorizedClient clientWithTokenExpiringAt(Instant expiresAt) {
		OAuth2AccessToken token = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "access-token",
				expiresAt.minusSeconds(600), expiresAt);
		return new OAuth2AuthorizedClient(REGISTRATION, "user-1", token);
	}

	private static ClientAuthorizationException failure(String errorCode) {
		return new ClientAuthorizationException(new OAuth2Error(errorCode), "keycloak");
	}

	private static final class MutableClock extends Clock {

		private Instant now;

		MutableClock(Instant now) {
			this.now = now;
		}

		@Override
		public Instant instant() {
			return now;
		}

		@Override
		public ZoneOffset getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

	}

}
