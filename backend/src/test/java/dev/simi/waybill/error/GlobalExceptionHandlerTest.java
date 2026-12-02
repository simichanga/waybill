package dev.simi.waybill.error;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GlobalExceptionHandlerTest {

	private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

	@Test
	void unexpectedExceptionBecomesAGeneric500WithoutLeakingItsMessage() {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/whatever");

		ResponseEntity<ProblemDetail> response = handler.handleUnexpected(new RuntimeException("db password is x"),
				request);

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
		ProblemDetail body = response.getBody();
		assertThat(body.getStatus()).isEqualTo(500);
		assertThat(body.getTitle()).isEqualTo("Internal Server Error");
		assertThat(body.getDetail()).doesNotContain("db password is x");
		assertThat(body.getInstance()).hasToString("/api/v1/whatever");
	}

	@Test
	void accessDeniedExceptionsAreRethrownForSpringSecurityToHandle() {
		AccessDeniedException ex = new AccessDeniedException("nope");

		assertThatThrownBy(() -> handler.rethrowSecurityExceptions(ex)).isSameAs(ex);
	}

	@Test
	void authenticationExceptionsAreRethrownForSpringSecurityToHandle() {
		BadCredentialsException ex = new BadCredentialsException("nope");

		assertThatThrownBy(() -> handler.rethrowSecurityExceptions(ex)).isSameAs(ex);
	}

}
