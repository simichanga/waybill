package dev.simi.waybill.tracking;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

import dev.simi.waybill.tracking.TrackedItem.TimelineEvent;

/**
 * The public view of an item. Kept apart from {@link TrackedItem} so the API only changes
 * on purpose. Codes, not text: clients translate them.
 */
@Schema(name = "Tracking")
record TrackingResponse(@Schema(description = "The number, normalized", example = "PA100000017RO") String number,
		@Schema(description = "Current status, derived from the events. New codes can appear within v1; "
				+ "treat an unknown one as in progress.") TrackingStatus status,
		@Schema(description = "When the event that set the status happened, in its local time") OffsetDateTime statusAt,
		@Schema(description = "Oldest first") List<Event> events) {

	@Schema(name = "TrackingEvent")
	record Event(
			@Schema(description = "What happened. New codes can appear within v1; show an unknown one "
					+ "generically rather than failing.") EventType type,
			@Schema(description = "Local time at the facility, with its UTC offset",
					example = "2026-11-24T04:17:06+02:00") OffsetDateTime occurredAt,
			@JsonInclude(JsonInclude.Include.NON_NULL) @Schema(
					description = "Absent when the place isn't known, e.g. a delivery abroad") Place facility) {
	}

	@Schema(name = "TrackingFacility")
	record Place(String name,
			@JsonInclude(JsonInclude.Include.NON_NULL) @Schema(description = "ISO 3166-2, for facilities in Romania",
					example = "RO-CJ") String county,
			@Schema(description = "ISO 3166-1 alpha-2", example = "RO") String country) {
	}

	static TrackingResponse of(TrackedItem item) {
		List<Event> events = item.events().stream().map(TrackingResponse::event).toList();
		return new TrackingResponse(item.number(), item.status(), statusAt(item), events);
	}

	private static Event event(TimelineEvent event) {
		Place place = event.facility() == null ? null
				: new Place(event.facility().name(), event.facility().countyCode(), event.facility().countryCode());
		return new Event(event.type(), local(event.occurredAt(), event.utcOffsetMinutes()), place);
	}

	// In the local time of the event that set the status, like the events. The item
	// stores that event's time and precedence, which pick it out of the timeline.
	private static OffsetDateTime statusAt(TrackedItem item) {
		return item.events()
			.stream()
			.filter(event -> event.occurredAt().equals(item.statusOccurredAt())
					&& event.type().precedence() == item.statusPrecedence())
			.findFirst()
			.map(event -> local(event.occurredAt(), event.utcOffsetMinutes()))
			.orElseGet(() -> item.statusOccurredAt().atOffset(ZoneOffset.UTC));
	}

	private static OffsetDateTime local(Instant instant, int utcOffsetMinutes) {
		return instant.atOffset(ZoneOffset.ofTotalSeconds(utcOffsetMinutes * 60));
	}

}
