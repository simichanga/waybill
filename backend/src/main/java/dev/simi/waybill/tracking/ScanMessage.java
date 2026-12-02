package dev.simi.waybill.tracking;

import java.time.Instant;
import java.util.UUID;

/**
 * A scan on the queue, one per message, as JSON. The AMQP {@code type} property names the
 * version ({@link #TYPE}); a change that old consumers can't read is a new type, consumed
 * next to the old one until no producer sends it.
 * <p>
 * Enums travel by name, not by code: the codes are a storage detail. {@code facility} is
 * the facility's code, or null where the place isn't ours.
 */
record ScanMessage(String source, UUID sourceEventId, String number, String type, Instant occurredAt,
		Integer utcOffsetMinutes, String facility, Instant receivedAt) {

	static final String TYPE = "tracking.scan.v1";

	static ScanMessage of(Scan scan) {
		return new ScanMessage(scan.source().name(), scan.sourceEventId(), scan.number().code(), scan.type().name(),
				scan.occurredAt(), scan.utcOffsetMinutes(), scan.facilityCode(), scan.receivedAt());
	}

	/**
	 * @throws IllegalArgumentException for anything malformed: a missing field, an
	 * unknown name, a number that isn't one
	 */
	Scan toScan() {
		// A boxed offset, so a missing one is refused rather than read as UTC.
		if (source == null || sourceEventId == null || number == null || type == null || occurredAt == null
				|| utcOffsetMinutes == null || receivedAt == null) {
			throw new IllegalArgumentException(
					"source, sourceEventId, number, type, occurredAt, utcOffsetMinutes and receivedAt are required");
		}
		return new Scan(EventSource.valueOf(source), sourceEventId, AwbNumber.parse(number), EventType.valueOf(type),
				occurredAt, utcOffsetMinutes, facility, receivedAt);
	}

}
