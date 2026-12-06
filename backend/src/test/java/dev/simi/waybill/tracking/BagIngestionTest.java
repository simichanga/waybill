package dev.simi.waybill.tracking;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import dev.simi.waybill.tracking.BagIngestion.ClosingOutcome;
import dev.simi.waybill.tracking.BagIngestion.ClosingResult;
import dev.simi.waybill.tracking.BagRepository.BagRef;
import dev.simi.waybill.tracking.BagRepository.Held;
import dev.simi.waybill.tracking.ScanIngestion.IngestionResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// A held scan the database refuses, which a real database can't easily be made to do:
// events go in their item's month, which always has a partition.
class BagIngestionTest {

	private static final Instant NOW = Instant.now();

	private final BagRepository bags = mock(BagRepository.class);

	private final ScanIngestion ingestion = mock(ScanIngestion.class);

	private final TransactionTemplate tx = mock(TransactionTemplate.class);

	private final BagIngestion bagIngestion = new BagIngestion(bags, mock(ScanRepository.class), ingestion, tx,
			new SimpleMeterRegistry());

	@Test
	void aHeldScanTheDatabaseRefusesStaysHeldAndTheClosingStands() {
		when(tx.execute(any())).thenAnswer(call -> call.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
		AwbNumber item = S10Number.of("ZZ", "10000001", "RO");
		BagClosing closing = new BagClosing(EventSource.HANDHELD, UuidV7.now(), "TESTBAG1", NOW, 120, null, NOW,
				List.of(item));
		BagRef bag = new BagRef(UuidV7.now(), closing.source(), closing.sourceEventId(), null);
		when(bags.find("TESTBAG1")).thenReturn(Optional.empty(), Optional.of(bag));
		UUID refused = UuidV7.now();
		UUID fine = UuidV7.now();
		when(bags.held("TESTBAG1")).thenReturn(List.of(new Held(refused, bagScan()), new Held(fine, bagScan())));
		when(bags.itemCodes(bag)).thenReturn(List.of(item.code()));
		when(ingestion.ingest(anyList())).thenThrow(new DataIntegrityViolationException("refused"))
			.thenReturn(new IngestionResult(1, 0, 0, List.of(), Set.of(item.code())));

		ClosingResult result = bagIngestion.close(closing);

		assertThat(result.outcome()).isEqualTo(ClosingOutcome.CLOSED);
		assertThat(result.expanded().rejected()).isTrue();
		assertThat(result.expanded().written()).isEqualTo(1);
		verify(bags, never()).deleteHeld(List.of(refused));
		verify(bags).deleteHeld(List.of(fine));
	}

	@Test
	void aClientScansOnlyItsOwnBagsAndOurSourcesScanAny() {
		BagRef acmes = new BagRef(UuidV7.now(), EventSource.INTEGRATOR, UuidV7.now(), "acme");
		BagRef ours = new BagRef(UuidV7.now(), EventSource.HANDHELD, UuidV7.now(), null);

		assertThat(BagIngestion.mayScan(acmes, integratorScan("acme"))).isTrue();
		assertThat(BagIngestion.mayScan(acmes, integratorScan("other"))).isFalse();
		assertThat(BagIngestion.mayScan(ours, integratorScan("acme"))).isFalse();
		assertThat(BagIngestion.mayScan(acmes, bagScan())).isTrue();
		assertThat(BagIngestion.mayScan(ours, bagScan())).isTrue();
	}

	@Test
	void onlyIntegratorEventsCarryAClient() {
		assertThatThrownBy(() -> new BagScan(EventSource.INTEGRATOR, UuidV7.now(), "TESTBAG1",
				EventType.ARRIVED_AT_SORTING_CENTRE, NOW, 120, null, NOW))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new BagScan(EventSource.HANDHELD, UuidV7.now(), "TESTBAG1",
				EventType.ARRIVED_AT_SORTING_CENTRE, NOW, 120, null, NOW, "acme"))
			.isInstanceOf(IllegalArgumentException.class);
	}

	private static BagScan integratorScan(String clientId) {
		return new BagScan(EventSource.INTEGRATOR, UuidV7.now(), "TESTBAG1", EventType.ARRIVED_AT_SORTING_CENTRE, NOW,
				120, null, NOW, clientId);
	}

	private static BagScan bagScan() {
		return new BagScan(EventSource.HANDHELD, UuidV7.now(), "TESTBAG1", EventType.ARRIVED_AT_SORTING_CENTRE, NOW,
				120, null, NOW);
	}

}
