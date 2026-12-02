package dev.simi.waybill.tracking;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A scan of a sealed bag, standing for a scan of each item in it. Every item's share
 * carries this scan's source id, which the dedup key allows since it includes the item.
 */
record BagScan(EventSource source, UUID sourceEventId, String bagCode, EventType type, Instant occurredAt,
		int utcOffsetMinutes, String facilityCode, Instant receivedAt) {

	BagScan {
		Objects.requireNonNull(source, "source");
		Objects.requireNonNull(sourceEventId, "sourceEventId");
		Objects.requireNonNull(bagCode, "bagCode");
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(occurredAt, "occurredAt");
		Objects.requireNonNull(receivedAt, "receivedAt");
		// An item is announced or posted on its own, never by the bag it travels in.
		if (type.createsItem()) {
			throw new IllegalArgumentException(type + " is not a bag scan");
		}
		Scan.checkOffset(utcOffsetMinutes);
	}

	/** This bag scan as one item's scan. */
	Scan forItem(AwbNumber number, UUID bagId) {
		return new Scan(source, sourceEventId, number, type, occurredAt, utcOffsetMinutes, facilityCode, receivedAt,
				bagId);
	}

}
