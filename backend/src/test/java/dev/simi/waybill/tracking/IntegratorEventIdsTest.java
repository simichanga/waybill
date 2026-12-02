package dev.simi.waybill.tracking;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IntegratorEventIdsTest {

	private static final Instant AT = Instant.parse("2026-11-26T07:30:00.123Z");

	@Test
	void sameClientIdAndTimeIsTheSameId() {
		assertThat(IntegratorEventIds.of("acme", "scan-1", AT)).isEqualTo(IntegratorEventIds.of("acme", "scan-1", AT));
	}

	@Test
	void clientsDoNotShareIds() {
		assertThat(IntegratorEventIds.of("acme", "scan-1", AT))
			.isNotEqualTo(IntegratorEventIds.of("other", "scan-1", AT));
	}

	// Without the length prefix both would hash "ab" + "c".
	@Test
	void clientAndIdDoNotRunTogether() {
		assertThat(IntegratorEventIds.of("ab", "c", AT)).isNotEqualTo(IntegratorEventIds.of("a", "bc", AT));
	}

	@Test
	void isVersion8AndCarriesTheTime() {
		UUID id = IntegratorEventIds.of("acme", "scan-1", AT);

		assertThat(id.version()).isEqualTo(8);
		assertThat(id.variant()).isEqualTo(2);
		assertThat(UuidV7.timeOf(id)).isEqualTo(AT);
		assertThat(IntegratorEventIds.of("acme", "scan-1", AT.plusMillis(1))).isGreaterThan(id);
	}

}
