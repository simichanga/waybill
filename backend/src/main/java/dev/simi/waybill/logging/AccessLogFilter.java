package dev.simi.waybill.logging;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.ClaimAccessor;
import org.springframework.web.filter.OncePerRequestFilter;

// One log line per finished request. SecurityConfig puts it outermost, so the
// rate limiter's 429s get logged too.
public class AccessLogFilter extends OncePerRequestFilter {

	private static final Logger log = LoggerFactory.getLogger("dev.simi.waybill.access");

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		long start = System.nanoTime();
		boolean completed = false;
		try {
			chain.doFilter(request, response);
			completed = true;
		}
		finally {
			long durationMs = (System.nanoTime() - start) / 1_000_000;
			// An exception on its way out still reads 200 here, the container
			// only sets the 500 after we return.
			int status = (completed || response.isCommitted()) ? response.getStatus() : 500;
			log.atInfo()
				.addKeyValue("http.method", request.getMethod())
				.addKeyValue("http.path", request.getRequestURI())
				.addKeyValue("http.status", status)
				.addKeyValue("http.duration_ms", durationMs)
				.addKeyValue("client", callingClient())
				.log("request completed");
		}
	}

	private String callingClient() {
		Authentication auth = SecurityContextHolder.getContext().getAuthentication();
		// A bearer JWT or a login session's OidcUser.
		if (auth != null && auth.getPrincipal() instanceof ClaimAccessor claims) {
			return claims.getClaimAsString("sub");
		}
		return "anonymous";
	}

}
