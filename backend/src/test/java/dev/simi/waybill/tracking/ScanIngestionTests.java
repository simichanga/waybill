package dev.simi.waybill.tracking;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.simi.waybill.TestcontainersConfiguration;
import dev.simi.waybill.tracking.ScanIngestion.IngestionResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static dev.simi.waybill.tracking.EventType.ANNOUNCED_ELECTRONICALLY;
import static dev.simi.waybill.tracking.EventType.ARRIVED_AT_SORTING_CENTRE;
import static dev.simi.waybill.tracking.EventType.DELIVERED;
import static dev.simi.waybill.tracking.EventType.DEPARTED_SORTING_CENTRE;
import static dev.simi.waybill.tracking.EventType.POSTED;
import static dev.simi.waybill.tracking.EventType.RETURN_STARTED;

// Against real Postgres, through the lookup where that's what a caller would see. All
// tests share one database, so each makes its own numbers.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class ScanIngestionTests {

	// Millisecond precision, what a timestamptz round trip keeps.
	private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);

	@Autowired
	private ScanIngestion ingestion;

	@Autowired
	private TrackingRepository lookup;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aBirthEventCreatesTheItem() {
		AwbNumber number = newNumber();

		IngestionResult result = ingestion.ingest(List.of(scan(number, ANNOUNCED_ELECTRONICALLY, NOW)));

		assertThat(result.written()).isEqualTo(1);
		assertThat(result.changed()).containsExactly(number.code());
		TrackedItem item = lookup.findByNumber(number).orElseThrow();
		assertThat(item.status()).isEqualTo(TrackingStatus.ANNOUNCED);
		assertThat(item.events()).extracting(TrackedItem.TimelineEvent::type).containsExactly(ANNOUNCED_ELECTRONICALLY);
	}

	@Test
	void aLaterScanMovesTheStatusAndAnEarlierOneDoesNot() {
		AwbNumber number = newNumber();
		ingestion.ingest(List.of(scan(number, POSTED, NOW.minusSeconds(7200)),
				scan(number, DEPARTED_SORTING_CENTRE, NOW.minusSeconds(3600))));

		// Synced late from an offline device: on the timeline, but not the status.
		ingestion.ingest(List.of(scan(number, ARRIVED_AT_SORTING_CENTRE, NOW.minusSeconds(5400))));

		TrackedItem item = lookup.findByNumber(number).orElseThrow();
		assertThat(item.statusPrecedence()).isEqualTo(DEPARTED_SORTING_CENTRE.precedence());
		assertThat(item.statusOccurredAt()).isEqualTo(NOW.minusSeconds(3600));
		assertThat(item.events()).extracting(TrackedItem.TimelineEvent::type)
			.containsExactly(POSTED, ARRIVED_AT_SORTING_CENTRE, DEPARTED_SORTING_CENTRE);
	}

	@Test
	void onATiePrecedenceWinsWhateverTheArrivalOrder() {
		AwbNumber number = newNumber();
		ingestion.ingest(List.of(scan(number, POSTED, NOW.minusSeconds(60))));

		ingestion.ingest(List.of(scan(number, DEPARTED_SORTING_CENTRE, NOW)));
		ingestion.ingest(List.of(scan(number, ARRIVED_AT_SORTING_CENTRE, NOW)));

		assertThat(lookup.findByNumber(number).orElseThrow().statusPrecedence())
			.isEqualTo(DEPARTED_SORTING_CENTRE.precedence());
	}

	@Test
	void retryingABatchWritesNothing() {
		AwbNumber number = newNumber();
		List<Scan> batch = List.of(scan(number, POSTED, NOW.minusSeconds(60)), scan(number, DELIVERED, NOW));
		ingestion.ingest(batch);

		IngestionResult retry = ingestion.ingest(batch);

		assertThat(retry.written()).isZero();
		assertThat(retry.duplicates()).isEqualTo(2);
		assertThat(retry.changed()).isEmpty();
		assertThat(lookup.findByNumber(number).orElseThrow().events()).hasSize(2);
	}

	@Test
	void theSameScanTwiceInOneBatchIsWrittenOnce() {
		AwbNumber number = newNumber();
		Scan posted = scan(number, POSTED, NOW);

		IngestionResult result = ingestion.ingest(List.of(posted, posted));

		assertThat(result.written()).isEqualTo(1);
		assertThat(result.duplicates()).isEqualTo(1);
	}

	@Test
	void aTerminalStatusStaysPut() {
		AwbNumber number = newNumber();
		ingestion.ingest(
				List.of(scan(number, POSTED, NOW.minusSeconds(120)), scan(number, DELIVERED, NOW.minusSeconds(60))));

		ingestion.ingest(List.of(scan(number, RETURN_STARTED, NOW)));

		TrackedItem item = lookup.findByNumber(number).orElseThrow();
		assertThat(item.status()).isEqualTo(TrackingStatus.DELIVERED);
		assertThat(item.events()).hasSize(3);
	}

	@Test
	void aScanForAnUnknownNumberIsKeptAsLate() {
		AwbNumber number = newNumber();

		IngestionResult result = ingestion.ingest(List.of(scan(number, ARRIVED_AT_SORTING_CENTRE, NOW)));

		assertThat(result.late()).isEqualTo(1);
		assertThat(result.changed()).isEmpty();
		assertThat(lookup.findByNumber(number)).isEmpty();
		assertThat(lateReasons(number)).containsExactly(LateEventReason.NO_ITEM);
	}

	@Test
	void aScanThatBeatItsBirthScanIsAdopted() {
		AwbNumber number = newNumber();
		ingestion.ingest(List.of(scan(number, ARRIVED_AT_SORTING_CENTRE, NOW)));

		IngestionResult birth = ingestion.ingest(List.of(scan(number, POSTED, NOW.minusSeconds(3600))));

		assertThat(birth.written()).isEqualTo(2);
		assertThat(lateReasons(number)).isEmpty();
		TrackedItem item = lookup.findByNumber(number).orElseThrow();
		assertThat(item.status()).isEqualTo(TrackingStatus.IN_TRANSIT);
		assertThat(item.events()).extracting(TrackedItem.TimelineEvent::type)
			.containsExactly(POSTED, ARRIVED_AT_SORTING_CENTRE);
	}

	@Test
	void aLateScanFromLongBeforeTheBirthStaysLate() {
		AwbNumber number = newNumber();
		Instant longBefore = NOW.minus(ScanIngestion.MAX_BEFORE_ITEM).minusSeconds(3600);
		ingestion.ingest(List.of(scan(number, DELIVERED, longBefore)));

		ingestion.ingest(List.of(scan(number, POSTED, NOW)));

		assertThat(lateReasons(number)).containsExactly(LateEventReason.NO_ITEM);
		assertThat(lookup.findByNumber(number).orElseThrow().events()).hasSize(1);
	}

	@Test
	void aBirthAndAScanInConcurrentBatchesBothLand() {
		// The race the number lock closes: whichever batch commits second has to see
		// the other's work. Repeated, since one run may not interleave.
		for (int i = 0; i < 20; i++) {
			AwbNumber number = newNumber();
			CompletableFuture<IngestionResult> birth = CompletableFuture
				.supplyAsync(() -> ingestion.ingest(List.of(scan(number, POSTED, NOW.minusSeconds(60)))));
			CompletableFuture<IngestionResult> scan = CompletableFuture
				.supplyAsync(() -> ingestion.ingest(List.of(scan(number, ARRIVED_AT_SORTING_CENTRE, NOW))));
			CompletableFuture.allOf(birth, scan).join();

			assertThat(lookup.findByNumber(number).orElseThrow().events()).as(number.code()).hasSize(2);
			assertThat(lateReasons(number)).isEmpty();
		}
	}

	@Test
	void aScanFromBeforeTheItemIsKeptAsLate() {
		AwbNumber number = newNumber();
		ingestion.ingest(List.of(scan(number, POSTED, NOW)));

		Instant longBefore = NOW.minus(ScanIngestion.MAX_BEFORE_ITEM).minusSeconds(3600);
		IngestionResult result = ingestion.ingest(List.of(scan(number, DELIVERED, longBefore)));

		assertThat(result.late()).isEqualTo(1);
		assertThat(lateReasons(number)).containsExactly(LateEventReason.BEFORE_ITEM);
		assertThat(lookup.findByNumber(number).orElseThrow().events()).hasSize(1);
	}

	@Test
	void aClockRunningAheadIsClampedAndKept() {
		AwbNumber number = newNumber();
		Instant deviceTime = NOW.plus(Duration.ofHours(1));

		ingestion.ingest(List.of(scan(number, POSTED, deviceTime)));

		OffsetDateTime[] stored = jdbc.sql("""
				SELECT e.occurred_at, e.device_occurred_at FROM tracking.tracking_event e
				JOIN tracking.item_number n ON n.item_id = e.item_id AND n.item_month = e.item_month
				WHERE n.code = :code
				""")
			.param("code", number.code())
			.query((rs,
					row) -> new OffsetDateTime[] { rs.getObject(1, OffsetDateTime.class),
							rs.getObject(2, OffsetDateTime.class) })
			.single();
		assertThat(stored[0].toInstant()).isEqualTo(NOW);
		assertThat(stored[1].toInstant()).isEqualTo(deviceTime);
	}

	@Test
	void anUnknownFacilityRejectsOnlyThatScan() {
		AwbNumber number = newNumber();
		Scan bad = new Scan(EventSource.HANDHELD, newSourceEventId(), number, ARRIVED_AT_SORTING_CENTRE, NOW, 120,
				"NO-SUCH-PLACE", NOW);

		IngestionResult result = ingestion.ingest(List.of(scan(number, POSTED, NOW.minusSeconds(60)), bad));

		assertThat(result.written()).isEqualTo(1);
		assertThat(result.rejected()).containsExactly(bad);
	}

	@Test
	void aKnownFacilityIsRecorded() {
		AwbNumber number = newNumber();
		Scan atCluj = new Scan(EventSource.HANDHELD, newSourceEventId(), number, POSTED, NOW, 120, "RO-CJ-OP1", NOW);

		ingestion.ingest(List.of(atCluj));

		assertThat(lookup.findByNumber(number).orElseThrow().events().getFirst().facility().countyCode())
			.isEqualTo("RO-CJ");
	}

	@Test
	void twoBatchesCreatingOneNumberMakeOneItem() {
		AwbNumber number = newNumber();

		CompletableFuture<IngestionResult> a = CompletableFuture
			.supplyAsync(() -> ingestion.ingest(List.of(scan(number, ANNOUNCED_ELECTRONICALLY, NOW))));
		CompletableFuture<IngestionResult> b = CompletableFuture
			.supplyAsync(() -> ingestion.ingest(List.of(scan(number, POSTED, NOW.plusSeconds(1)))));
		CompletableFuture.allOf(a, b).join();

		int items = jdbc.sql("SELECT count(*) FROM tracking.item_number WHERE code = :code")
			.param("code", number.code())
			.query(Integer.class)
			.single();
		assertThat(items).isEqualTo(1);
		assertThat(lookup.findByNumber(number).orElseThrow().events()).hasSize(2);
	}

	// S10 numbers can be reused after 12 months, and nothing gets archived yet, so the
	// old item is still there when a number comes back. The new parcel needs its own
	// item, and the lookup should show the new one.
	@Test
	void aReusedNumberStartsANewItem() {
		AwbNumber number = newNumber();
		Instant thirteenMonthsAgo = monthsAgo(13);
		ingestion.ingest(List.of(scan(number, POSTED, thirteenMonthsAgo),
				scan(number, DELIVERED, thirteenMonthsAgo.plus(Duration.ofDays(2)))));

		ingestion.ingest(List.of(scan(number, POSTED, NOW)));

		int items = jdbc.sql("SELECT count(*) FROM tracking.item_number WHERE code = :code")
			.param("code", number.code())
			.query(Integer.class)
			.single();
		assertThat(items).as("items holding %s", number.code()).isEqualTo(2);
		TrackedItem item = lookup.findByNumber(number).orElseThrow();
		assertThat(item.statusOccurredAt()).isEqualTo(NOW);
		assertThat(item.events()).extracting(TrackedItem.TimelineEvent::type).containsExactly(POSTED);
	}

	// The old item can't take the new parcel's scans either, so until the new birth scan
	// shows up they wait in late_event, the same as for a number we've never seen.
	@Test
	void aScanForAReusedNumberWaitsForItsBirthScan() {
		AwbNumber number = newNumber();
		ingestion.ingest(List.of(scan(number, POSTED, monthsAgo(13))));

		IngestionResult early = ingestion.ingest(List.of(scan(number, ARRIVED_AT_SORTING_CENTRE, NOW)));

		assertThat(early.late()).isEqualTo(1);
		assertThat(lateReasons(number)).containsExactly(LateEventReason.NO_ITEM);

		ingestion.ingest(List.of(scan(number, POSTED, NOW.minusSeconds(3600))));

		assertThat(lateReasons(number)).isEmpty();
		assertThat(lookup.findByNumber(number).orElseThrow().events()).extracting(TrackedItem.TimelineEvent::type)
			.containsExactly(POSTED, ARRIVED_AT_SORTING_CENTRE);
	}

	@Test
	void aFailedBatchLeavesNothingBehind() {
		// No partition that far ahead, so the item insert fails after the number row
		// went in. A number row left behind would point every later scan at an item
		// that doesn't exist.
		AwbNumber number = newNumber();
		Instant farAhead = NOW.plus(Duration.ofDays(365L * 30));
		Scan unwritable = new Scan(EventSource.INTEGRATOR, newSourceEventId(), number, POSTED, farAhead, 120, null,
				farAhead);

		assertThatThrownBy(() -> ingestion.ingest(List.of(unwritable))).hasMessageContaining("no partition");

		int numbers = jdbc.sql("SELECT count(*) FROM tracking.item_number WHERE code = :code")
			.param("code", number.code())
			.query(Integer.class)
			.single();
		assertThat(numbers).isZero();
	}

	@Test
	void aBatchOverTheCapIsRefused() {
		List<Scan> tooMany = Collections.nCopies(ScanIngestion.MAX_BATCH + 1, scan(newNumber(), POSTED, NOW));

		assertThatThrownBy(() -> ingestion.ingest(tooMany)).isInstanceOf(IllegalArgumentException.class);
	}

	private List<LateEventReason> lateReasons(AwbNumber number) {
		return jdbc.sql("SELECT reason FROM tracking.late_event WHERE code = :code")
			.param("code", number.code())
			.query((rs, row) -> LateEventReason.fromCode(rs.getShort(1)))
			.list();
	}

	// That many months back, with partitions there for an item to go in.
	private Instant monthsAgo(int months) {
		Instant then = NOW.atOffset(ZoneOffset.UTC).minusMonths(months).toInstant();
		jdbc.sql("SELECT tracking.ensure_partitions(3, :from)")
			.param("from", LocalDate.ofInstant(then, ZoneOffset.UTC))
			.query(Integer.class)
			.single();
		return then;
	}

	static Scan scan(AwbNumber number, EventType type, Instant occurredAt) {
		return new Scan(EventSource.INTEGRATOR, newSourceEventId(), number, type, occurredAt, 120, null, NOW);
	}

	// ZZ is a domestic-only S10 range the seed doesn't use. Random serials, since every
	// test class shares one database.
	static AwbNumber newNumber() {
		String serial = "%08d".formatted(ThreadLocalRandom.current().nextInt(100_000_000));
		return S10Number.of("ZZ", serial, "RO");
	}

	// Time-ordered like the sources' ids; the dedup index is cheaper that way.
	private static UUID newSourceEventId() {
		return UuidV7.now();
	}

}
