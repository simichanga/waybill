package dev.simi.waybill.tracking;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.simi.waybill.TestcontainersConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The invariants V1 promises, checked against real Postgres. All tests share one
// database, so each works on its own items and doesn't count rows globally.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class TrackingSchemaTests {

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private MeterRegistry meters;

	@Test
	void migrationCreatesThisMonthAndThreeAhead() {
		LocalDate thisMonth = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1);

		for (int i = 0; i <= 3; i++) {
			LocalDate month = thisMonth.plusMonths(i);
			assertThat(partitionExists("item", month)).as("item %s", month).isTrue();
			assertThat(partitionExists("tracking_event", month)).as("tracking_event %s", month).isTrue();
			assertThat(partitionExists("bag_item", month)).as("bag_item %s", month).isTrue();
		}
	}

	@Test
	void theAppChecksPartitionsAtStartup() {
		// The scheduler runs the first check right after startup, on its own thread.
		await().atMost(Duration.ofSeconds(10))
			.untilAsserted(
					() -> assertThat(meters.get("tracking.partitions.months.ready").gauge().value()).isEqualTo(3));
	}

	@Test
	void thereIsNoDefaultPartition() {
		List<Long> defaults = jdbc.sql("""
				SELECT partdefid::bigint FROM pg_partitioned_table
				WHERE partrelid IN ('tracking.item'::regclass, 'tracking.tracking_event'::regclass)
				""").query(Long.class).list();

		assertThat(defaults).containsExactly(0L, 0L);
	}

	@Test
	void partitionsCarryTheirStorageOptions() {
		String month = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1).toString().substring(0, 7).replace('-', '_');

		assertThat(reloptions("item_" + month)).contains("fillfactor=85");
		assertThat(reloptions("tracking_event_" + month)).contains("autovacuum_vacuum_insert_scale_factor=0.005");
		assertThat(reloptions("bag_item_" + month)).contains("autovacuum_vacuum_insert_scale_factor=0.005");
	}

	@Test
	void itemMonthMustMatchTheMonthInsideTheId() {
		UUID id = newItemId();
		LocalDate wrongMonth = monthOf(id).plusMonths(1);

		assertThatThrownBy(() -> insertItem(id, wrongMonth)).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("item_month_matches_id");
	}

	@Test
	void eventMonthMustMatchTheItem() {
		UUID itemId = newItemId();
		LocalDate wrongMonth = monthOf(itemId).plusMonths(1);

		assertThatThrownBy(() -> insertEvent(itemId, wrongMonth, UUID.randomUUID()))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("tracking_event_month_matches_item");
	}

	@Test
	void theSameSourceEventIsRecordedOnce() {
		UUID itemId = newItemId();
		UUID sourceEventId = jdbc.sql("SELECT uuidv7()").query(UUID.class).single();
		insertEvent(itemId, monthOf(itemId), sourceEventId);

		// The error names the partition's index (generated name), not the parent's
		// constraint, so check the kind of error. The primary key can't be what
		// clashes: every insert gets a fresh id.
		assertThatThrownBy(() -> insertEvent(itemId, monthOf(itemId), sourceEventId))
			.isInstanceOf(DuplicateKeyException.class)
			.hasMessageContaining("source_event_id");
	}

	@Test
	void oneBagScanCanLandOnManyItems() {
		UUID bagScanId = jdbc.sql("SELECT uuidv7()").query(UUID.class).single();

		insertEvent(newItemId(), currentMonth(), bagScanId);
		insertEvent(newItemId(), currentMonth(), bagScanId);
	}

	@Test
	void anEventForAMonthWithNoPartitionFails() {
		// Far enough ahead that no test creates it.
		UUID itemId = jdbc.sql("SELECT uuidv7(interval '30 years')").query(UUID.class).single();

		assertThatThrownBy(() -> insertEvent(itemId, monthOf(itemId), UUID.randomUUID()))
			.hasMessageContaining("no partition of relation");
	}

	@Test
	void ensurePartitionsIsIdempotent() {
		LocalDate from = currentMonth().minusMonths(30);
		ensurePartitions(from);

		assertThat(ensurePartitions(from)).isZero();
	}

	@Test
	void concurrentRunsCreateEachPartitionOnce() {
		// Older than any other test reaches, so at least 30 months are still missing.
		LocalDate from = currentMonth().minusMonths(60);
		// item, tracking_event and bag_item.
		int missing = 3 * countMissingMonths(from);

		CompletableFuture<Integer> a = CompletableFuture.supplyAsync(() -> ensurePartitions(from));
		CompletableFuture<Integer> b = CompletableFuture.supplyAsync(() -> ensurePartitions(from));

		assertThat(a.join() + b.join()).isEqualTo(missing);
		assertThat(countMissingMonths(from)).isZero();
	}

	@Test
	void ensurePartitionsRefusesANegativeRange() {
		assertThatThrownBy(() -> jdbc.sql("SELECT tracking.ensure_partitions(-1)").query(Integer.class).single())
			.hasMessageContaining("months_ahead must not be negative");
	}

	@Test
	void aTimelineIsAnIndexOnlyScan() {
		UUID itemId = newItemId();
		for (int i = 0; i < 20; i++) {
			insertEvent(itemId, monthOf(itemId), UUID.randomUUID());
		}
		// Other items' events, or a tiny partition makes a sequential scan the cheaper
		// plan.
		jdbc.sql("""
				INSERT INTO tracking.tracking_event (occurred_at, received_at, item_id, id, source_event_id,
				    item_month, utc_offset_minutes, event_type, source)
				SELECT now(), now(), item_id, uuidv7(), uuidv7(),
				    date_trunc('month', uuid_extract_timestamp(item_id) AT TIME ZONE 'UTC')::date, 120, 2, 1
				FROM (SELECT uuidv7() AS item_id FROM generate_series(1, 5000)) items
				""").update();
		// Index-only scans need the visibility map, which vacuum sets.
		jdbc.sql("VACUUM ANALYZE tracking.tracking_event").update();

		List<String> plan = jdbc.sql("""
				EXPLAIN SELECT occurred_at, event_type, facility_id, utc_offset_minutes
				FROM tracking.tracking_event
				WHERE item_id = :itemId AND item_month = :month
				ORDER BY occurred_at, id
				""").param("itemId", itemId).param("month", monthOf(itemId)).query(String.class).list();

		assertThat(String.join("\n", plan)).contains("Index Only Scan");
	}

	private UUID newItemId() {
		return jdbc.sql("SELECT uuidv7()").query(UUID.class).single();
	}

	private LocalDate monthOf(UUID itemId) {
		return jdbc.sql("SELECT date_trunc('month', uuid_extract_timestamp(:id) AT TIME ZONE 'UTC')::date")
			.param("id", itemId)
			.query(LocalDate.class)
			.single();
	}

	private static LocalDate currentMonth() {
		return LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1);
	}

	private void insertItem(UUID id, LocalDate month) {
		jdbc.sql("""
				INSERT INTO tracking.item (status_occurred_at, id, item_month, status, status_precedence)
				VALUES (now(), :id, :month, :status, :precedence)
				""")
			.param("id", id)
			.param("month", month)
			.param("status", TrackingStatus.ANNOUNCED.code())
			.param("precedence", EventType.ANNOUNCED_ELECTRONICALLY.precedence())
			.update();
	}

	private void insertEvent(UUID itemId, LocalDate month, UUID sourceEventId) {
		jdbc.sql("""
				INSERT INTO tracking.tracking_event (occurred_at, received_at, item_id, id, source_event_id,
				    item_month, utc_offset_minutes, event_type, source)
				VALUES (:occurredAt, now(), :itemId, uuidv7(), :sourceEventId, :month, 120, :type, :source)
				""")
			.param("occurredAt", OffsetDateTime.now(ZoneOffset.UTC))
			.param("itemId", itemId)
			.param("sourceEventId", sourceEventId)
			.param("month", month)
			.param("type", EventType.POSTED.code())
			.param("source", EventSource.COUNTER.code())
			.update();
	}

	private int ensurePartitions(LocalDate from) {
		return jdbc.sql("SELECT tracking.ensure_partitions(3, :from)")
			.param("from", from)
			.query(Integer.class)
			.single();
	}

	private int countMissingMonths(LocalDate from) {
		int missing = 0;
		for (LocalDate month = from; !month.isAfter(currentMonth().plusMonths(3)); month = month.plusMonths(1)) {
			if (!partitionExists("item", month)) {
				missing++;
			}
		}
		return missing;
	}

	private boolean partitionExists(String parent, LocalDate month) {
		String name = "tracking.%s_%d_%02d".formatted(parent, month.getYear(), month.getMonthValue());
		return jdbc.sql("SELECT to_regclass(:name) IS NOT NULL").param("name", name).query(Boolean.class).single();
	}

	private String reloptions(String partition) {
		return jdbc.sql("SELECT array_to_string(reloptions, ',') FROM pg_class WHERE oid = to_regclass(:name)")
			.param("name", "tracking." + partition)
			.query(String.class)
			.single();
	}

}
