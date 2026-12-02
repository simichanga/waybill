package dev.simi.waybill.security;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.web.filter.OncePerRequestFilter;

// Refreshes the login's tokens on browser requests once the access token is about
// to expire. Each refresh keeps Keycloak's SSO session alive while ours is in use,
// and a refused refresh means Keycloak's session is gone, so ours ends too.
//
// Only invalid_grant ends the session. Anything else (timeout, 5xx, a bad
// response) is Keycloak being unreachable, not a revocation: the session lives on
// for a grace period past the token's expiry, so a Keycloak blip doesn't log
// everyone out at once. After a failure this replica waits a bit before trying
// again, so a hung Keycloak stalls one request, not all of them.
//
// Ending the session just clears it here. The request then goes on to
// authorization and gets the usual 401.
class TokenRefreshFilter extends OncePerRequestFilter {

	private static final Logger log = LoggerFactory.getLogger(TokenRefreshFilter.class);

	private static final Duration RETRY_BACKOFF = Duration.ofSeconds(10);

	private final OAuth2AuthorizedClientManager clientManager;

	private final OAuth2AuthorizedClientRepository clientRepository;

	private final Duration failureGrace;

	private final Clock clock;

	private final Counter refreshErrors;

	private volatile Instant retryAfter = Instant.MIN;

	TokenRefreshFilter(OAuth2AuthorizedClientManager clientManager, OAuth2AuthorizedClientRepository clientRepository,
			Duration failureGrace, Clock clock, MeterRegistry meterRegistry) {
		this.clientManager = clientManager;
		this.clientRepository = clientRepository;
		this.failureGrace = failureGrace;
		this.clock = clock;
		this.refreshErrors = Counter.builder("auth.refresh.errors")
			.description("Token refreshes that failed because Keycloak was unreachable or answered badly")
			.register(meterRegistry);
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		if (authentication instanceof OAuth2AuthenticationToken login && !keepSession(login, request, response)) {
			endSession(request);
		}
		chain.doFilter(request, response);
	}

	private boolean keepSession(OAuth2AuthenticationToken login, HttpServletRequest request,
			HttpServletResponse response) {
		if (clock.instant().isBefore(retryAfter)) {
			return withinGrace(login, request);
		}
		try {
			OAuth2AuthorizedClient client = clientManager
				.authorize(OAuth2AuthorizeRequest.withClientRegistrationId(login.getAuthorizedClientRegistrationId())
					.principal(login)
					.attribute(HttpServletRequest.class.getName(), request)
					.attribute(HttpServletResponse.class.getName(), response)
					.build());
			// No tokens to refresh with, e.g. a session from before they were kept in it.
			return client != null;
		}
		catch (OAuth2AuthorizationException ex) {
			if (OAuth2ErrorCodes.INVALID_GRANT.equals(ex.getError().getErrorCode())) {
				log.info("token refresh refused, ending the session: {}", ex.getError().getDescription());
				return false;
			}
			refreshErrors.increment();
			retryAfter = clock.instant().plus(RETRY_BACKOFF);
			log.warn("token refresh failed, keeping the session for now: {}", ex.getMessage());
			return withinGrace(login, request);
		}
	}

	private boolean withinGrace(OAuth2AuthenticationToken login, HttpServletRequest request) {
		OAuth2AuthorizedClient client = clientRepository.loadAuthorizedClient(login.getAuthorizedClientRegistrationId(),
				login, request);
		Instant expiresAt = (client != null) ? client.getAccessToken().getExpiresAt() : null;
		return expiresAt != null && clock.instant().isBefore(expiresAt.plus(failureGrace));
	}

	private static void endSession(HttpServletRequest request) {
		HttpSession session = request.getSession(false);
		if (session != null) {
			session.invalidate();
		}
		SecurityContextHolder.clearContext();
	}

}
