package dev.simi.waybill.security;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

// Per source IP, before any auth work, so a flood (garbage bearer tokens
// included) never gets as far as JWT validation. A coarse guard set above the
// per-caller limits, since many callers can share one address (mobile carriers,
// offices). /docs has its own bucket: one page load is about 11 requests.
class RateLimitFilter extends OncePerRequestFilter {

	private final RateLimiter limiter;

	private final RateLimitProperties.Capacity capacity;

	private final RequestMatcher exempt;

	RateLimitFilter(RateLimiter limiter, RateLimitProperties.Capacity capacity, RequestMatcher exempt) {
		this.limiter = limiter;
		this.capacity = capacity;
		this.exempt = exempt;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (exempt.matches(request)) {
			chain.doFilter(request, response);
			return;
		}
		boolean docs = isDocs(request);
		long retryAfter = docs ? limiter.check("docs", request.getRemoteAddr(), capacity.docs())
				: limiter.check("flood", request.getRemoteAddr(), capacity.flood());
		if (retryAfter > 0) {
			limiter.reject(request, response, retryAfter);
			return;
		}
		chain.doFilter(request, response);
	}

	static boolean isDocs(HttpServletRequest request) {
		String path = request.getRequestURI().substring(request.getContextPath().length());
		return path.equals("/docs") || path.startsWith("/docs/");
	}

}
