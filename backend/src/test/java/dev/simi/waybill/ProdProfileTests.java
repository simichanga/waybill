package dev.simi.waybill;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springdoc.core.properties.SpringDocConfigProperties.GroupConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.tracing.autoconfigure.TracingProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

// Checks the actual values, since a typo'd key in application-prod.yml is silently ignored.
@ActiveProfiles("prod")
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = { "RATE_LIMIT_WINDOW=1m", "RATE_LIMIT_FLOOD=1000", "RATE_LIMIT_DOCS=300",
		"RATE_LIMIT_ANONYMOUS=30", "RATE_LIMIT_USER=60", "RATE_LIMIT_INTEGRATOR=600" })
class ProdProfileTests {

	@Autowired
	private Environment environment;

	@Autowired
	private TracingProperties tracingProperties;

	@Autowired
	private SpringDocConfigProperties springDocProperties;

	@Test
	void prodProfileOverridesTheDevDefaults() {
		assertThat(environment.getProperty("app.rate-limit.window", Duration.class)).isEqualTo(Duration.ofMinutes(1));
		assertThat(environment.getProperty("app.rate-limit.capacity.flood", Integer.class)).isEqualTo(1000);
		assertThat(environment.getProperty("app.rate-limit.capacity.docs", Integer.class)).isEqualTo(300);
		assertThat(environment.getProperty("app.rate-limit.capacity.anonymous", Integer.class)).isEqualTo(30);
		assertThat(environment.getProperty("app.rate-limit.capacity.user", Integer.class)).isEqualTo(60);
		assertThat(environment.getProperty("app.rate-limit.capacity.integrator", Integer.class)).isEqualTo(600);
		assertThat(tracingProperties.getSampling().getProbability()).isEqualTo(0.1f);
	}

	// The bound list, not Environment lookups: those merge indexes across files,
	// while binding takes the whole list from application-prod.yml.
	@Test
	void prodServesOnlyTheIntegratorsApiGroup() {
		assertThat(springDocProperties.getGroupConfigs()).extracting(GroupConfig::getGroup)
			.containsExactly("integrators");
	}

}
