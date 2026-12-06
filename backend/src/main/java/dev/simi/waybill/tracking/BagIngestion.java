package dev.simi.waybill.tracking;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import dev.simi.waybill.tracking.BagRepository.BagRef;
import dev.simi.waybill.tracking.BagRepository.Held;
import dev.simi.waybill.tracking.ScanIngestion.IngestionResult;

/**
 * Bags (architecture.md, "Ingestion"): a closing stores the manifest, and a scan of the
 * bag becomes a scan of each item in it, written through {@link ScanIngestion} so births,
 * late events, adoption, dedup and status work as for any scan.
 * <p>
 * A bag of thousands of items is expanded in chunks of {@link ScanIngestion#MAX_BATCH},
 * each its own transaction. A failure part way leaves the earlier chunks written, and the
 * retry writes only the rest: every chunk dedups on the bag scan's id per item.
 * <p>
 * A bag belongs to the API client that closed it, and only that client's scans of it are
 * expanded; scans from our own sources carry no client and expand on any bag.
 * <p>
 * Call it outside any transaction. Each step commits on its own, which is what bounds a
 * transaction's locks; inside a caller's transaction they would all join it.
 */
@Service
class BagIngestion {

	private static final Logger log = LoggerFactory.getLogger(BagIngestion.class);

	private final BagRepository bags;

	private final ScanRepository scans;

	private final ScanIngestion ingestion;

	private final TransactionTemplate tx;

	private final Map<String, Counter> outcomes;

	BagIngestion(BagRepository bags, ScanRepository scans, ScanIngestion ingestion, TransactionTemplate tx,
			MeterRegistry meterRegistry) {
		this.bags = bags;
		this.scans = scans;
		this.ingestion = ingestion;
		this.tx = tx;
		this.outcomes = Map.of("closed", outcome(meterRegistry, "closed"), "duplicate",
				outcome(meterRegistry, "duplicate"), "conflict", outcome(meterRegistry, "conflict"), "rejected",
				outcome(meterRegistry, "rejected"), "held", outcome(meterRegistry, "held"), "expanded",
				outcome(meterRegistry, "expanded"), "not_owner", outcome(meterRegistry, "not_owner"));
	}

	private static Counter outcome(MeterRegistry meterRegistry, String outcome) {
		return Counter.builder("tracking.ingest.bags")
			.description("Bag closings and bag scans, by what became of them")
			.tag("outcome", outcome)
			.register(meterRegistry);
	}

	/**
	 * Stores the bag and expands the scans held for it. A closing sent again is a
	 * duplicate and expands whatever is still held, which finishes the work of one that
	 * failed after committing.
	 */
	ClosingResult close(BagClosing closing) {
		Integer facilityId = facilityId(closing.facilityCode());
		if (closing.facilityCode() != null && facilityId == null) {
			count("rejected");
			return new ClosingResult(ClosingOutcome.UNKNOWN_FACILITY, Expansion.NONE);
		}
		ClosingOutcome outcome = tx.execute(status -> {
			bags.lock(closing.code());
			Optional<BagRef> existing = bags.find(closing.code());
			if (existing.isEmpty()) {
				bags.insert(closing, facilityId);
				return ClosingOutcome.CLOSED;
			}
			BagRef bag = existing.get();
			return bag.source() == closing.source() && bag.sourceEventId().equals(closing.sourceEventId())
					? ClosingOutcome.DUPLICATE : ClosingOutcome.CONFLICT;
		});
		count(outcome.name().toLowerCase());
		if (outcome == ClosingOutcome.CONFLICT) {
			return new ClosingResult(outcome, Expansion.NONE);
		}
		BagRef bag = bags.find(closing.code()).orElseThrow();
		Expansion expanded = Expansion.NONE;
		for (Held held : bags.held(closing.code())) {
			if (!mayScan(bag, held.scan())) {
				// Nothing to keep it for: the bag will never be this client's.
				log.warn("held scan {} of bag {} came from client {}, not the bag's owner; dropped", held.id(),
						closing.code(), held.scan().clientId());
				count("not_owner");
				bags.deleteHeld(List.of(held.id()));
				continue;
			}
			Expansion one;
			try {
				one = expand(bag, held.scan());
			}
			catch (DataIntegrityViolationException ex) {
				// The closing still stands: parking it would fail the same way on every
				// replay. The held scan stays for staff, like one with a lost facility.
				log.warn("held scan {} of bag {} refused by the database, kept", held.id(), closing.code(), ex);
				count("rejected");
				expanded = expanded.plus(Expansion.REJECTED);
				continue;
			}
			expanded = expanded.plus(one);
			// Kept where it can be seen until someone deals with the facility.
			if (!one.rejected()) {
				bags.deleteHeld(List.of(held.id()));
			}
		}
		return new ClosingResult(outcome, expanded);
	}

	/** Expands the scan onto the bag's items, or holds it until the bag is closed. */
	ScanResult scan(BagScan scan) {
		Integer facilityId = facilityId(scan.facilityCode());
		if (scan.facilityCode() != null && facilityId == null) {
			count("rejected");
			return new ScanResult(ScanOutcome.UNKNOWN_FACILITY, Expansion.NONE);
		}
		Optional<BagRef> bag = tx.execute(status -> {
			bags.lock(scan.bagCode());
			Optional<BagRef> found = bags.find(scan.bagCode());
			if (found.isEmpty()) {
				bags.hold(scan, facilityId);
			}
			return found;
		});
		if (bag.isEmpty()) {
			count("held");
			return new ScanResult(ScanOutcome.HELD, Expansion.NONE);
		}
		if (!mayScan(bag.get(), scan)) {
			count("not_owner");
			return new ScanResult(ScanOutcome.NOT_OWNER, Expansion.NONE);
		}
		Expansion expanded = expand(bag.get(), scan);
		return new ScanResult(expanded.rejected() ? ScanOutcome.UNKNOWN_FACILITY : ScanOutcome.EXPANDED, expanded);
	}

	/**
	 * Whether the scan may land on the bag's items: an API client's only on bags it
	 * closed, one of our own sources' on any bag.
	 */
	static boolean mayScan(BagRef bag, BagScan scan) {
		return scan.clientId() == null || scan.clientId().equals(bag.clientId());
	}

	private Expansion expand(BagRef bag, BagScan scan) {
		List<String> codes = bags.itemCodes(bag);
		Expansion expanded = Expansion.NONE;
		for (int from = 0; from < codes.size(); from += ScanIngestion.MAX_BATCH) {
			List<Scan> chunk = new ArrayList<>();
			for (String code : codes.subList(from, Math.min(from + ScanIngestion.MAX_BATCH, codes.size()))) {
				chunk.add(scan.forItem(AwbNumber.parse(code), bag.id()));
			}
			expanded = expanded.plus(ingestion.ingest(chunk));
		}
		count(expanded.rejected() ? "rejected" : "expanded");
		return expanded;
	}

	// Null for none given and for an unknown code alike; the callers tell them apart.
	private Integer facilityId(String code) {
		return code == null ? null : scans.facilityIds(List.of(code)).get(code);
	}

	private void count(String outcome) {
		outcomes.get(outcome).increment();
	}

	enum ClosingOutcome {

		CLOSED,

		/** The same closing again. */
		DUPLICATE,

		/** Another closing under a code already used, for staff to sort out. */
		CONFLICT,

		UNKNOWN_FACILITY

	}

	enum ScanOutcome {

		EXPANDED,

		/** No manifest yet; expanded when it arrives. */
		HELD,

		/** Another client closed the bag. */
		NOT_OWNER,

		UNKNOWN_FACILITY

	}

	record ClosingResult(ClosingOutcome outcome, Expansion expanded) {
	}

	record ScanResult(ScanOutcome outcome, Expansion expanded) {
	}

	/**
	 * What expanding bag scans wrote, over all their chunks. {@code rejected} is set when
	 * the facility disappeared between the check and the write, or the database refused a
	 * held scan.
	 */
	record Expansion(int written, int duplicates, int late, boolean rejected, Set<String> changed) {

		static final Expansion NONE = new Expansion(0, 0, 0, false, Set.of());

		static final Expansion REJECTED = new Expansion(0, 0, 0, true, Set.of());

		Expansion plus(IngestionResult result) {
			return plus(new Expansion(result.written(), result.duplicates(), result.late(),
					!result.rejected().isEmpty(), result.changed()));
		}

		Expansion plus(Expansion other) {
			Set<String> union = new HashSet<>(changed);
			union.addAll(other.changed);
			return new Expansion(written + other.written, duplicates + other.duplicates, late + other.late,
					rejected || other.rejected, Set.copyOf(union));
		}

	}

}
