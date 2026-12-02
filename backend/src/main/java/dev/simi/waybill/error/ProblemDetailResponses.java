package dev.simi.waybill.error;

import java.io.IOException;

import tools.jackson.databind.ObjectMapper;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;

// For the 401/403 handlers and the rate limiter. They run as filters in front
// of Spring MVC, so they write the response themselves, and this keeps their
// body the same shape as GlobalExceptionHandler's. Not ProblemDetail itself,
// it relies on a Jackson mixin a plain ObjectMapper doesn't have.
public final class ProblemDetailResponses {

	private ProblemDetailResponses() {
	}

	public static void write(HttpServletRequest request, HttpServletResponse response, ObjectMapper objectMapper,
			HttpStatus status, String detail) throws IOException {
		response.setStatus(status.value());
		response.setContentType("application/problem+json");
		objectMapper.writeValue(response.getWriter(),
				new Problem("about:blank", status.getReasonPhrase(), status.value(), detail, request.getRequestURI()));
	}

	private record Problem(String type, String title, int status, String detail, String instance) {
	}

}
