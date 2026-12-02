package dev.simi.waybill;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.jooq.codegen.GenerationTool;
import org.jooq.meta.jaxb.Configuration;
import org.jooq.meta.jaxb.Database;
import org.jooq.meta.jaxb.Generate;
import org.jooq.meta.jaxb.Generator;
import org.jooq.meta.jaxb.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

// jOOQ's classes are generated from the schema the migrations build, and committed so
// compiling needs no database (the image build compiles inside Docker). This regenerates
// them against the test database and fails if the committed ones differ, so a migration
// without regenerated classes can't pass the build. To regenerate:
//   ./mvnw test -Dtest=JooqCodegenTests -Djooq.regenerate=true
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class JooqCodegenTests {

	private static final Path COMMITTED = Path.of("src", "generated", "java");

	private static final String PACKAGE = "dev.simi.waybill.jooq";

	@Autowired
	private DataSource dataSource;

	@Test
	void generatedClassesMatchTheMigrations(@TempDir Path scratch) throws Exception {
		boolean regenerate = Boolean.getBoolean("jooq.regenerate");
		Path target = regenerate ? COMMITTED : scratch;

		try (Connection connection = dataSource.getConnection()) {
			GenerationTool tool = new GenerationTool();
			tool.setConnection(connection);
			tool.run(configuration(target));
		}

		if (!regenerate) {
			assertThat(contents(scratch)).as("committed jOOQ classes are stale, regenerate them")
				.isEqualTo(contents(COMMITTED));
		}
	}

	private static Configuration configuration(Path target) {
		return new Configuration().withGenerator(new Generator()
			.withDatabase(new Database().withName("org.jooq.meta.postgres.PostgresDatabase")
				.withInputSchema("tracking")
				// Monthly partitions come and go, so generating them would make
				// the output change with the calendar; queries go through the
				// parents. create_partition is ensure_partitions' helper.
				.withExcludes("tracking\\..*_[0-9]{4}_[0-9]{2}|tracking\\.create_partition"))
			// No dates stamped in, so a rerun on the same schema is identical.
			.withGenerate(new Generate().withGeneratedAnnotation(false)
				.withJavaTimeTypes(true)
				.withComments(true)
				.withPojos(false)
				.withRecords(true))
			.withTarget(new Target().withPackageName(PACKAGE).withDirectory(target.toString()).withClean(true)));
	}

	private static Map<String, String> contents(Path root) throws IOException {
		Path base = root.resolve(PACKAGE.replace('.', '/'));
		Map<String, String> files = new TreeMap<>();
		if (!Files.isDirectory(base)) {
			return files;
		}
		try (Stream<Path> paths = Files.walk(base)) {
			paths.filter(Files::isRegularFile).forEach(path -> {
				try {
					// CRLF in a Windows checkout isn't a difference.
					files.put(base.relativize(path).toString().replace('\\', '/'),
							Files.readString(path).replace("\r\n", "\n"));
				}
				catch (IOException ex) {
					throw new UncheckedIOException(ex);
				}
			});
		}
		return files;
	}

}
