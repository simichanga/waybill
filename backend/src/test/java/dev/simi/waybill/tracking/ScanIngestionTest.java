package dev.simi.waybill.tracking;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import dev.simi.waybill.tracking.ScanRepository.ItemRef;
import dev.simi.waybill.tracking.ScanRepository.Written;

import static org.assertj.core.api.Assertions.assertThat;
import static dev.simi.waybill.tracking.EventType.ANNOUNCED_ELECTRONICALLY;
import static dev.simi.waybill.tracking.EventType.ARRIVED_AT_SORTING_CENTRE;
import static dev.simi.waybill.tracking.EventType.DEPARTED_SORTING_CENTRE;
import static dev.simi.waybill.tracking.EventType.POSTED;

// The rules ScanIngestion applies before any SQL. ScanIngestionTests covers them
// end to end.
class ScanIngestionTest {

	private static final Instant T = Instant.parse("2026-11-26T10:00:00Z");

	private static final AwbNumber A = S10Number.of("ZZ", "10000001", "RO");

	private static final AwbNumber B = S10Number.of("ZZ", "10000002", "RO");

	@Test
	void aClockWithinTheLeadIsBelieved() {
		Scan scan = scan(A, POSTED, T.plus(Scan.MAX_CLOCK_LEAD), T);

		assertThat(scan.effectiveOccurredAt()).isEqualTo(T.plus(Scan.MAX_CLOCK_LEAD));
		assertThat(scan.deviceOccurredAt()).isNull();
	}

	@Test
	void aClockPastTheLeadIsClampedToArrival() {
		Instant ahead = T.plus(Scan.MAX_CLOCK_LEAD).plusMillis(1);
		Scan scan = scan(A, POSTED, ahead, T);

		assertThat(scan.effectiveOccurredAt()).isEqualTo(T);
		assertThat(scan.deviceOccurredAt()).isEqualTo(ahead);
	}

	@Test
	void anItemIsBornFromItsEarliestBirthScan() {
		Scan announced = scan(A, ANNOUNCED_ELECTRONICALLY, T, T);
		Scan posted = scan(A, POSTED, T.plusSeconds(60), T);
		Scan sorted = scan(B, ARRIVED_AT_SORTING_CENTRE, T, T);

		assertThat(ScanIngestion.births(List.of(posted, sorted, announced), Map.of())).containsExactly(announced);
	}

	@Test
	void aKnownNumberIsNotBornAgain() {
		assertThat(ScanIngestion.births(List.of(scan(A, POSTED, T, T)), Map.of(A.code(), item(T)))).isEmpty();
	}

	@Test
	void aNumberIsBornAgainOnceItsItemHasLivedOut() {
		Scan posted = scan(A, POSTED, T, T);
		ItemRef old = item(T.minus(ScanIngestion.MAX_ITEM_LIFE));

		assertThat(ScanIngestion.births(List.of(posted), Map.of(A.code(), old))).containsExactly(posted);
	}

	@Test
	void anItemClaimsItsNumberForItsLifeOnly() {
		Scan scan = scan(A, ARRIVED_AT_SORTING_CENTRE, T, T);
		Instant born = T.minus(ScanIngestion.MAX_ITEM_LIFE);

		assertThat(ScanIngestion.claims(item(born.plusMillis(1)), scan)).isTrue();
		assertThat(ScanIngestion.claims(item(born), scan)).isFalse();
		assertThat(ScanIngestion.claims(null, scan)).isFalse();
	}

	@Test
	void theLatestEventPerItemWinsByTimeThenPrecedence() {
		UUID item = UuidV7.at(T);
		LocalDate month = UuidV7.monthOf(item);
		Written early = new Written(item, month, T, DEPARTED_SORTING_CENTRE);
		Written tieLow = new Written(item, month, T.plusSeconds(60), ARRIVED_AT_SORTING_CENTRE);
		Written tieHigh = new Written(item, month, T.plusSeconds(60), DEPARTED_SORTING_CENTRE);

		assertThat(ScanIngestion.latestPerItem(List.of(tieHigh, early, tieLow))).containsExactly(tieHigh);
	}

	@Test
	void uuidV7CarriesItsTimeAndMonth() {
		Instant time = Instant.parse("2026-01-31T23:59:59.999Z");
		UUID id = UuidV7.at(time);

		assertThat(id.version()).isEqualTo(7);
		assertThat(id.variant()).isEqualTo(2);
		assertThat(UuidV7.timeOf(id)).isEqualTo(time);
		assertThat(UuidV7.monthOf(id)).isEqualTo(LocalDate.of(2026, 1, 1));
		assertThat(UuidV7.at(time.plus(Duration.ofMillis(1))).compareTo(id)).isPositive();
	}

	private static Scan scan(AwbNumber number, EventType type, Instant occurredAt, Instant receivedAt) {
		return new Scan(EventSource.HANDHELD, UuidV7.now(), number, type, occurredAt, 120, null, receivedAt);
	}

	private static ItemRef item(Instant createdAt) {
		UUID id = UuidV7.at(createdAt);
		return new ItemRef(id, UuidV7.monthOf(id));
	}

}
