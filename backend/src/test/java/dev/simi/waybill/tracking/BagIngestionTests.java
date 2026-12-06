package dev.simi.waybill.tracking;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.simi.waybill.TestcontainersConfiguration;
import dev.simi.waybill.tracking.BagIngestion.ClosingOutcome;
import dev.simi.waybill.tracking.BagIngestion.ClosingResult;
import dev.simi.waybill.tracking.BagIngestion.ScanOutcome;
import dev.simi.waybill.tracking.BagIngestion.ScanResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static dev.simi.waybill.tracking.EventType.ANNOUNCED_ELECTRONICALLY;
import static dev.simi.waybill.tracking.EventType.ARRIVED_AT_SORTING_CENTRE;
import static dev.simi.waybill.tracking.EventType.DEPARTED_SORTING_CENTRE;
import static dev.simi.waybill.tracking.EventType.DELIVERED;
import static dev.simi.waybill.tracking.EventType.POSTED;
import static dev.simi.waybill.tracking.ScanIngestionTests.newNumber;
import static dev.simi.waybill.tracking.ScanIngestionTests.scan;

// Against real Postgres. Every test makes its own bag codes and numbers, since all share
// one database.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class BagIngestionTests {

	private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);

	private static final String FACILITY = "RO-B-SC";

	@Autowired
	private BagIngestion bags;

	@Autowired
	private ScanIngestion ingestion;

	@Autowired
	private TrackingRepository lookup;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void aBagScanLandsOnEveryItemsTimelineWithTheBag() {
		List<AwbNumber> items = announced(3);
		String bag = newBagCode();
		bags.close(closing(bag, items));

		ScanResult result = bags.scan(bagScan(bag, ARRIVED_AT_SORTING_CENTRE, NOW.minusSeconds(60)));

		assertThat(result.outcome()).isEqualTo(ScanOutcome.EXPANDED);
		assertThat(result.expanded().written()).isEqualTo(3);
		for (AwbNumber number : items) {
			TrackedItem item = lookup.findByNumber(number).orElseThrow();
			assertThat(item.status()).isEqualTo(TrackingStatus.IN_TRANSIT);
			assertThat(item.events()).extracting(TrackedItem.TimelineEvent::type)
				.containsExactly(ANNOUNCED_ELECTRONICALLY, ARRIVED_AT_SORTING_CENTRE);
		}
		assertThat(eventsInBag(bag)).isEqualTo(3);
	}

	@Test
	void aBagScanSentAgainWritesNothing() {
		List<AwbNumber> items = announced(3);
		String bag = newBagCode();
		bags.close(closing(bag, items));
		BagScan scan = bagScan(bag, ARRIVED_AT_SORTING_CENTRE, NOW.minusSeconds(60));
		bags.scan(scan);

		ScanResult again = bags.scan(scan);

		assertThat(again.expanded().written()).isZero();
		assertThat(again.expanded().duplicates()).isEqualTo(3);
		assertThat(eventsInBag(bag)).isEqualTo(3);
	}

	@Test
	void aScanBeforeTheManifestIsHeldThenExpanded() {
		List<AwbNumber> items = announced(2);
		String bag = newBagCode();

		ScanResult early = bags.scan(bagScan(bag, DEPARTED_SORTING_CENTRE, NOW.minusSeconds(60)));
		assertThat(early.outcome()).isEqualTo(ScanOutcome.HELD);
		assertThat(held(bag)).isEqualTo(1);

		ClosingResult closed = bags.close(closing(bag, items));

		assertThat(closed.outcome()).isEqualTo(ClosingOutcome.CLOSED);
		assertThat(closed.expanded().written()).isEqualTo(2);
		assertThat(held(bag)).isZero();
		assertThat(lookup.findByNumber(items.get(0)).orElseThrow().events()).extracting(TrackedItem.TimelineEvent::type)
			.containsExactly(ANNOUNCED_ELECTRONICALLY, DEPARTED_SORTING_CENTRE);
	}

	@Test
	void theSameClosingIsADuplicateAndAnotherOneAConflict() {
		List<AwbNumber> items = announced(2);
		String bag = newBagCode();
		BagClosing closing = closing(bag, items);
		bags.close(closing);

		assertThat(bags.close(closing).outcome()).isEqualTo(ClosingOutcome.DUPLICATE);
		assertThat(bags.close(closing(bag, announced(1))).outcome()).isEqualTo(ClosingOutcome.CONFLICT);
		// The first manifest stands.
		assertThat(jdbc.sql("""
				SELECT count(*) FROM tracking.bag_item i JOIN tracking.bag b ON b.id = i.bag_id
				WHERE b.code = :code""").param("code", bag).query(Integer.class).single()).isEqualTo(2);
	}

	// Sealed before the item was announced: the bag scan waits in late_event like any
	// scan for an unknown number, and keeps its bag when the item takes it over.
	@Test
	void anItemAnnouncedAfterItsBagScanKeepsTheBag() {
		AwbNumber number = newNumber();
		String bag = newBagCode();
		bags.close(closing(bag, List.of(number)));

		ScanResult result = bags.scan(bagScan(bag, ARRIVED_AT_SORTING_CENTRE, NOW.minusSeconds(60)));
		assertThat(result.expanded().late()).isEqualTo(1);

		ingestion.ingest(List.of(scan(number, POSTED, NOW.minusSeconds(3600))));

		assertThat(lookup.findByNumber(number).orElseThrow().events()).extracting(TrackedItem.TimelineEvent::type)
			.containsExactly(POSTED, ARRIVED_AT_SORTING_CENTRE);
		assertThat(eventsInBag(bag)).isEqualTo(1);
	}

	// Over two chunks' worth, none announced, so each chunk also takes an advisory lock
	// per number.
	@Test
	void aLargeBagIsExpandedInChunks() {
		List<AwbNumber> items = distinctNumbers(2 * ScanIngestion.MAX_BATCH + 500);
		String bag = newBagCode();
		bags.close(closing(bag, items));

		BagScan scan = bagScan(bag, ARRIVED_AT_SORTING_CENTRE, NOW.minusSeconds(60));
		ScanResult result = bags.scan(scan);

		assertThat(result.expanded().late()).isEqualTo(items.size());
		assertThat(lateInBag(bag)).isEqualTo(items.size());

		// Every chunk dedups on its own, so resending writes nothing anywhere.
		ScanResult again = bags.scan(scan);
		assertThat(again.expanded().late()).isZero();
		assertThat(again.expanded().written()).isZero();
		assertThat(again.expanded().duplicates()).isEqualTo(items.size());
		assertThat(lateInBag(bag)).isEqualTo(items.size());
	}

	@Test
	void aManifestListingAnItemTwiceHoldsItOnce() {
		AwbNumber number = newNumber();
		String bag = newBagCode();

		bags.close(closing(bag, List.of(number, number)));

		assertThat(jdbc.sql("SELECT item_count FROM tracking.bag WHERE code = :code")
			.param("code", bag)
			.query(Integer.class)
			.single()).isEqualTo(1);
	}

	// Whichever commits first, the scan is expanded exactly once.
	@Test
	void aClosingAndAScanRacingNeverLoseTheScan() {
		for (int i = 0; i < 20; i++) {
			List<AwbNumber> items = announced(2);
			String bag = newBagCode();
			BagScan scan = bagScan(bag, ARRIVED_AT_SORTING_CENTRE, NOW.minusSeconds(60));

			CompletableFuture<?> closing = CompletableFuture.runAsync(() -> bags.close(closing(bag, items)));
			CompletableFuture<?> scanning = CompletableFuture.runAsync(() -> bags.scan(scan));
			CompletableFuture.allOf(closing, scanning).join();

			assertThat(eventsInBag(bag)).as("round %d", i).isEqualTo(2);
			assertThat(held(bag)).isZero();
		}
	}

	@Test
	void aScanOfAnotherClientsBagWritesNothing() {
		List<AwbNumber> items = announced(2);
		String bag = newBagCode();
		bags.close(closing(bag, items, "acme"));

		ScanResult result = bags.scan(bagScan(bag, DELIVERED, NOW.minusSeconds(60), "other"));

		assertThat(result.outcome()).isEqualTo(ScanOutcome.NOT_OWNER);
		assertThat(eventsInBag(bag)).isZero();
		assertThat(lookup.findByNumber(items.get(0)).orElseThrow().status()).isNotEqualTo(TrackingStatus.DELIVERED);
	}

	// A scan can beat the closing, and then nobody knows the owner yet. The closing
	// settles it: the owner's held scans land, anyone else's are dropped.
	@Test
	void aHeldScanFromAnotherClientIsDroppedWhenTheOwnerCloses() {
		List<AwbNumber> items = announced(2);
		String bag = newBagCode();
		bags.scan(bagScan(bag, DELIVERED, NOW.minusSeconds(120), "other"));
		bags.scan(bagScan(bag, DEPARTED_SORTING_CENTRE, NOW.minusSeconds(60), "acme"));
		assertThat(held(bag)).isEqualTo(2);

		ClosingResult closed = bags.close(closing(bag, items, "acme"));

		assertThat(closed.expanded().written()).isEqualTo(2);
		assertThat(held(bag)).isZero();
		assertThat(lookup.findByNumber(items.get(0)).orElseThrow().events()).extracting(TrackedItem.TimelineEvent::type)
			.containsExactly(ANNOUNCED_ELECTRONICALLY, DEPARTED_SORTING_CENTRE);
	}

	@Test
	void anUnknownFacilityIsRejected() {
		String bag = newBagCode();
		BagScan scan = new BagScan(EventSource.HANDHELD, UuidV7.now(), bag, ARRIVED_AT_SORTING_CENTRE,
				NOW.minusSeconds(60), 120, "RO-NOPE", NOW);

		assertThat(bags.scan(scan).outcome()).isEqualTo(ScanOutcome.UNKNOWN_FACILITY);
		assertThat(held(bag)).isZero();
	}

	@Test
	void aBirthEventIsNotABagScan() {
		assertThatThrownBy(() -> bagScan(newBagCode(), POSTED, NOW)).isInstanceOf(IllegalArgumentException.class);
	}

	private List<AwbNumber> announced(int count) {
		List<AwbNumber> numbers = distinctNumbers(count);
		ingestion.ingest(numbers.stream()
			.map(number -> scan(number, ANNOUNCED_ELECTRONICALLY, NOW.minusSeconds(7200)))
			.toList());
		return numbers;
	}

	// newNumber is random; a few thousand of them can repeat.
	private static List<AwbNumber> distinctNumbers(int count) {
		Set<AwbNumber> numbers = new LinkedHashSet<>();
		while (numbers.size() < count) {
			numbers.add(newNumber());
		}
		return List.copyOf(numbers);
	}

	private static String newBagCode() {
		return "TESTBAG" + ThreadLocalRandom.current().nextLong(1_000_000_000_000L);
	}

	private static BagClosing closing(String code, List<AwbNumber> items) {
		return new BagClosing(EventSource.HANDHELD, UuidV7.now(), code, NOW.minusSeconds(600), 120, FACILITY, NOW,
				items);
	}

	private static BagScan bagScan(String code, EventType type, Instant occurredAt) {
		return new BagScan(EventSource.HANDHELD, UuidV7.now(), code, type, occurredAt, 120, FACILITY, NOW);
	}

	private static BagClosing closing(String code, List<AwbNumber> items, String clientId) {
		return new BagClosing(EventSource.INTEGRATOR, UuidV7.now(), code, NOW.minusSeconds(600), 120, FACILITY, NOW,
				items, clientId);
	}

	private static BagScan bagScan(String code, EventType type, Instant occurredAt, String clientId) {
		return new BagScan(EventSource.INTEGRATOR, UuidV7.now(), code, type, occurredAt, 120, FACILITY, NOW,
				clientId);
	}

	private UUID bagId(String code) {
		return jdbc.sql("SELECT id FROM tracking.bag WHERE code = :code")
			.param("code", code)
			.query(UUID.class)
			.single();
	}

	private int eventsInBag(String code) {
		return jdbc.sql("SELECT count(*) FROM tracking.tracking_event WHERE bag_id = :bag")
			.param("bag", bagId(code))
			.query(Integer.class)
			.single();
	}

	private int lateInBag(String code) {
		return jdbc.sql("SELECT count(*) FROM tracking.late_event WHERE bag_id = :bag")
			.param("bag", bagId(code))
			.query(Integer.class)
			.single();
	}

	private int held(String code) {
		return jdbc.sql("SELECT count(*) FROM tracking.held_bag_scan WHERE bag_code = :code")
			.param("code", code)
			.query(Integer.class)
			.single();
	}

}
