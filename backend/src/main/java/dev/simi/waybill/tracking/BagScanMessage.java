package dev.simi.waybill.tracking;

import java.time.Instant;
import java.util.UUID;

/**
 * A bag scan on the bag queue: a {@link ScanMessage} with the bag's code for a number,
 * and the API client that sent it.
 */
record BagScanMessage(String source, UUID sourceEventId, String bag, String type, Instant occurredAt,
		Integer utcOffsetMinutes, String facility, Instant receivedAt, String client) {

	static final String TYPE = "tracking.bag.scan.v1";

	static BagScanMessage of(BagScan scan) {
		return new BagScanMessage(scan.source().name(), scan.sourceEventId(), scan.bagCode(), scan.type().name(),
				scan.occurredAt(), scan.utcOffsetMinutes(), scan.facilityCode(), scan.receivedAt(), scan.clientId());
	}

	/**
	 * @throws IllegalArgumentException for anything malformed, a birth type included
	 */
	BagScan toBagScan() {
		if (source == null || sourceEventId == null || bag == null || type == null || occurredAt == null
				|| utcOffsetMinutes == null || receivedAt == null) {
			throw new IllegalArgumentException(
					"source, sourceEventId, bag, type, occurredAt, utcOffsetMinutes and receivedAt are required");
		}
		return new BagScan(EventSource.valueOf(source), sourceEventId, bag, EventType.valueOf(type), occurredAt,
				utcOffsetMinutes, facility, receivedAt, client);
	}

}
