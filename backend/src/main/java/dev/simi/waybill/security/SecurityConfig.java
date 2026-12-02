package dev.simi.waybill.security;

import java.time.Clock;
import java.time.Duration;

import tools.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.oidc.authentication.logout.OidcLogoutToken;
import org.springframework.security.oauth2.client.oidc.session.OidcSessionInformation;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.oidc.web.logout.OidcClientInitiatedLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.oauth2.server.resource.web.access.BearerTokenAccessDeniedHandler;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.logout.LogoutHandler;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.web.util.WebUtils;

import dev.simi.waybill.error.ProblemDetailResponses;
import dev.simi.waybill.logging.AccessLogFilter;

// Two chains. Browser requests (login paths or a SESSION cookie) get oauth2Login,
// a Redis session and CSRF. Everything else is stateless bearer JWT, so anonymous
// traffic never creates a session.
//
// Same filter order in both: AccessLogFilter outermost so it still logs the rate
// limiters' 429s, then RateLimitFilter (per IP) ahead of any auth work, and
// CallerRateLimitFilter (per caller) once authentication knows who is calling.
//
// What an authenticated caller may do is decided per endpoint with @PreAuthorize
// (architecture.md, "Authorization"). A token's scopes become SCOPE_ authorities.
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableConfigurationProperties(RateLimitProperties.class)
class SecurityConfig {

	// Spring Session's default cookie name.
	private static final String SESSION_COOKIE = "SESSION";

	// Spring's default back-channel logout path. Keycloak calls it on app:8080,
	// the proxy doesn't route it.
	private static final String BACK_CHANNEL_LOGOUT = "/logout/connect/back-channel/";

	// Open to anyone, in both chains: a browser with a session cookie lands in the
	// browser chain, and must still reach these.
	private static final String[] PUBLIC_PATHS = { "/docs", "/docs/**" };

	// Track and Trace is public by design (architecture.md, "Authorization"). One
	// segment only, so a later subresource under it is default-deny like the rest.
	private static final String PUBLIC_LOOKUP = "/api/v1/tracking/*";

	// Also checked here, not only by @PreAuthorize: that runs after the body is read
	// and validated, so a caller without the scope would get the 400s.
	private static final String[] SCANS = { "/api/v1/tracking/events", "/api/v1/tracking/bags" };

	private static final String WRITE_SCANS = "SCOPE_tracking:write";

	private final RateLimitFilter rateLimitFilter;

	private final CallerRateLimitFilter callerRateLimitFilter;

	private final AuthenticationEntryPoint entryPoint;

	private final AccessDeniedHandler accessDenied;

	private final MeterRegistry meterRegistry;

	SecurityConfig(StringRedisTemplate redis, RateLimitProperties rateLimitProperties, ObjectMapper objectMapper,
			MeterRegistry meterRegistry) {
		this.meterRegistry = meterRegistry;
		// Back-channel logouts all come from Keycloak's one address, so a burst of
		// them (e.g. an admin disabling users) would hit the per-IP limit.
		RequestMatcher unlimited = new OrRequestMatcher(EndpointRequest.toAnyEndpoint(),
				PathPatternRequestMatcher.withDefaults()
					.matcher(HttpMethod.POST, BACK_CHANNEL_LOGOUT + "{registrationId}"));
		RateLimiter limiter = new RateLimiter(redis, rateLimitProperties.window(), objectMapper, meterRegistry);
		this.rateLimitFilter = new RateLimitFilter(limiter, rateLimitProperties.capacity(), unlimited);
		this.callerRateLimitFilter = new CallerRateLimitFilter(limiter, rateLimitProperties.capacity(), unlimited);
		// Spring's handlers set the RFC 6750 WWW-Authenticate header but write
		// no body, so run them first and write the problem+json after.
		// Browsers get the same 401, no redirect. The SPA starts login itself.
		BearerTokenAuthenticationEntryPoint bearerEntryPoint = new BearerTokenAuthenticationEntryPoint();
		BearerTokenAccessDeniedHandler bearerAccessDenied = new BearerTokenAccessDeniedHandler();
		this.entryPoint = (request, response, ex) -> {
			bearerEntryPoint.commence(request, response, ex);
			ProblemDetailResponses.write(request, response, objectMapper, HttpStatus.UNAUTHORIZED,
					"A valid bearer token or a login session is required.");
		};
		this.accessDenied = (request, response, ex) -> {
			bearerAccessDenied.handle(request, response, ex);
			ProblemDetailResponses.write(request, response, objectMapper, HttpStatus.FORBIDDEN,
					"Access to this resource is denied.");
		};
	}

	@Bean
	@Order(1)
	SecurityFilterChain browserFilterChain(HttpSecurity http, ClientRegistrationRepository clientRegistrations,
			RedisOidcSessionRegistry oidcSessions, SessionRepository<? extends Session> sessions,
			OAuth2AuthorizedClientManager authorizedClientManager, OAuth2AuthorizedClientRepository authorizedClients,
			@Value("${app.login.post-logout-redirect-uri}") String postLogoutRedirectUri,
			@Value("${app.login.refresh-failure-grace}") Duration refreshFailureGrace) throws Exception {
		OidcClientInitiatedLogoutSuccessHandler logoutSuccess = new OidcClientInitiatedLogoutSuccessHandler(
				clientRegistrations);
		logoutSuccess.setPostLogoutRedirectUri(postLogoutRedirectUri);
		return http.securityMatcher(browserRequest())
			// The SPA reads the XSRF-TOKEN cookie and sends it back as X-XSRF-TOKEN.
			.csrf(csrf -> csrf.spa())
			// No redirect on a 401, so nothing to come back to, and saving the
			// request would create a session for every anonymous 401.
			.requestCache(cache -> cache.requestCache(new NullRequestCache()))
			.authorizeHttpRequests(auth -> auth.dispatcherTypeMatchers(DispatcherType.ERROR)
				.permitAll()
				.requestMatchers(PUBLIC_PATHS)
				.permitAll()
				.requestMatchers(HttpMethod.GET, PUBLIC_LOOKUP)
				.permitAll()
				.requestMatchers(HttpMethod.POST, SCANS)
				.hasAuthority(WRITE_SCANS)
				.anyRequest()
				.authenticated())
			// Spring's default is its own /login page, which this app doesn't serve.
			.oauth2Login(login -> login.failureUrl("/?login_error")
				.authorizationEndpoint(endpoint -> endpoint
					.authorizationRequestResolver(new UiLocalesAuthorizationRequestResolver(clientRegistrations))))
			.logout(logout -> logout.logoutSuccessHandler(logoutSuccess))
			.oidcLogout(logout -> logout.oidcSessionRegistry(oidcSessions)
				.backChannel(backChannel -> backChannel.logoutHandler(deleteSessions(oidcSessions, sessions))))
			.exceptionHandling(ex -> ex.authenticationEntryPoint(entryPoint).accessDeniedHandler(accessDenied))
			.addFilterBefore(rateLimitFilter, CsrfFilter.class)
			.addFilterBefore(callerRateLimitFilter, AuthorizationFilter.class)
			.addFilterBefore(new AccessLogFilter(), rateLimitFilter.getClass())
			.addFilterBefore(new TokenRefreshFilter(authorizedClientManager, authorizedClients, refreshFailureGrace,
					Clock.systemUTC(), meterRegistry), AuthorizationFilter.class)
			.build();
	}

	// Actuator stays open, health checks and Prometheus can't send a bearer token.
	// Boot runs this chain on the management port too. EndpointRequest only
	// matches there, so /actuator on 8080 gets no free pass.
	@Bean
	@Order(2)
	SecurityFilterChain bearerFilterChain(HttpSecurity http, ObjectMapper objectMapper,
			@Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}") String issuerUri) throws Exception {
		return http.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.csrf(csrf -> csrf.disable())
			.authorizeHttpRequests(auth -> auth.requestMatchers(EndpointRequest.to("health", "info", "prometheus"))
				.permitAll()
				.requestMatchers(PUBLIC_PATHS)
				.permitAll()
				.requestMatchers(HttpMethod.GET, PUBLIC_LOOKUP)
				.permitAll()
				// Otherwise the container's error dispatch for a 500 gets
				// authenticated again and goes out as a 401.
				.dispatcherTypeMatchers(DispatcherType.ERROR)
				.permitAll()
				.requestMatchers(HttpMethod.POST, SCANS)
				.hasAuthority(WRITE_SCANS)
				.anyRequest()
				.authenticated())
			.oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults())
				// RFC 9728 document. Spring's default names no authorization server
				// and claims mTLS-bound tokens, which Keycloak doesn't issue here.
				.protectedResourceMetadata(metadata -> metadata.protectedResourceMetadataCustomizer(
						builder -> builder.authorizationServer(issuerUri).tlsClientCertificateBoundAccessTokens(false)))
				.authenticationEntryPoint(entryPoint)
				.accessDeniedHandler(accessDenied))
			.addFilterBefore(rateLimitFilter, BearerTokenAuthenticationFilter.class)
			.addFilterBefore(callerRateLimitFilter, AuthorizationFilter.class)
			.addFilterBefore(new AccessLogFilter(), rateLimitFilter.getClass())
			.build();
	}

	// Spring's own handler replays the logout as a request carrying a JSESSIONID
	// cookie. Deleting from the session repository works with Spring Session and on
	// whichever replica Keycloak happens to call.
	private static LogoutHandler deleteSessions(RedisOidcSessionRegistry oidcSessions,
			SessionRepository<? extends Session> sessions) {
		return (request, response, authentication) -> {
			if (authentication.getPrincipal() instanceof OidcLogoutToken token) {
				for (OidcSessionInformation info : oidcSessions.removeSessionInformation(token)) {
					sessions.deleteById(info.getSessionId());
				}
			}
		};
	}

	// A bearer token always wins, so a machine client with a stray cookie
	// stays stateless.
	private static RequestMatcher browserRequest() {
		return request -> !hasBearerToken(request) && (isLoginPath(request) || hasSessionCookie(request));
	}

	private static boolean hasBearerToken(HttpServletRequest request) {
		String header = request.getHeader(HttpHeaders.AUTHORIZATION);
		return header != null && header.regionMatches(true, 0, "Bearer ", 0, 7);
	}

	private static boolean isLoginPath(HttpServletRequest request) {
		String path = request.getRequestURI().substring(request.getContextPath().length());
		return path.startsWith("/oauth2/") || path.startsWith("/login/oauth2/") || path.equals("/logout")
				|| path.startsWith(BACK_CHANNEL_LOGOUT);
	}

	private static boolean hasSessionCookie(HttpServletRequest request) {
		return WebUtils.getCookie(request, SESSION_COOKIE) != null;
	}

}
