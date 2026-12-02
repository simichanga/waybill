package dev.simi.waybill.tracking;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import dev.simi.waybill.TestcontainersConfiguration;

import static org.assertj.core.api.Assertions.assertThat;

// The dev seed (backend/src/dev/db/seed) writes smallint codes by hand. These check it
// against the Java enums and the S10 rules, so a typo there fails here.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class SeedDataTests {

	private static final Path SEED = Path.of("src", "dev", "db", "seed", "R__tracking_seed.sql");

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private TransactionTemplate transaction;

	@Test
	void seededNumbersAreValidS10() {
		List<String> codes = jdbc.sql("SELECT code FROM tracking.item_number WHERE kind = :kind")
			.param("kind", NumberKind.S10.code())
			.query(String.class)
			.list();

		assertThat(codes).hasSizeGreaterThanOrEqualTo(9)
			.allSatisfy(code -> assertThat(AwbNumber.parse(code).code()).isEqualTo(code));
	}

	@Test
	void everyItemsStatusFollowsFromItsEvents() {
		Map<UUID, List<Event>> eventsByItem = jdbc
			.sql("SELECT item_id, occurred_at, event_type FROM tracking.tracking_event")
			.query((rs, row) -> new Event(rs.getObject("item_id", UUID.class),
					rs.getObject("occurred_at", OffsetDateTime.class), EventType.fromCode(rs.getShort("event_type"))))
			.list()
			.stream()
			.collect(Collectors.groupingBy(Event::itemId));
		// Seeded items only: other tests write ZZ numbers, some of them breaking this
		// rule on purpose (a terminal status that stays put).
		List<Item> items = jdbc.sql("""
				SELECT i.id, i.status, i.status_precedence, i.status_occurred_at FROM tracking.item i
				JOIN tracking.item_number n ON n.item_id = i.id AND n.item_month = i.item_month
				WHERE n.code NOT LIKE 'ZZ%'
				""")
			.query((rs, row) -> new Item(rs.getObject("id", UUID.class), TrackingStatus.fromCode(rs.getShort("status")),
					rs.getShort("status_precedence"), rs.getObject("status_occurred_at", OffsetDateTime.class)))
			.list();

		assertThat(items).isNotEmpty().allSatisfy(item -> {
			Event latest = eventsByItem.get(item.id())
				.stream()
				.max(Comparator.comparing(Event::occurredAt).thenComparing(event -> event.type().precedence()))
				.orElseThrow();
			assertThat(item.status()).as(item.id().toString()).isEqualTo(latest.type().status());
			assertThat(item.precedence()).isEqualTo(latest.type().precedence());
			assertThat(item.statusOccurredAt().toInstant()).isEqualTo(latest.occurredAt().toInstant());
		});
	}

	@Test
	void theBagScanSharesOneSourceEventAcrossItems() {
		// Seeded bags only: BagIngestionTests writes bags of ZZ numbers.
		int items = jdbc.sql("""
				SELECT max(n) FROM (
				    SELECT count(*) AS n FROM tracking.tracking_event e
				    JOIN tracking.item_number num ON num.item_id = e.item_id AND num.item_month = e.item_month
				    WHERE e.bag_id IS NOT NULL AND num.code NOT LIKE 'ZZ%'
				    GROUP BY e.source, e.source_event_id) scans
				""").query(Integer.class).single();

		assertThat(items).isEqualTo(2);
		// And each names a bag that was closed with that item in it.
		assertThat(jdbc.sql("""
				SELECT count(*) FROM tracking.tracking_event e
				JOIN tracking.item_number num ON num.item_id = e.item_id AND num.item_month = e.item_month
				WHERE e.bag_id IS NOT NULL AND num.code NOT LIKE 'ZZ%'
				  AND NOT EXISTS (SELECT 1 FROM tracking.bag_item i WHERE i.bag_id = e.bag_id AND i.code = num.code)
				""").query(Integer.class).single()).isZero();
	}

	@Test
	void rerunningTheSeedChangesNothing() throws IOException {
		String script = Files.readString(SEED);
		long before = rowCount();

		transaction.executeWithoutResult(status -> jdbcTemplate.execute(script));

		assertThat(rowCount()).isEqualTo(before);
	}

	private long rowCount() {
		return jdbc.sql("""
				SELECT (SELECT count(*) FROM tracking.item) + (SELECT count(*) FROM tracking.tracking_event)
				    + (SELECT count(*) FROM tracking.item_number) + (SELECT count(*) FROM tracking.facility)
				""").query(Long.class).single();
	}

	private record Event(UUID itemId, OffsetDateTime occurredAt, EventType type) {
	}

	private record Item(UUID id, TrackingStatus status, short precedence, OffsetDateTime statusOccurredAt) {
	}

}
