package dev.simi.waybill.security;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Every rate limit in one place (architecture.md, "API conventions"). Fixed windows, all
 * the same length; the capacities are requests per window.
 */
@ConfigurationProperties(prefix = "app.rate-limit")
record RateLimitProperties(Duration window, Capacity capacity) {

	/**
	 * @param flood per IP, before authentication, on everything but /docs
	 * @param docs per IP, /docs only
	 * @param anonymous per IP, after authentication found no caller
	 * @param user per subject, signed-in people
	 * @param integrator per client id, client-credentials tokens
	 */
	record Capacity(int flood, int docs, int anonymous, int user, int integrator) {
	}

}
