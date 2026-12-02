package dev.simi.waybill.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AccessLogFilterTest {

	private final Logger accessLog = (Logger) LoggerFactory.getLogger("dev.simi.waybill.access");

	private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

	private final AccessLogFilter filter = new AccessLogFilter();

	private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/me");

	private final MockHttpServletResponse response = new MockHttpServletResponse();

	@BeforeEach
	void attachAppender() {
		appender.start();
		accessLog.addAppender(appender);
	}

	@AfterEach
	void detachAppender() {
		accessLog.detachAppender(appender);
	}

	@Test
	void logsTheStatusTheChainSet() throws Exception {
		filter.doFilter(request, response, (_, _) -> response.setStatus(404));

		assertThat(loggedStatus()).isEqualTo(404);
	}

	@Test
	void escapedExceptionIsLoggedAs500AndStillPropagates() {
		assertThatThrownBy(() -> filter.doFilter(request, response, (_, _) -> {
			throw new IllegalStateException("boom");
		})).isInstanceOf(IllegalStateException.class);

		assertThat(loggedStatus()).isEqualTo(500);
	}

	// Once committed, the client already has this status - the exception can't change it.
	@Test
	void exceptionAfterCommitKeepsTheCommittedStatus() {
		assertThatThrownBy(() -> filter.doFilter(request, response, (_, _) -> {
			response.setStatus(201);
			response.flushBuffer();
			throw new IllegalStateException("boom");
		})).isInstanceOf(IllegalStateException.class);

		assertThat(loggedStatus()).isEqualTo(201);
	}

	private Object loggedStatus() {
		assertThat(appender.list).hasSize(1);
		return appender.list.getFirst()
			.getKeyValuePairs()
			.stream()
			.filter(kv -> kv.key.equals("http.status"))
			.findFirst()
			.orElseThrow().value;
	}

}
