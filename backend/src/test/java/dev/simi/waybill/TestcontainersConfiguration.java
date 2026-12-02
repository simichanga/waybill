package dev.simi.waybill;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

// Image versions come from the surefire environmentVariables in pom.xml. Public for the
// feature packages' tests.
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	public static final String CACHE_REDIS_PASSWORD = "test";

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgresContainer() {
		return new PostgreSQLContainer(DockerImageName.parse(System.getenv("POSTGRES_IMAGE")));
	}

	@Bean
	@ServiceConnection
	RabbitMQContainer rabbitContainer() {
		return new RabbitMQContainer(DockerImageName.parse(System.getenv("RABBITMQ_IMAGE")));
	}

	@Bean
	@ServiceConnection(name = "redis")
	GenericContainer<?> redisContainer() {
		return new GenericContainer<>(DockerImageName.parse(System.getenv("REDIS_IMAGE"))).withExposedPorts(6379);
	}

	// The lookup cache's own Redis. No @ServiceConnection: that would claim
	// spring.data.redis, which is the session Redis above.
	@Bean
	GenericContainer<?> cacheRedisContainer() {
		return new GenericContainer<>(DockerImageName.parse(System.getenv("REDIS_IMAGE"))).withExposedPorts(6379)
			.withCommand("redis-server", "--requirepass", CACHE_REDIS_PASSWORD, "--maxmemory-policy", "allkeys-lru",
					"--save", "");
	}

	@Bean
	DynamicPropertyRegistrar cacheRedisProperties(GenericContainer<?> cacheRedisContainer) {
		return registry -> {
			registry.add("app.tracking.lookup-cache.redis.host", cacheRedisContainer::getHost);
			registry.add("app.tracking.lookup-cache.redis.port", () -> cacheRedisContainer.getMappedPort(6379));
			registry.add("app.tracking.lookup-cache.redis.password", () -> CACHE_REDIS_PASSWORD);
		};
	}

}
