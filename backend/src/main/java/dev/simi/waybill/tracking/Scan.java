package dev.simi.waybill.tracking;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * One scan of one item as ingestion takes it, already validated for shape.
 * <p>
 * {@code receivedAt} is when we first got it, not when ingestion runs, so time spent in
 * the queue doesn't count as device clock skew. {@code facilityCode} is null where the
 * place isn't one of ours, such as a delivery office abroad. {@code bagId} is set when
 * the scan is one item's share of a bag scan, which all carry the bag scan's source id.
 */
record Scan(EventSource source, UUID sourceEventId, AwbNumber number, EventType type, Instant occurredAt,
		int utcOffsetMinutes, String facilityCode, Instant receivedAt, UUID bagId) {

	/** How far ahead of us a device clock may run before its time is not believed. */
	static final Duration MAX_CLOCK_LEAD = Duration.ofMinutes(10);

	Scan {
		Objects.requireNonNull(source, "source");
		Objects.requireNonNull(sourceEventId, "sourceEventId");
		Objects.requireNonNull(number, "number");
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(occurredAt, "occurredAt");
		Objects.requireNonNull(receivedAt, "receivedAt");
		checkOffset(utcOffsetMinutes);
	}

	// The range real zones use, UTC-12 to UTC+14.
	static void checkOffset(int utcOffsetMinutes) {
		if (utcOffsetMinutes < -720 || utcOffsetMinutes > 840) {
			throw new IllegalArgumentException("utcOffsetMinutes out of range: " + utcOffsetMinutes);
		}
	}

	Scan(EventSource source, UUID sourceEventId, AwbNumber number, EventType type, Instant occurredAt,
			int utcOffsetMinutes, String facilityCode, Instant receivedAt) {
		this(source, sourceEventId, number, type, occurredAt, utcOffsetMinutes, facilityCode, receivedAt, null);
	}

	/**
	 * When the event is recorded as having happened. A device clock running ahead could
	 * otherwise pin a status, since status follows the latest event by time.
	 */
	Instant effectiveOccurredAt() {
		return clockAhead() ? receivedAt : occurredAt;
	}

	/** What the device said, kept only when it wasn't believed. */
	Instant deviceOccurredAt() {
		return clockAhead() ? occurredAt : null;
	}

	private boolean clockAhead() {
		return occurredAt.isAfter(receivedAt.plus(MAX_CLOCK_LEAD));
	}

}
