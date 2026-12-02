package dev.simi.waybill.tracking;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import dev.simi.waybill.error.NotFoundException;

@RestController
@Tag(name = "Tracking", description = "Where an item is. Public: no sign-in, nothing personal in the answer.")
class TrackingController {

	private final LookupCache cache;

	TrackingController(LookupCache cache) {
		this.cache = cache;
	}

	@GetMapping("/api/v1/tracking/{number}")
	@Operation(summary = "Track an item",
			description = "The item's current status and its events, oldest first. Status and event types are "
					+ "stable codes for the client to translate. The same 404 answers an unknown number and an "
					+ "unknown path. " + "Send the ETag back in If-None-Match to get a 304 when nothing changed.")
	@ApiResponse(responseCode = "200", description = "Found",
			content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
					schema = @Schema(implementation = TrackingResponse.class)))
	@ApiResponse(responseCode = "304", description = "Unchanged since the ETag sent in If-None-Match",
			content = @Content)
	@ApiResponse(responseCode = "400", description = "Not a valid tracking number",
			content = @Content(mediaType = "application/problem+json",
					schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "404", description = "No item with this number",
			content = @Content(mediaType = "application/problem+json",
					schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "429", description = "Rate limited, see Retry-After",
			content = @Content(mediaType = "application/problem+json",
					schema = @Schema(implementation = ProblemDetail.class)))
	ResponseEntity<byte[]> track(@Parameter(description = "UPU S10, case and spaces ignored",
			example = "PA100000017RO") @PathVariable String number) {
		byte[] body = cache.lookup(AwbNumber.parse(number))
			.orElseThrow(NotFoundException::new)
			.getBytes(StandardCharsets.UTF_8);
		// Spring answers a matching If-None-Match with a 304 itself. no-cache so clients
		// and proxies revalidate every time instead of showing an old status; the 304
		// keeps that cheap.
		return ResponseEntity.ok()
			.contentType(MediaType.APPLICATION_JSON)
			.cacheControl(CacheControl.noCache())
			.eTag(etag(body))
			.body(body);
	}

	// A hash of the bytes, so every replica gives the same tag for the same view, and
	// a refill that reads unchanged data keeps it.
	private static String etag(byte[] body) {
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(body);
			return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(hash, 16));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is in every JDK", ex);
		}
	}

	// The format is public, so saying what is wrong with it gives nothing away and
	// helps someone who mistyped a digit.
	@ExceptionHandler(InvalidAwbNumberException.class)
	ProblemDetail invalidNumber(InvalidAwbNumberException ex, HttpServletRequest request) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
				"Not a valid tracking number: " + ex.getMessage() + ".");
		problem.setTitle(HttpStatus.BAD_REQUEST.getReasonPhrase());
		problem.setInstance(URI.create(request.getRequestURI()));
		return problem;
	}

}
