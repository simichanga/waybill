package dev.simi.waybill.tracking;

import java.time.Instant;
import java.util.List;

/**
 * An item as the lookup reads it: its stored status and its timeline, oldest first.
 * Nothing personal is read, so nothing personal can leak into a response.
 */
record TrackedItem(String number, TrackingStatus status, Instant statusOccurredAt, short statusPrecedence,
		List<TimelineEvent> events) {

	record TimelineEvent(EventType type, Instant occurredAt, int utcOffsetMinutes, Facility facility) {
	}

	/** Null fields where unknown: a facility abroad has no county. */
	record Facility(String name, String countyCode, String countryCode) {
	}

}
