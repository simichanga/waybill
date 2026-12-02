package dev.simi.waybill.tracking;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import dev.simi.waybill.TestcontainersConfiguration;

import static org.assertj.core.api.Assertions.assertThat;

// The public lookup end to end, over HTTP, as an anonymous caller, against the dev
// seed (backend/src/dev/db/seed). No Keycloak: nothing here signs in.
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TrackingLookupTests {

	// Valid S10, not in the seed.
	private static final String UNKNOWN = "PA999999995RO";

	private final HttpClient httpClient = HttpClient.newHttpClient();

	@LocalServerPort
	private int port;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private RedisConnectionFactory redisConnectionFactory;

	// Every test calls from one address, so the rate limit would carry over.
	@BeforeEach
	void flushRateLimitCounters() {
		redisConnectionFactory.getConnection().serverCommands().flushAll();
	}

	@Test
	void anonymousCallerGetsStatusAndTimeline() throws IOException, InterruptedException {
		HttpResponse<String> response = get("/api/v1/tracking/PA100000017RO");

		assertThat(response.statusCode()).isEqualTo(200);
		JsonNode body = objectMapper.readTree(response.body());
		assertThat(body.get("number").asString()).isEqualTo("PA100000017RO");
		assertThat(body.get("status").asString()).isEqualTo("DELIVERED");
		JsonNode events = body.get("events");
		assertThat(events).hasSize(9);
		assertThat(events.get(0).get("type").asString()).isEqualTo("ANNOUNCED_ELECTRONICALLY");
		// An electronic announcement happens nowhere in particular.
		assertThat(events.get(0).has("facility")).isFalse();
		JsonNode delivered = events.get(8);
		assertThat(delivered.get("type").asString()).isEqualTo("DELIVERED");
		assertThat(delivered.get("facility").get("county").asString()).isEqualTo("RO-CJ");
		// statusAt is the delivery, in the same local time as the event.
		assertThat(body.get("statusAt").asString()).isEqualTo(delivered.get("occurredAt").asString());
	}

	@Test
	void timesAreLocalToTheFacility() throws IOException, InterruptedException {
		JsonNode body = objectMapper.readTree(get("/api/v1/tracking/RB200000010CN").body());

		assertThat(body.get("status").asString()).isEqualTo("IN_CUSTOMS");
		JsonNode events = body.get("events");
		assertThat(events.get(1).get("occurredAt").asString()).endsWith("+08:00");
		assertThat(events.get(1).get("facility").has("county")).isFalse();
		assertThat(events.get(4).get("occurredAt").asString()).matches(".*\\+0[23]:00");
	}

	@Test
	void numberIsNormalized() throws IOException, InterruptedException {
		HttpResponse<String> response = get("/api/v1/tracking/pa%20100%20000%20017%20ro");

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(objectMapper.readTree(response.body()).get("number").asString()).isEqualTo("PA100000017RO");
	}

	@Test
	void malformedNumberIsA400SayingWhy() throws IOException, InterruptedException {
		HttpResponse<String> response = get("/api/v1/tracking/PA100000018RO");

		assertThat(response.statusCode()).isEqualTo(400);
		assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
		assertThat(objectMapper.readTree(response.body()).get("detail").asString()).contains("check digit");
	}

	// Existence is public by design, but the 404 itself mustn't add anything.
	@Test
	void unknownNumberAnswersLikeAnUnknownPath() throws IOException, InterruptedException {
		HttpResponse<String> unknownNumber = get("/api/v1/tracking/" + UNKNOWN);
		// Public too, so neither answer is a 401.
		HttpResponse<String> unknownPath = get("/docs/nothing-here");

		assertThat(unknownNumber.statusCode()).isEqualTo(404);
		assertThat(unknownPath.statusCode()).isEqualTo(404);
		assertThat(withoutInstance(unknownNumber.body())).isEqualTo(withoutInstance(unknownPath.body()));
	}

	// Only the lookup itself is public, not whatever gets added under it later.
	@Test
	void pathsBelowTheLookupAreNotPublic() throws IOException, InterruptedException {
		assertThat(get("/api/v1/tracking/" + UNKNOWN + "/events").statusCode()).isEqualTo(401);
	}

	@Test
	void anonymousLookupCreatesNoSession() throws IOException, InterruptedException {
		HttpResponse<String> response = get("/api/v1/tracking/PA100000017RO");

		assertThat(response.headers().allValues("Set-Cookie")).noneMatch(cookie -> cookie.startsWith("SESSION="));
	}

	// A browser with a session cookie goes through the browser chain.
	@Test
	void staleSessionCookieStillGetsTheLookup() throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient.send(
				request("/api/v1/tracking/PA100000017RO").header("Cookie", "SESSION=stale").GET().build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);
	}

	@Test
	void anUnchangedItemAnswers304() throws IOException, InterruptedException {
		HttpResponse<String> first = get("/api/v1/tracking/PA100000017RO");
		String etag = first.headers().firstValue("ETag").orElseThrow();

		HttpResponse<String> again = httpClient.send(
				request("/api/v1/tracking/PA100000017RO").header("If-None-Match", etag).GET().build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(again.statusCode()).isEqualTo(304);
		assertThat(again.body()).isEmpty();
		assertThat(again.headers().firstValue("ETag")).contains(etag);
		assertThat(get("/api/v1/tracking/PA100000017RO").headers().firstValue("ETag")).contains(etag);
	}

	// Clients revalidate every time, not keep it: Spring Security's no-store default
	// would make every poll a full answer.
	@Test
	void lookupIsRevalidatedNotStored() throws IOException, InterruptedException {
		HttpResponse<String> found = get("/api/v1/tracking/PA100000017RO");
		HttpResponse<String> unchanged = httpClient.send(request("/api/v1/tracking/PA100000017RO")
			.header("If-None-Match", found.headers().firstValue("ETag").orElseThrow())
			.GET()
			.build(), HttpResponse.BodyHandlers.ofString());

		for (HttpResponse<String> response : List.of(found, unchanged)) {
			assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-cache");
			assertThat(response.headers().firstValue("Pragma")).isEmpty();
			assertThat(response.headers().firstValue("Expires")).isEmpty();
		}
		assertThat(found.headers().firstValue("Content-Type")).contains("application/json");
	}

	@Test
	void lookupIsRateLimited() throws IOException, InterruptedException {
		HttpResponse<String> last = null;
		for (int i = 0; i < 25; i++) {
			last = get("/api/v1/tracking/PA100000017RO");
		}

		assertThat(last.statusCode()).isEqualTo(429);
		assertThat(last.headers().firstValue("Retry-After")).isPresent();
	}

	@Test
	void lookupIsInTheIntegratorsReference() throws IOException, InterruptedException {
		JsonNode docs = objectMapper.readTree(get("/docs/openapi/integrators").body());
		JsonNode operation = docs.get("paths").get("/api/v1/tracking/{number}").get("get");

		assertThat(operation.get("responses").properties()).extracting(Map.Entry::getKey)
			.contains("200", "304", "400", "404", "429");
		// The body goes out as cached bytes, so the schema has to be named, not inferred.
		assertThat(operation.at("/responses/200/content/application~1json/schema/$ref").asString())
			.isEqualTo("#/components/schemas/Tracking");
		// Public: no security requirement on the operation.
		assertThat(operation.has("security")).isFalse();
	}

	private HttpResponse<String> get(String path) throws IOException, InterruptedException {
		return httpClient.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpRequest.Builder request(String path) {
		return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
	}

	private String withoutInstance(String body) {
		JsonNode node = objectMapper.readTree(body);
		((ObjectNode) node).remove("instance");
		return node.toString();
	}

}
