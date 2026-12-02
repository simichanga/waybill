package dev.simi.waybill.tracking;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.tracking.lookup-cache")
record LookupCacheProperties(Duration foundTtl, Duration unknownTtlMin, Duration unknownTtlMax, Redis redis) {

	LookupCacheProperties {
		if (unknownTtlMin.isNegative() || unknownTtlMin.isZero() || unknownTtlMax.compareTo(unknownTtlMin) < 0) {
			throw new IllegalArgumentException("unknown-ttl-min must be positive and at most unknown-ttl-max");
		}
		if (foundTtl.isNegative() || foundTtl.isZero()) {
			throw new IllegalArgumentException("found-ttl must be positive");
		}
	}

	record Redis(String host, int port, String password, Duration timeout) {
	}

}
