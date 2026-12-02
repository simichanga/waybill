package dev.simi.waybill.tracking;

import tools.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LookupCacheProperties.class)
class LookupCacheConfig {

	@Bean
	LookupCacheRedis lookupCacheRedis(LookupCacheProperties properties) {
		return new LookupCacheRedis(properties.redis());
	}

	@Bean
	LookupCache lookupCache(LookupCacheRedis redis, TrackingRepository repository, ObjectMapper objectMapper,
			LookupCacheProperties properties, MeterRegistry meterRegistry) {
		return new LookupCache(redis.template(), repository, objectMapper, properties, meterRegistry);
	}

}
