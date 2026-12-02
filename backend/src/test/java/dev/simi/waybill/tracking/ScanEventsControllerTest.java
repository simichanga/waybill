package dev.simi.waybill.tracking;

import org.junit.jupiter.api.Test;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import dev.simi.waybill.tracking.ScanPublisher.ScanPublishException;

import static org.assertj.core.api.Assertions.assertThat;

class ScanEventsControllerTest {

	// What the broker said stays in the log; the caller is told to retry.
	@Test
	void unconfirmedScansAreA503WithRetryAfter() {
		ScanEventsController controller = new ScanEventsController(null, null, null);

		ResponseEntity<ProblemDetail> response = controller.notQueued(
				new ScanPublishException("broker refused a message: queue full"),
				new MockHttpServletRequest("POST", "/api/v1/tracking/events"));

		assertThat(response.getStatusCode().value()).isEqualTo(503);
		assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("5");
		assertThat(response.getBody().getDetail()).isEqualTo("The scans could not be queued. Retry the same request.")
			.doesNotContain("queue full");
		assertThat(response.getBody().getInstance()).hasToString("/api/v1/tracking/events");
	}

}
