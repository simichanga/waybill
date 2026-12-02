package dev.simi.waybill.error;

import java.net.URI;
import java.util.List;

import tools.jackson.core.JacksonException;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springdoc.api.OpenApiResourceNotFoundException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import dev.simi.waybill.error.InvalidRequestException.FieldProblem;

// The base class already turns Spring MVC's own errors (failed @Valid, bad path
// variable, wrong method, ResponseStatusException) into ProblemDetails.
// The handlers here cover what it doesn't, and give a bad request body the
// errors list (field and message) so a client can point at the field.
@RestControllerAdvice
class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

	// Otherwise the catch-all below turns a 401/403 into a 500 before Spring
	// Security's ExceptionTranslationFilter ever sees it. Rethrown, they reach
	// the handlers in SecurityConfig.
	@ExceptionHandler({ AccessDeniedException.class, AuthenticationException.class })
	void rethrowSecurityExceptions(RuntimeException ex) {
		throw ex;
	}

	// One body for every 404, whether the route doesn't exist or a lookup found
	// nothing. Spring's own says "No static resource ...", which would tell an
	// unknown tracking number apart from a wrong path.
	// springdoc throws its own for an unknown API group (/docs/openapi/<name>),
	// which the catch-all below would turn into a 500.
	@ExceptionHandler({ NotFoundException.class, OpenApiResourceNotFoundException.class })
	ResponseEntity<ProblemDetail> handleNotFound(HttpServletRequest request) {
		return notFound(request.getRequestURI());
	}

	@Override
	protected ResponseEntity<Object> handleNoResourceFoundException(NoResourceFoundException ex, HttpHeaders headers,
			HttpStatusCode status, WebRequest request) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND).body(notFound(path(request)).getBody());
	}

	@Override
	protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		List<FieldProblem> errors = ex.getBindingResult()
			.getFieldErrors()
			.stream()
			.map(error -> new FieldProblem(error.getField(), error.getDefaultMessage()))
			.toList();
		return ResponseEntity.badRequest().body(badRequest(path(request), errors));
	}

	@ExceptionHandler(InvalidRequestException.class)
	ResponseEntity<ProblemDetail> handleInvalidRequest(InvalidRequestException ex, HttpServletRequest request) {
		return ResponseEntity.badRequest().body(badRequest(request.getRequestURI(), ex.errors()));
	}

	// Malformed JSON, or a value of the wrong type such as an unknown enum name. The
	// field comes from Jackson's path; its message would name our classes.
	@Override
	protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		List<FieldProblem> errors = List.of();
		if (ex.getCause() instanceof JacksonException jackson && !jackson.getPath().isEmpty()) {
			errors = List.of(new FieldProblem(fieldPath(jackson), "not a valid value"));
		}
		ProblemDetail problem = badRequest(path(request), errors);
		problem.setDetail("The request body could not be read.");
		return ResponseEntity.badRequest().body(problem);
	}

	private static ProblemDetail badRequest(String path, List<FieldProblem> errors) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
				"The request has invalid fields.");
		problem.setTitle(HttpStatus.BAD_REQUEST.getReasonPhrase());
		problem.setInstance(URI.create(path));
		if (!errors.isEmpty()) {
			problem.setProperty("errors", errors);
		}
		return problem;
	}

	// The same notation as bean validation's field paths: events[2].type.
	private static String fieldPath(JacksonException ex) {
		StringBuilder path = new StringBuilder();
		for (JacksonException.Reference reference : ex.getPath()) {
			if (reference.getPropertyName() != null) {
				if (!path.isEmpty()) {
					path.append('.');
				}
				path.append(reference.getPropertyName());
			}
			else if (reference.getIndex() >= 0) {
				path.append('[').append(reference.getIndex()).append(']');
			}
		}
		return path.toString();
	}

	private static String path(WebRequest request) {
		return ((ServletWebRequest) request).getRequest().getRequestURI();
	}

	private static ResponseEntity<ProblemDetail> notFound(String path) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND,
				"Nothing was found at this address.");
		problem.setTitle(HttpStatus.NOT_FOUND.getReasonPhrase());
		problem.setInstance(URI.create(path));
		return ResponseEntity.status(HttpStatus.NOT_FOUND).body(problem);
	}

	// Anything else is a bug. Log it properly, but don't hand the exception
	// message to the caller.
	@ExceptionHandler(Exception.class)
	ResponseEntity<ProblemDetail> handleUnexpected(Exception ex, HttpServletRequest request) {
		log.error("unhandled exception on {} {}", request.getMethod(), request.getRequestURI(), ex);
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
				"Something went wrong processing this request.");
		problem.setTitle(HttpStatus.INTERNAL_SERVER_ERROR.getReasonPhrase());
		problem.setInstance(URI.create(request.getRequestURI()));
		return ResponseEntity.internalServerError().body(problem);
	}

}
