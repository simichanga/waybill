package dev.simi.waybill.error;

import java.util.Map;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

// The 401, 403 and 429 all come out of this one method, so pin its exact
// output here instead of matching substrings in the integration tests.
class ProblemDetailResponsesTest {

	private final ObjectMapper objectMapper = JsonMapper.builder().build();

	@Test
	void writesTheFullProblemDetailShape() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/widgets/42");
		MockHttpServletResponse response = new MockHttpServletResponse();

		ProblemDetailResponses.write(request, response, objectMapper, HttpStatus.FORBIDDEN,
				"The token doesn't grant access to this resource.");

		assertThat(response.getStatus()).isEqualTo(403);
		assertThat(response.getContentType()).isEqualTo("application/problem+json");

		Map<String, Object> body = objectMapper.readValue(response.getContentAsString(), Map.class);
		assertThat(body).containsOnly(Map.entry("type", "about:blank"), Map.entry("title", "Forbidden"),
				Map.entry("status", 403), Map.entry("detail", "The token doesn't grant access to this resource."),
				Map.entry("instance", "/api/v1/widgets/42"));
	}

}
