package dev.simi.waybill.tracking;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import dev.simi.waybill.error.InvalidRequestException;
import dev.simi.waybill.error.InvalidRequestException.FieldProblem;
import dev.simi.waybill.openapi.SecuritySchemes;
import dev.simi.waybill.tracking.ScanPublisher.ScanPublishException;

@RestController
@Tag(name = "Scans",
		description = "Sending scans. Machine clients only: client credentials with the " + "tracking:write scope.")
class ScanEventsController {

	private static final Logger log = LoggerFactory.getLogger(ScanEventsController.class);

	// The range real zones use, the same bound Scan checks.
	private static final int MIN_OFFSET_SECONDS = -12 * 3600;

	private static final int MAX_OFFSET_SECONDS = 14 * 3600;

	// Enough to fix a broken export by; a manifest of 10000 wrong numbers needn't come
	// back as 10000 errors.
	private static final int MAX_ITEM_PROBLEMS = 100;

	private final ScanPublisher publisher;

	private final ScanRepository repository;

	private final BagRepository bags;

	private final Clock clock = Clock.systemUTC();

	ScanEventsController(ScanPublisher publisher, ScanRepository repository, BagRepository bags) {
		this.publisher = publisher;
		this.repository = repository;
		this.bags = bags;
	}

	@PostMapping("/api/v1/tracking/events")
	@PreAuthorize("hasAuthority('SCOPE_tracking:write')")
	@SecurityRequirement(name = SecuritySchemes.CLIENT_CREDENTIALS, scopes = "tracking:write")
	@Operation(summary = "Send scans",
			description = "Queues scans for ingestion. 202 means every scan in the request is held durably; it "
					+ "shows in the lookup shortly after. All or nothing: one invalid scan rejects the request, "
					+ "and the errors list names it. Retrying a request is safe, scans already taken are "
					+ "dropped as duplicates. A scan of a bag lands on every item in it, once the bag's "
					+ "closing has arrived, and only from the client that closed it.")
	@ApiResponse(responseCode = "202", description = "Queued", content = @Content)
	@ApiResponse(responseCode = "400", description = "Invalid scans, see errors",
			content = @Content(mediaType = "application/problem+json",
					schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "403", description = "The token lacks the tracking:write scope",
			content = @Content(mediaType = "application/problem+json",
					schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "503", description = "Could not be queued, retry the same request",
			content = @Content(mediaType = "application/problem+json",
					schema = @Schema(implementation = ProblemDetail.class)))
	ResponseEntity<Void> send(@Valid @RequestBody ScanEventsRequest request, @AuthenticationPrincipal Jwt jwt) {
		String clientId = clientId(jwt);
		Instant receivedAt = clock.instant();
		List<ScanEventsRequest.Event> events = request.events();
		Map<String, Integer> known = knownFacilities(events.stream().map(ScanEventsRequest.Event::facility).toList());
		Set<String> othersBags = closedByOthers(events, clientId);

		List<FieldProblem> problems = new ArrayList<>();
		List<Scan> scans = new ArrayList<>();
		List<BagScan> bagScans = new ArrayList<>();
		for (int i = 0; i < events.size(); i++) {
			ScanEventsRequest.Event event = events.get(i);
			String at = "events[" + i + "].";
			int before = problems.size();
			AwbNumber number = null;
			if (event.number() != null && event.bag() != null) {
				problems.add(new FieldProblem(at + "bag", "give number or bag, not both"));
			}
			else if (event.bag() != null) {
				if (event.type().createsItem()) {
					problems.add(new FieldProblem(at + "type", "a bag scan can't announce or post items"));
				}
				if (othersBags.contains(event.bag())) {
					problems.add(new FieldProblem(at + "bag", "closed by another client"));
				}
			}
			else if (event.number() == null) {
				problems.add(new FieldProblem(at + "number", "required unless bag is given"));
			}
			else {
				try {
					number = AwbNumber.parse(event.number());
				}
				catch (InvalidAwbNumberException ex) {
					problems.add(new FieldProblem(at + "number", "not a valid tracking number: " + ex.getMessage()));
				}
			}
			Integer offset = offsetMinutes(event.occurredAt(), at + "occurredAt", problems);
			checkFacility(event.facility(), known, at + "facility", problems);
			if (problems.size() > before) {
				continue;
			}
			Instant occurredAt = event.occurredAt().toInstant();
			UUID id = IntegratorEventIds.of(clientId, event.eventId(), occurredAt);
			if (number != null) {
				scans.add(new Scan(EventSource.INTEGRATOR, id, number, event.type(), occurredAt, offset,
						event.facility(), receivedAt));
			}
			else {
				bagScans.add(new BagScan(EventSource.INTEGRATOR, id, event.bag(), event.type(), occurredAt, offset,
						event.facility(), receivedAt, clientId));
			}
		}
		if (!problems.isEmpty()) {
			throw new InvalidRequestException(problems);
		}
		// Either failing answers 503, and the retry dedups whatever did go through.
		if (!scans.isEmpty()) {
			publisher.publish(scans);
		}
		if (!bagScans.isEmpty()) {
			publisher.publishBagScans(bagScans);
		}
		return ResponseEntity.accepted().build();
	}

	@PostMapping("/api/v1/tracking/bags")
	@PreAuthorize("hasAuthority('SCOPE_tracking:write')")
	@SecurityRequirement(name = SecuritySchemes.CLIENT_CREDENTIALS, scopes = "tracking:write")
	@Operation(summary = "Close a bag",
			description = "Queues a bag's closing: its code and the items sealed in it. Scans of the bag then "
					+ "land on every item; ones sent before the closing are held until it arrives. A code is "
					+ "closed once. Sending the same closing again is safe, a different one under a used code "
					+ "is refused.")
	@ApiResponse(responseCode = "202", description = "Queued", content = @Content)
	@ApiResponse(responseCode = "400", description = "Invalid closing, see errors",
			content = @Content(mediaType = "application/problem+json",
					schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "403", description = "The token lacks the tracking:write scope",
			content = @Content(mediaType = "application/problem+json",
					schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "409", description = "The code was already closed by another closing",
			content = @Content(mediaType = "application/problem+json",
					schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "503", description = "Could not be queued, retry the same request",
			content = @Content(mediaType = "application/problem+json",
					schema = @Schema(implementation = ProblemDetail.class)))
	ResponseEntity<?> close(@Valid @RequestBody BagClosingRequest request, @AuthenticationPrincipal Jwt jwt,
			HttpServletRequest http) {
		String clientId = clientId(jwt);
		List<FieldProblem> problems = new ArrayList<>();
		List<AwbNumber> items = new ArrayList<>(request.items().size());
		int itemProblems = 0;
		for (int i = 0; i < request.items().size() && itemProblems < MAX_ITEM_PROBLEMS; i++) {
			try {
				items.add(AwbNumber.parse(request.items().get(i)));
			}
			catch (InvalidAwbNumberException ex) {
				problems.add(new FieldProblem("items[" + i + "]", "not a valid tracking number: " + ex.getMessage()));
				itemProblems++;
			}
		}
		Integer offset = offsetMinutes(request.closedAt(), "closedAt", problems);
		checkFacility(request.facility(), knownFacilities(Collections.singletonList(request.facility())), "facility",
				problems);
		if (!problems.isEmpty()) {
			throw new InvalidRequestException(problems);
		}

		Instant closedAt = request.closedAt().toInstant();
		BagClosing closing = new BagClosing(EventSource.INTEGRATOR,
				IntegratorEventIds.of(clientId, request.eventId(), closedAt), request.code(), closedAt, offset,
				request.facility(), clock.instant(), items, clientId);
		// Best effort: two different closings racing both get a 202, and the later one
		// is parked as a conflict. The same closing again is queued anyway, since that
		// finishes expanding held scans if an earlier attempt stopped part way.
		boolean taken = bags.find(closing.code())
			.filter(bag -> bag.source() != closing.source() || !bag.sourceEventId().equals(closing.sourceEventId()))
			.isPresent();
		if (taken) {
			ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
					"Bag " + closing.code() + " was already closed by another closing.");
			problem.setTitle(HttpStatus.CONFLICT.getReasonPhrase());
			problem.setInstance(URI.create(http.getRequestURI()));
			return ResponseEntity.status(HttpStatus.CONFLICT).body(problem);
		}
		publisher.publishClosing(closing);
		return ResponseEntity.accepted().build();
	}

	// Keycloak sets client_id only on client-credentials tokens, so this keeps a person's
	// token out even if it somehow carried the scope.
	private static String clientId(Jwt jwt) {
		String clientId = jwt == null ? null : jwt.getClaimAsString("client_id");
		if (clientId == null) {
			throw new AccessDeniedException("scans are written by machine clients only");
		}
		return clientId;
	}

	// Checked here so the caller hears about it. Ingestion still parks a scan of a bag
	// that someone else closes in between.
	private Set<String> closedByOthers(List<ScanEventsRequest.Event> events, String clientId) {
		Set<String> codes = events.stream()
			.map(ScanEventsRequest.Event::bag)
			.filter(Objects::nonNull)
			.collect(Collectors.toSet());
		return codes.isEmpty() ? Set.of() : bags.closedByOthers(codes, clientId);
	}

	private Map<String, Integer> knownFacilities(List<String> codes) {
		Set<String> given = codes.stream().filter(code -> code != null).collect(Collectors.toSet());
		return given.isEmpty() ? Map.of() : repository.facilityIds(given);
	}

	// Checked here so the caller hears about it. Ingestion still parks one that
	// disappears in between.
	private static void checkFacility(String code, Map<String, Integer> known, String field,
			List<FieldProblem> problems) {
		if (code != null && !known.containsKey(code)) {
			problems.add(new FieldProblem(field, "unknown facility"));
		}
	}

	private static Integer offsetMinutes(OffsetDateTime time, String field, List<FieldProblem> problems) {
		int offsetSeconds = time.getOffset().getTotalSeconds();
		if (offsetSeconds < MIN_OFFSET_SECONDS || offsetSeconds > MAX_OFFSET_SECONDS || offsetSeconds % 60 != 0) {
			problems.add(new FieldProblem(field, "offset must be whole minutes, -12:00 to +14:00"));
			return null;
		}
		return offsetSeconds / 60;
	}

	// The broker didn't confirm every scan. Some may be queued; a retry is safe since
	// ingestion drops the copies.
	@ExceptionHandler(ScanPublishException.class)
	ResponseEntity<ProblemDetail> notQueued(ScanPublishException ex, HttpServletRequest request) {
		log.warn("scans not queued: {}", ex.getMessage(), ex);
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
				"The scans could not be queued. Retry the same request.");
		problem.setTitle(HttpStatus.SERVICE_UNAVAILABLE.getReasonPhrase());
		problem.setInstance(URI.create(request.getRequestURI()));
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "5").body(problem);
	}

}
