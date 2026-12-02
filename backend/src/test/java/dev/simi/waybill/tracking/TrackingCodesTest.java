package dev.simi.waybill.tracking;

import java.util.Arrays;
import java.util.function.Function;
import java.util.function.ToIntFunction;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The smallint codes are what the database stores, so they have to be unique and
// round-trip; precedence has to be unique too, or a tie on time stays a tie.
class TrackingCodesTest {

	@Test
	void eventTypeCodesAreUniqueAndRoundTrip() {
		assertUniqueAndRoundTrips(EventType.values(), EventType::code, EventType::fromCode);
	}

	@Test
	void eventTypePrecedenceIsUnique() {
		assertThat(Arrays.stream(EventType.values()).map(EventType::precedence)).doesNotHaveDuplicates();
	}

	@Test
	void upuCodesAreUniqueWhereSet() {
		assertThat(Arrays.stream(EventType.values()).map(EventType::upuCode).filter(code -> code != null))
			.doesNotHaveDuplicates()
			.allMatch(code -> code.matches("[A-Z]{3}"));
	}

	@Test
	void everyTerminalStatusIsReachable() {
		assertThat(Arrays.stream(EventType.values()).map(EventType::status)).contains(TrackingStatus.DELIVERED,
				TrackingStatus.RETURNED);
	}

	@Test
	void statusCodesAreUniqueAndRoundTrip() {
		assertUniqueAndRoundTrips(TrackingStatus.values(), TrackingStatus::code, TrackingStatus::fromCode);
	}

	@Test
	void sourceCodesAreUniqueAndRoundTrip() {
		assertUniqueAndRoundTrips(EventSource.values(), EventSource::code, EventSource::fromCode);
	}

	@Test
	void facilityKindCodesAreUniqueAndRoundTrip() {
		assertUniqueAndRoundTrips(FacilityKind.values(), FacilityKind::code, FacilityKind::fromCode);
	}

	@Test
	void numberKindCodesAreUniqueAndRoundTrip() {
		assertUniqueAndRoundTrips(NumberKind.values(), NumberKind::code, NumberKind::fromCode);
	}

	@Test
	void anUnknownCodeIsAnError() {
		assertThatThrownBy(() -> EventType.fromCode((short) 0)).isInstanceOf(IllegalArgumentException.class);
	}

	private static <E extends Enum<E>> void assertUniqueAndRoundTrips(E[] values, ToIntFunction<E> code,
			Function<Short, E> fromCode) {
		assertThat(Arrays.stream(values).mapToInt(code).boxed()).doesNotHaveDuplicates().allMatch(c -> c > 0);
		for (E value : values) {
			assertThat(fromCode.apply((short) code.applyAsInt(value))).isSameAs(value);
		}
	}

}
