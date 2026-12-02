package dev.simi.waybill;

import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

// flyway-core without Boot's Flyway module starts fine and never migrates,
// so check that a migrate really ran.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class DatabaseTests {

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private Flyway flyway;

	@Test
	void flywayRunsAgainstTheAppDatabase() {
		// Created on the first migrate, even when there is nothing to apply.
		boolean migrated = jdbc.sql("SELECT to_regclass('flyway_schema_history') IS NOT NULL")
			.query(Boolean.class)
			.single();
		assertThat(migrated).isTrue();
		assertThat(flyway.getConfiguration().getLocations()).extracting(Object::toString)
			.contains("classpath:db/migration");
	}

	@Test
	void databaseIsPostgres18WithNativeUuidv7() {
		int version = jdbc.sql("SELECT current_setting('server_version_num')::int").query(Integer.class).single();
		assertThat(version).isGreaterThanOrEqualTo(180000);

		UUID id = jdbc.sql("SELECT uuidv7()").query(UUID.class).single();
		assertThat(id.version()).isEqualTo(7);
	}

}
