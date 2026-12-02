package dev.simi.waybill.security;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.ClaimAccessor;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

// After authentication, so the limit is keyed by who is calling, not where from:
// an anonymous caller per IP, a person per subject, an integrator per client id.
// Runs before authorization, so an anonymous flood on a protected route is
// counted too rather than only answered with 401s.
class CallerRateLimitFilter extends OncePerRequestFilter {

	private final RateLimiter limiter;

	private final RateLimitProperties.Capacity capacity;

	private final RequestMatcher exempt;

	CallerRateLimitFilter(RateLimiter limiter, RateLimitProperties.Capacity capacity, RequestMatcher exempt) {
		this.limiter = limiter;
		this.capacity = capacity;
		this.exempt = exempt;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (exempt.matches(request) || RateLimitFilter.isDocs(request)) {
			chain.doFilter(request, response);
			return;
		}
		Caller caller = Caller.of(SecurityContextHolder.getContext().getAuthentication(), request.getRemoteAddr());
		long retryAfter = limiter.check(caller.bucket(), caller.key(), caller.capacity(capacity));
		if (retryAfter > 0) {
			limiter.reject(request, response, retryAfter);
			return;
		}
		chain.doFilter(request, response);
	}

	record Caller(String bucket, String key) {

		static Caller of(Authentication authentication, String remoteAddress) {
			if (authentication == null || authentication instanceof AnonymousAuthenticationToken
					|| !authentication.isAuthenticated()) {
				return new Caller("anonymous", remoteAddress);
			}
			// A bearer JWT and a login session's ID token are both ClaimAccessors.
			// Keycloak puts client_id only in service-account (client-credentials)
			// tokens.
			if (authentication.getPrincipal() instanceof ClaimAccessor claims) {
				String clientId = claims.getClaimAsString("client_id");
				if (clientId != null) {
					return new Caller("integrator", clientId);
				}
				String subject = claims.getClaimAsString("sub");
				if (subject != null) {
					return new Caller("user", subject);
				}
			}
			return new Caller("user", authentication.getName());
		}

		int capacity(RateLimitProperties.Capacity capacities) {
			return switch (bucket) {
				case "anonymous" -> capacities.anonymous();
				case "integrator" -> capacities.integrator();
				default -> capacities.user();
			};
		}

	}

}
