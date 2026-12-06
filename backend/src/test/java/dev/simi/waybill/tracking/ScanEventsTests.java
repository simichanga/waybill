package dev.simi.waybill.tracking;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import dev.simi.waybill.TestcontainersConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static dev.simi.waybill.tracking.ScanIngestionTests.newNumber;

// The write endpoint through the real broker and database, with mock tokens. That real
// Keycloak tokens carry the scope, and others don't, is WaybillApplicationTests'.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class ScanEventsTests {

	private static final String PATH = "/api/v1/tracking/events";

	private static final String BAGS = "/api/v1/tracking/bags";

	private static final Duration WAIT = Duration.ofSeconds(15);

	@Autowired
	private MockMvc mvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private TrackingRepository lookup;

	@Autowired
	private RedisConnectionFactory redisConnectionFactory;

	@Autowired
	private MeterRegistry meterRegistry;

	@Autowired
	private ScanIngestion ingestion;

	@Autowired
	private JdbcClient jdbc;

	@BeforeEach
	void flushRateLimitCounters() {
		redisConnectionFactory.getConnection().serverCommands().flushAll();
	}

	@Test
	void queuedScansReachTheTimelineWithTheirLocalOffset() throws Exception {
		AwbNumber number = newNumber();
		Instant arrived = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MILLIS);
		String body = events(event("a-1", number.code(), "POSTED", local(arrived.minusSeconds(7200)), null),
				event("a-2", number.code(), "ARRIVED_AT_SORTING_CENTRE", local(arrived), "RO-B-SC"));

		assertThat(send(integrator(), body).getResponse().getStatus()).isEqualTo(202);

		await().atMost(WAIT).untilAsserted(() -> assertThat(lookup.findByNumber(number)).hasValueSatisfying(item -> {
			assertThat(item.events()).hasSize(2);
			assertThat(item.events().get(0).utcOffsetMinutes()).isEqualTo(120);
			assertThat(item.events().get(1).occurredAt()).isEqualTo(arrived);
			assertThat(item.status()).isEqualTo(TrackingStatus.IN_TRANSIT);
		}));
	}

	@Test
	void retryingARequestWritesNothingTwice() throws Exception {
		AwbNumber number = newNumber();
		String body = events(event("r-1", number.code(), "POSTED", now(), null));

		send(integrator(), body);
		await().atMost(WAIT).until(() -> lookup.findByNumber(number).isPresent());
		double duplicates = duplicates();

		assertThat(send(integrator(), body).getResponse().getStatus()).isEqualTo(202);

		// Tests run one at a time, so the next duplicate counted is this retry.
		await().atMost(WAIT).until(() -> duplicates() > duplicates);
		assertThat(lookup.findByNumber(number)).hasValueSatisfying(item -> assertThat(item.events()).hasSize(1));
	}

	@Test
	void anotherClientsIdsAreItsOwn() throws Exception {
		AwbNumber number = newNumber();
		String occurredAt = now();
		send(integrator("acme"), events(event("same", number.code(), "POSTED", occurredAt, null)));
		send(integrator("other"), events(event("same", number.code(), "POSTED", occurredAt, null)));

		await().atMost(WAIT)
			.untilAsserted(() -> assertThat(lookup.findByNumber(number))
				.hasValueSatisfying(item -> assertThat(item.events()).hasSize(2)));
	}

	@Test
	void everyInvalidScanIsNamed() throws Exception {
		String number = newNumber().code();
		String body = events(event("ok", number, "POSTED", now(), null),
				event("has space", number, "POSTED", now(), null),
				event("bad-number", "PA100000018RO", "POSTED", now(), null),
				event("bad-facility", number, "POSTED", now(), "RO-NOPE"),
				event("bad-offset", number, "POSTED", "2026-11-26T09:00:00+15:00", null));

		JsonNode problem = problem(send(integrator(), body), 400);

		// Bean validation answers first; the domain checks run once the shape is right.
		assertThat(fields(problem)).containsExactly("events[1].eventId");

		body = events(event("ok", number, "POSTED", now(), null),
				event("bad-number", "PA100000018RO", "POSTED", now(), null),
				event("bad-facility", number, "POSTED", now(), "RO-NOPE"),
				event("bad-offset", number, "POSTED", "2026-11-26T09:00:00+15:00", null));
		problem = problem(send(integrator(), body), 400);
		assertThat(fields(problem)).containsExactly("events[1].number", "events[2].facility", "events[3].occurredAt");
		assertThat(problem.get("errors").get(0).get("message").asString()).startsWith("not a valid tracking number");
	}

	@Test
	void unknownEventTypeNamesTheField() throws Exception {
		String body = events(event("x", newNumber().code(), "TELEPORTED", now(), null));

		JsonNode problem = problem(send(integrator(), body), 400);

		assertThat(fields(problem)).containsExactly("events[0].type");
		assertThat(problem.toString()).doesNotContain("dev.simi");
	}

	@Test
	void emptyAndOversizedRequestsAreRefused() throws Exception {
		assertThat(fields(problem(send(integrator(), "{\"events\":[]}"), 400))).containsExactly("events");

		String one = event("x", newNumber().code(), "POSTED", now(), null);
		String tooMany = "{\"events\":[" + String.join(",", Collections.nCopies(ScanIngestion.MAX_BATCH + 1, one))
				+ "]}";
		assertThat(fields(problem(send(integrator(), tooMany), 400))).containsExactly("events");
	}

	@Test
	void tokenWithoutTheScopeIsForbidden() throws Exception {
		String body = events(event("x", newNumber().code(), "POSTED", now(), null));

		problem(send(jwt().jwt(token -> token.claim("client_id", "acme")), body), 403);
	}

	// Refused before the body is read, so a caller who can't write learns nothing
	// about what a valid request looks like.
	@Test
	void tokenWithoutTheScopeIsForbiddenWhateverTheBody() throws Exception {
		problem(send(jwt(), "{\"events\":[]}"), 403);
		problem(send(jwt(), "not json"), 403);
	}

	// A person's token never has client_id, whatever scopes it carries.
	@Test
	void scopeWithoutAMachineClientIsForbidden() throws Exception {
		String body = events(event("x", newNumber().code(), "POSTED", now(), null));

		problem(send(jwt().authorities(new SimpleGrantedAuthority("SCOPE_tracking:write")), body), 403);
	}

	@Test
	void anonymousCallerIsUnauthorized() throws Exception {
		String body = events(event("x", newNumber().code(), "POSTED", now(), null));

		MvcResult result = mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();

		assertThat(result.getResponse().getStatus()).isEqualTo(401);
	}

	@Test
	void aBagScanReachesEveryItemInTheClosedBag() throws Exception {
		List<AwbNumber> items = announced(2);
		String bag = newBagCode();

		assertThat(send(BAGS, integrator(),
				closing("c-1", bag, now(), "RO-B-SC", items.get(0).code(), items.get(1).code()))
			.getResponse()
			.getStatus()).isEqualTo(202);
		assertThat(send(integrator(), events(bagEvent("b-1", bag, "ARRIVED_AT_SORTING_CENTRE", now(), "RO-B-SC")))
			.getResponse()
			.getStatus()).isEqualTo(202);

		await().atMost(WAIT).untilAsserted(() -> {
			for (AwbNumber number : items) {
				assertThat(lookup.findByNumber(number).orElseThrow().events()).hasSize(2);
			}
		});
	}

	// Knowing another client's bag code shouldn't let you write to its parcels. A bag
	// scan from a client that didn't close the bag gets refused or parked, never
	// expanded.
	@Test
	void aBagScanFromAnotherClientLeavesItsItemsAlone() throws Exception {
		List<AwbNumber> items = announced(2);
		String bag = newBagCode();
		send(BAGS, integrator("acme"), closing("c-1", bag, now(), "RO-B-SC", items.get(0).code(), items.get(1).code()));
		await().atMost(WAIT)
			.until(() -> jdbc.sql("SELECT count(*) FROM tracking.bag WHERE code = :code")
				.param("code", bag)
				.query(Integer.class)
				.single() == 1);

		send(integrator("other"), events(bagEvent("d-1", bag, "DELIVERED", now(), "RO-B-SC")));
		// Then the owner's own scan. One bag consumer works through the queue in order,
		// so once this one lands the other one has been dealt with.
		send(integrator("acme"), events(bagEvent("a-1", bag, "ARRIVED_AT_SORTING_CENTRE", now(), "RO-B-SC")));

		await().atMost(WAIT).untilAsserted(() -> {
			for (AwbNumber number : items) {
				TrackedItem item = lookup.findByNumber(number).orElseThrow();
				assertThat(item.events()).extracting(TrackedItem.TimelineEvent::type)
					.contains(EventType.ARRIVED_AT_SORTING_CENTRE);
			}
		});
		for (AwbNumber number : items) {
			TrackedItem item = lookup.findByNumber(number).orElseThrow();
			assertThat(item.events()).extracting(TrackedItem.TimelineEvent::type)
				.as(number.code())
				.doesNotContain(EventType.DELIVERED);
			assertThat(item.status()).as(number.code()).isNotEqualTo(TrackingStatus.DELIVERED);
		}
	}

	@Test
	void aScanOfAnotherClientsClosedBagIsRefused() throws Exception {
		List<AwbNumber> items = announced(1);
		String bag = newBagCode();
		send(BAGS, integrator("acme"), closing("c-1", bag, now(), "RO-B-SC", items.get(0).code()));
		await().atMost(WAIT)
			.until(() -> jdbc.sql("SELECT count(*) FROM tracking.bag WHERE code = :code")
				.param("code", bag)
				.query(Integer.class)
				.single() == 1);

		String numberScan = event("n-1", items.get(0).code(), "ARRIVED_AT_SORTING_CENTRE", now(), "RO-B-SC");
		String bagScan = bagEvent("d-1", bag, "DELIVERED", now(), "RO-B-SC");

		JsonNode problem = problem(send(integrator("other"), events(numberScan, bagScan)), 400);

		assertThat(fields(problem)).containsExactly("events[1].bag");
		MvcResult owner = send(integrator("acme"), events(bagEvent("a-1", bag, "DELIVERED", now(), "RO-B-SC")));
		assertThat(owner.getResponse().getStatus()).isEqualTo(202);
	}

	@Test
	void theSameClosingAgainIsAcceptedAndAnotherOneConflicts() throws Exception {
		String bag = newBagCode();
		String closedAt = now();
		String body = closing("c-1", bag, closedAt, null, newNumber().code());
		send(BAGS, integrator(), body);
		await().atMost(WAIT)
			.until(() -> jdbc.sql("SELECT count(*) FROM tracking.bag WHERE code = :code")
				.param("code", bag)
				.query(Integer.class)
				.single() == 1);

		assertThat(send(BAGS, integrator(), body).getResponse().getStatus()).isEqualTo(202);
		JsonNode problem = problem(send(BAGS, integrator(), closing("c-2", bag, closedAt, null, newNumber().code())),
				409);
		assertThat(problem.get("detail").asString()).contains(bag);
	}

	@Test
	void aScanGivesANumberOrABagAndABagScanCreatesNoItem() throws Exception {
		String number = newNumber().code();
		String body = events(
				"{\"eventId\":\"both\",\"number\":\"%s\",\"bag\":\"B1\",\"type\":\"ARRIVED_AT_SORTING_CENTRE\",\"occurredAt\":\"%s\"}"
					.formatted(number, now()),
				"{\"eventId\":\"neither\",\"type\":\"ARRIVED_AT_SORTING_CENTRE\",\"occurredAt\":\"%s\"}"
					.formatted(now()),
				bagEvent("birth", "B1", "POSTED", now(), null));

		JsonNode problem = problem(send(integrator(), body), 400);

		assertThat(fields(problem)).containsExactly("events[0].bag", "events[1].number", "events[2].type");
	}

	@Test
	void everyInvalidPartOfAClosingIsNamed() throws Exception {
		String body = closing("c-1", newBagCode(), "2026-11-26T09:00:00+15:00", "RO-NOPE", newNumber().code(),
				"PA100000018RO");

		JsonNode problem = problem(send(BAGS, integrator(), body), 400);

		assertThat(fields(problem)).containsExactly("items[1]", "closedAt", "facility");
		assertThat(fields(
				problem(send(BAGS, integrator(), closing("c-1", "has space", now(), null, newNumber().code())), 400)))
			.containsExactly("code");
		assertThat(fields(problem(send(BAGS, integrator(), closing("c-1", newBagCode(), now(), null)), 400)))
			.containsExactly("items");
	}

	@Test
	void closingWithoutTheScopeIsForbiddenWhateverTheBody() throws Exception {
		problem(send(BAGS, jwt(), "{}"), 403);
		problem(send(BAGS, jwt(), "not json"), 403);
		problem(send(BAGS, jwt().authorities(new SimpleGrantedAuthority("SCOPE_tracking:write")),
				closing("c-1", newBagCode(), now(), null, newNumber().code())), 403);
	}

	private List<AwbNumber> announced(int count) {
		List<AwbNumber> numbers = Stream.generate(ScanIngestionTests::newNumber).distinct().limit(count).toList();
		ingestion.ingest(numbers.stream()
			.map(number -> ScanIngestionTests.scan(number, EventType.ANNOUNCED_ELECTRONICALLY,
					Instant.now().minusSeconds(7200)))
			.toList());
		return numbers;
	}

	private static String newBagCode() {
		return "TESTBAG" + ThreadLocalRandom.current().nextLong(1_000_000_000_000L);
	}

	private double duplicates() {
		Counter counter = meterRegistry.find("tracking.ingest.scans").tag("outcome", "duplicate").counter();
		return counter == null ? 0 : counter.count();
	}

	private static JwtRequestPostProcessor integrator() {
		return integrator("acme");
	}

	private static JwtRequestPostProcessor integrator(String clientId) {
		return jwt().jwt(token -> token.claim("client_id", clientId))
			.authorities(new SimpleGrantedAuthority("SCOPE_tracking:write"));
	}

	private MvcResult send(JwtRequestPostProcessor token, String body) throws Exception {
		return send(PATH, token, body);
	}

	private MvcResult send(String path, JwtRequestPostProcessor token, String body) throws Exception {
		return mvc.perform(post(path).with(token).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
	}

	private JsonNode problem(MvcResult result, int status) throws Exception {
		assertThat(result.getResponse().getStatus()).isEqualTo(status);
		assertThat(result.getResponse().getContentType()).isEqualTo("application/problem+json");
		return objectMapper.readTree(result.getResponse().getContentAsString());
	}

	private static List<String> fields(JsonNode problem) {
		return problem.get("errors").valueStream().map(error -> error.get("field").asString()).toList();
	}

	private static String events(String... events) {
		return "{\"events\":[" + String.join(",", events) + "]}";
	}

	private static String event(String eventId, String number, String type, String occurredAt, String facility) {
		return "{\"eventId\":\"%s\",\"number\":\"%s\",\"type\":\"%s\",\"occurredAt\":\"%s\"%s}".formatted(eventId,
				number, type, occurredAt, facility == null ? "" : ",\"facility\":\"" + facility + "\"");
	}

	private static String bagEvent(String eventId, String bag, String type, String occurredAt, String facility) {
		return "{\"eventId\":\"%s\",\"bag\":\"%s\",\"type\":\"%s\",\"occurredAt\":\"%s\"%s}".formatted(eventId, bag,
				type, occurredAt, facility == null ? "" : ",\"facility\":\"" + facility + "\"");
	}

	private static String closing(String eventId, String code, String closedAt, String facility, String... items) {
		String list = Stream.of(items).map(item -> "\"" + item + "\"").collect(Collectors.joining(","));
		return "{\"eventId\":\"%s\",\"code\":\"%s\",\"closedAt\":\"%s\"%s,\"items\":[%s]}".formatted(eventId, code,
				closedAt, facility == null ? "" : ",\"facility\":\"" + facility + "\"", list);
	}

	// A minute ago, so ingestion's clock clamp never applies. Relative, since the test
	// database only has partitions from this month on.
	private static String now() {
		return local(Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MILLIS));
	}

	// Romanian winter time, as a scanner in Bucharest would send it.
	private static String local(Instant time) {
		return time.atOffset(ZoneOffset.ofHours(2)).toString();
	}

}
