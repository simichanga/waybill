package dev.simi.waybill.tracking;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * A bag sealed with the items in it, already validated for shape. The code is used once;
 * the manifest never changes after this. {@code facilityCode} is where it was closed,
 * null where the place isn't ours. {@code clientId} is the API client that closed it,
 * which then owns the bag, null from our own sources.
 */
record BagClosing(EventSource source, UUID sourceEventId, String code, Instant closedAt, int utcOffsetMinutes,
		String facilityCode, Instant receivedAt, List<AwbNumber> items, String clientId) {

	/** Several times the largest platform bag, small enough to write in one statement. */
	static final int MAX_ITEMS = 10_000;

	BagClosing {
		Objects.requireNonNull(source, "source");
		Objects.requireNonNull(sourceEventId, "sourceEventId");
		Objects.requireNonNull(code, "code");
		Objects.requireNonNull(closedAt, "closedAt");
		Objects.requireNonNull(receivedAt, "receivedAt");
		// A manifest listing an item twice holds it once.
		items = List.copyOf(new LinkedHashSet<>(items));
		if (code.isBlank()) {
			throw new IllegalArgumentException("bag code is blank");
		}
		if (items.isEmpty() || items.size() > MAX_ITEMS) {
			throw new IllegalArgumentException("a bag holds 1 to " + MAX_ITEMS + " items, got " + items.size());
		}
		Scan.checkOffset(utcOffsetMinutes);
		checkClient(source, clientId);
	}

	/** A closing from one of our own sources. */
	BagClosing(EventSource source, UUID sourceEventId, String code, Instant closedAt, int utcOffsetMinutes,
			String facilityCode, Instant receivedAt, List<AwbNumber> items) {
		this(source, sourceEventId, code, closedAt, utcOffsetMinutes, facilityCode, receivedAt, items, null);
	}

	// Bag ownership rests on this: integrator writes name their client, nothing else does.
	static void checkClient(EventSource source, String clientId) {
		if ((source == EventSource.INTEGRATOR) != (clientId != null)) {
			throw new IllegalArgumentException("client id " + clientId + " doesn't go with source " + source);
		}
	}

	/**
	 * When the bag counts as closed, clamped like a scan's time: the bag's id, and so the
	 * month its manifest is stored in, carries it.
	 */
	Instant effectiveClosedAt() {
		return closedAt.isAfter(receivedAt.plus(Scan.MAX_CLOCK_LEAD)) ? receivedAt : closedAt;
	}

}
