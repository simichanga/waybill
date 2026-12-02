package dev.simi.waybill.tracking;

import java.time.OffsetDateTime;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonFormat;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * The body of {@code POST /api/v1/tracking/bags}. Shape only, like
 * {@link ScanEventsRequest}: the controller checks the numbers and the facility.
 */
record BagClosingRequest(
		@Schema(description = "The client's own id for this closing, unique per client. Sending it again with "
				+ "the same time is a no-op.",
				example = "close-000045") @NotNull @Pattern(regexp = ScanEventsRequest.PRINTABLE_ID,
						message = ScanEventsRequest.PRINTABLE_ID_MESSAGE) String eventId,
		@Schema(description = "The bag's code. Used once: a bag is closed one time, with what is in it.",
				example = "SACK-0042") @NotNull @Pattern(regexp = ScanEventsRequest.PRINTABLE_ID,
						message = ScanEventsRequest.PRINTABLE_ID_MESSAGE) String code,
		@Schema(description = "When it was closed, with the local offset",
				example = "2026-11-26T09:10:00+02:00") @NotNull @JsonFormat(
						without = JsonFormat.Feature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE) OffsetDateTime closedAt,
		@Schema(description = "Facility code where it was closed, absent where the place isn't ours",
				example = "RO-B-SC") @Size(max = 64) String facility,
		@Schema(description = "The items in it, UPU S10, 1 to " + BagClosing.MAX_ITEMS
				+ ". One listed twice is held once.", example = "[\"PA100000017RO\"]") @NotEmpty @Size(
						max = BagClosing.MAX_ITEMS) List<@NotNull String> items) {
}
