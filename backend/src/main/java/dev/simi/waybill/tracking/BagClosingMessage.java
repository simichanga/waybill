package dev.simi.waybill.tracking;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A bag closing on the bag queue, as JSON, versioned like {@link ScanMessage}. One
 * message carries the whole manifest: it is stored in one transaction, so splitting it
 * would only add a way to lose part of it.
 */
record BagClosingMessage(String source, UUID sourceEventId, String code, Instant closedAt, Integer utcOffsetMinutes,
		String facility, Instant receivedAt, List<String> items, String client) {

	static final String TYPE = "tracking.bag.closing.v1";

	static BagClosingMessage of(BagClosing closing) {
		return new BagClosingMessage(closing.source().name(), closing.sourceEventId(), closing.code(),
				closing.closedAt(), closing.utcOffsetMinutes(), closing.facilityCode(), closing.receivedAt(),
				closing.items().stream().map(AwbNumber::code).toList(), closing.clientId());
	}

	/**
	 * @throws IllegalArgumentException for anything malformed
	 */
	BagClosing toClosing() {
		if (source == null || sourceEventId == null || code == null || closedAt == null || utcOffsetMinutes == null
				|| receivedAt == null || items == null) {
			throw new IllegalArgumentException(
					"source, sourceEventId, code, closedAt, utcOffsetMinutes, receivedAt and items are required");
		}
		return new BagClosing(EventSource.valueOf(source), sourceEventId, code, closedAt, utcOffsetMinutes, facility,
				receivedAt, items.stream().map(AwbNumber::parse).toList(), client);
	}

}
