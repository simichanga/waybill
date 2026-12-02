package dev.simi.waybill.tracking;

import java.time.OffsetDateTime;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonFormat;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * The body of {@code POST /api/v1/tracking/events}. Shape only; the number's check digit
 * and the facility are checked by the controller, which can say which event is wrong.
 */
record ScanEventsRequest(@Schema(
		description = "Up to " + ScanIngestion.MAX_BATCH + " scans, of items or bags, in any order") @NotEmpty @Size(
				max = ScanIngestion.MAX_BATCH) List<@NotNull @Valid Event> events) {

	/** Client event ids and bag codes alike. */
	static final String PRINTABLE_ID = "[\\x21-\\x7E]{1,64}";

	static final String PRINTABLE_ID_MESSAGE = "must be 1 to 64 printable ASCII characters, no spaces";

	record Event(
			@Schema(description = "The client's own id for this scan, unique per client. Sending it again "
					+ "with the same time is a no-op, so a failed request can be retried as is.",
					example = "scan-000123") @NotNull @Pattern(regexp = PRINTABLE_ID,
							message = PRINTABLE_ID_MESSAGE) String eventId,
			@Schema(description = "UPU S10, case and spaces ignored. Give this or bag, not both.",
					example = "PA100000017RO") String number,
			@Schema(description = "A closed bag's code, for a scan of the whole bag: it lands on every item "
					+ "in it. Give this or number, not both. Can't announce or post items.",
					example = "SACK-0042") @Pattern(regexp = PRINTABLE_ID, message = PRINTABLE_ID_MESSAGE) String bag,
			@NotNull EventType type,
			// Kept as sent: the offset is the local time at the facility, which the
			// lookup shows.
			@Schema(description = "When it happened, with the local offset",
					example = "2026-11-26T09:30:00+02:00") @NotNull @JsonFormat(
							without = JsonFormat.Feature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE) OffsetDateTime occurredAt,
			@Schema(description = "Facility code, absent where the place isn't ours",
					example = "RO-B-SC") @Size(max = 64) String facility) {
	}

}
