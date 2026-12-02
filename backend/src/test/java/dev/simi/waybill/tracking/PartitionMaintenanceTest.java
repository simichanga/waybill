package dev.simi.waybill.tracking;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// The failure branch, which a real database won't produce on demand. The success path
// runs for real in TrackingSchemaTests.
class PartitionMaintenanceTest {

	private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

	private final JdbcClient jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);

	private final PartitionMaintenance maintenance = new PartitionMaintenance(jdbc, new PartitionProperties(3), meters);

	@Test
	void aFailedCheckIsCountedAndDoesNotEscape() {
		when(jdbc.sql(anyString())).thenThrow(new CannotAcquireLockException("lock timeout"));

		maintenance.check();

		assertThat(meters.get("tracking.partitions.check.failures").counter().count()).isEqualTo(1);
	}

	@Test
	void theGaugeIsEmptyUntilACheckSucceeds() {
		when(jdbc.sql(anyString())).thenThrow(new CannotAcquireLockException("lock timeout"));

		maintenance.check();

		assertThat(meters.get("tracking.partitions.months.ready").gauge().value()).isNaN();
	}

}
