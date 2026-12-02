package dev.simi.waybill.tracking;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * The connection to the cache's own Redis (architecture.md, "Cache"). Deliberately not a
 * RedisConnectionFactory bean: Boot's would back off, and sessions and rate limits would
 * quietly follow it here.
 */
final class LookupCacheRedis implements DisposableBean {

	private final LettuceConnectionFactory factory;

	private final StringRedisTemplate template;

	LookupCacheRedis(LookupCacheProperties.Redis properties) {
		RedisStandaloneConfiguration server = new RedisStandaloneConfiguration(properties.host(), properties.port());
		if (properties.password() != null && !properties.password().isEmpty()) {
			server.setPassword(properties.password());
		}
		// Rejecting commands while disconnected, instead of queueing them until the
		// timeout, makes a dead cache cost nothing per request once it has dropped.
		LettuceClientConfiguration client = LettuceClientConfiguration.builder()
			.commandTimeout(properties.timeout())
			.clientOptions(ClientOptions.builder()
				.socketOptions(SocketOptions.builder().connectTimeout(properties.timeout()).build())
				.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
				.build())
			.build();
		factory = new LettuceConnectionFactory(server, client);
		factory.afterPropertiesSet();
		factory.start();
		template = new StringRedisTemplate(factory);
	}

	StringRedisTemplate template() {
		return template;
	}

	@Override
	public void destroy() {
		factory.destroy();
	}

}
