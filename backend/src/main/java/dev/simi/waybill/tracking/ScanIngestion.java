package dev.simi.waybill.tracking;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BinaryOperator;
import java.util.stream.Collectors;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.simi.waybill.tracking.ScanRepository.Adopted;
import dev.simi.waybill.tracking.ScanRepository.EventRow;
import dev.simi.waybill.tracking.ScanRepository.ItemRef;
import dev.simi.waybill.tracking.ScanRepository.LateRow;
import dev.simi.waybill.tracking.ScanRepository.Written;

/**
 * Writes a batch of scans: their events, the items they create and the status they move,
 * in one transaction (architecture.md, "Ingestion"). A batch fails or commits as a whole,
 * so a retry of the same batch is always safe: events are deduplicated by their source's
 * id, and only events that went in can move a status.
 */
@Service
class ScanIngestion {

	/** Bounds a transaction's row locks and its time holding them. */
	static final int MAX_BATCH = 1000;

	/**
	 * Longer than any offline device holds a scan, far shorter than the 12 months before
	 * a number may be reused. A scan older than this relative to its item belongs to the
	 * number's previous item.
	 */
	static final Duration MAX_BEFORE_ITEM = Duration.ofDays(30);

	/**
	 * How long an item claims its number after its birth. A scan from later than that
	 * belongs to the number's next use: a birth event starts a new item, anything else
	 * waits in late_event for one. Longer than a return or a customs hold takes, and well
	 * inside the 12 months before a number may be reused.
	 */
	static final Duration MAX_ITEM_LIFE = Duration.ofDays(180);

	private static final Comparator<Scan> BY_EVENT_ORDER = Comparator.comparing(Scan::effectiveOccurredAt)
		.thenComparing(scan -> scan.type().precedence());

	private static final Comparator<Written> BY_STATUS_ORDER = Comparator.comparing(Written::occurredAt)
		.thenComparing(written -> written.type().precedence());

	private final ScanRepository repository;

	private final Counter written;

	private final Counter duplicates;

	private final Counter late;

	private final Counter rejected;

	private final LookupCache lookupCache;

	ScanIngestion(ScanRepository repository, LookupCache lookupCache, MeterRegistry meterRegistry) {
		this.repository = repository;
		this.lookupCache = lookupCache;
		this.written = outcome(meterRegistry, "written");
		this.duplicates = outcome(meterRegistry, "duplicate");
		this.late = outcome(meterRegistry, "late");
		this.rejected = outcome(meterRegistry, "rejected");
	}

	private static Counter outcome(MeterRegistry meterRegistry, String outcome) {
		return Counter.builder("tracking.ingest.scans")
			.description("Scans ingested, by what became of them")
			.tag("outcome", outcome)
			.register(meterRegistry);
	}

	@Transactional
	IngestionResult ingest(List<Scan> scans) {
		if (scans.size() > MAX_BATCH) {
			throw new IllegalArgumentException("batch of " + scans.size() + " is over " + MAX_BATCH);
		}
		if (scans.isEmpty()) {
			return IngestionResult.EMPTY;
		}

		Set<String> facilityCodes = scans.stream()
			.map(Scan::facilityCode)
			.filter(Objects::nonNull)
			.collect(Collectors.toSet());
		Map<String, Integer> facilities = facilityCodes.isEmpty() ? Map.of() : repository.facilityIds(facilityCodes);
		List<Scan> accepted = new ArrayList<>(scans.size());
		List<Scan> unknownFacility = new ArrayList<>();
		for (Scan scan : scans) {
			if (scan.facilityCode() == null || facilities.containsKey(scan.facilityCode())) {
				accepted.add(scan);
			}
			else {
				unknownFacility.add(scan);
			}
		}

		Set<String> codes = accepted.stream().map(scan -> scan.number().code()).collect(Collectors.toSet());
		Map<String, ItemRef> items = new HashMap<>(repository.resolve(codes));
		Set<String> unknown = accepted.stream()
			.filter(scan -> !claims(items.get(scan.number().code()), scan))
			.map(scan -> scan.number().code())
			.collect(Collectors.toSet());
		if (!unknown.isEmpty()) {
			// Held to commit, so a batch creating one of these numbers and a batch
			// parking a scan for it as late see each other's work: whichever comes
			// second either finds the item or adopts the late scan below.
			repository.lockNumbers(unknown);
			items.putAll(repository.resolve(unknown));
		}
		List<Scan> births = births(accepted, items);
		List<Adopted> adopted = List.of();
		if (!births.isEmpty()) {
			List<String> born = births.stream().map(scan -> scan.number().code()).toList();
			repository.createItems(births);
			items.putAll(repository.resolve(born));
			adopted = adoptable(repository.lateWithoutItem(born), items);
		}

		List<EventRow> events = new ArrayList<>(accepted.size());
		List<LateRow> lateEvents = new ArrayList<>();
		Map<UUID, String> codeByItem = new HashMap<>();
		for (Scan scan : accepted) {
			Integer facilityId = scan.facilityCode() == null ? null : facilities.get(scan.facilityCode());
			ItemRef item = items.get(scan.number().code());
			if (!claims(item, scan)) {
				lateEvents.add(new LateRow(scan, LateEventReason.NO_ITEM, facilityId));
			}
			else if (scan.effectiveOccurredAt().isBefore(item.createdAt().minus(MAX_BEFORE_ITEM))) {
				lateEvents.add(new LateRow(scan, LateEventReason.BEFORE_ITEM, facilityId));
			}
			else {
				events.add(new EventRow(scan, item, facilityId));
				codeByItem.put(item.id(), scan.number().code());
			}
		}

		for (Adopted late : adopted) {
			events.add(late.event());
			codeByItem.put(late.event().item().id(), late.event().scan().number().code());
		}

		List<Written> inserted = events.isEmpty() ? List.of() : repository.insertEvents(events);
		if (!adopted.isEmpty()) {
			repository.deleteLate(adopted.stream().map(Adopted::lateId).toList());
		}
		List<Written> latest = latestPerItem(inserted);
		if (!latest.isEmpty()) {
			repository.updateStatus(latest);
		}
		int lateInserted = lateEvents.isEmpty() ? 0 : repository.insertLate(lateEvents);

		Set<String> changed = new HashSet<>();
		inserted.forEach(row -> changed.add(codeByItem.get(row.itemId())));
		lookupCache.invalidateAfterCommit(changed);
		int duplicateCount = events.size() - inserted.size() + lateEvents.size() - lateInserted;

		written.increment(inserted.size());
		duplicates.increment(duplicateCount);
		late.increment(lateInserted);
		rejected.increment(unknownFacility.size());
		return new IngestionResult(inserted.size(), duplicateCount, lateInserted, List.copyOf(unknownFacility),
				Set.copyOf(changed));
	}

	/** Whether the item still claims its number at the time of the scan. */
	static boolean claims(ItemRef item, Scan scan) {
		return item != null && scan.effectiveOccurredAt().isBefore(item.createdAt().plus(MAX_ITEM_LIFE));
	}

	/**
	 * The late scans a newly created item takes over: those that arrived before its birth
	 * scan and fall inside its window, the same as for any scan.
	 */
	static List<Adopted> adoptable(List<Adopted> late, Map<String, ItemRef> items) {
		List<Adopted> adoptable = new ArrayList<>(late.size());
		for (Adopted candidate : late) {
			ItemRef item = items.get(candidate.event().scan().number().code());
			Scan scan = candidate.event().scan();
			if (claims(item, scan) && !scan.effectiveOccurredAt().isBefore(item.createdAt().minus(MAX_BEFORE_ITEM))) {
				adoptable
					.add(new Adopted(candidate.lateId(), new EventRow(scan, item, candidate.event().facilityId())));
			}
		}
		return adoptable;
	}

	/**
	 * For each number with no item claiming it at the time, the scan to create one from:
	 * its earliest birth event. Scans of other types for that number go to late_event
	 * until one arrives.
	 */
	static List<Scan> births(List<Scan> scans, Map<String, ItemRef> items) {
		return scans.stream()
			.filter(scan -> scan.type().createsItem() && !claims(items.get(scan.number().code()), scan))
			.collect(Collectors.toMap(scan -> scan.number().code(), scan -> scan, BinaryOperator.minBy(BY_EVENT_ORDER)))
			.values()
			.stream()
			.sorted(Comparator.comparing(scan -> scan.number().code()))
			.toList();
	}

	/** The latest of the new events per item, by time and then precedence. */
	static List<Written> latestPerItem(List<Written> inserted) {
		return List.copyOf(inserted.stream()
			.collect(Collectors.toMap(Written::itemId, row -> row, BinaryOperator.maxBy(BY_STATUS_ORDER)))
			.values());
	}

	/**
	 * What became of a batch. {@code rejected} are scans that can never be written as
	 * sent (an unknown facility), for the caller to dead-letter. {@code changed} are the
	 * numbers whose timeline changed, already queued for the lookup cache to drop.
	 */
	record IngestionResult(int written, int duplicates, int late, List<Scan> rejected, Set<String> changed) {

		static final IngestionResult EMPTY = new IngestionResult(0, 0, 0, List.of(), Set.of());

	}

}
