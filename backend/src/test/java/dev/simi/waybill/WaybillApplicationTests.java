package dev.simi.waybill;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import static org.assertj.core.api.Assertions.assertThat;

// Health showing db/redis/rabbit UP is what tells us the containers in
// TestcontainersConfiguration are reachable, not just started.
//
// Keycloak has no @ServiceConnection support, so it's wired the good ol' way:
// a static @Container field plus @DynamicPropertySource.
@Testcontainers
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
// Tests swap metric exporters for an in-memory registry unless told otherwise, so
// without this there is no /actuator/prometheus to scrape.
@AutoConfigureMetrics
class WaybillApplicationTests {

	private static final String REALM = "awb-dev";

	private static final String CLIENT_ID = "awb-backend";

	private static final String CLIENT_SECRET = "awb-backend-dev-secret";

	private static final String ADMIN_PASSWORD = "admin-dev-password";

	private static final String SCANS = "/api/v1/tracking/events";

	// Same realm file docker-compose.yml mounts into the real Keycloak. The image is
	// stock, without the awb login theme the realm names, so Keycloak falls back to
	// its own server-rendered pages, which logIn() can read the form from.
	@Container
	static GenericContainer<?> keycloak = new GenericContainer<>(System.getenv("KEYCLOAK_IMAGE"))
		.withCommand("start-dev", "--import-realm")
		// Same path prefix as behind the proxy in compose.
		.withEnv("KC_HTTP_RELATIVE_PATH", "/auth")
		// For the admin API, to point back-channel logout at this test's app.
		.withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
		.withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", ADMIN_PASSWORD)
		// So Keycloak can call this test's app back, wherever the JVM runs (host, CI
		// runner, or act's job container). The port is only known later.
		.withAccessToHost(true)
		.withExposedPorts(8080)
		.withCopyFileToContainer(MountableFile.forHostPath(Path.of("..", "keycloak", "realm-awb-dev.json")),
				"/opt/keycloak/data/import/realm-awb-dev.json")
		.waitingFor(Wait.forHttp("/auth/realms/" + REALM + "/.well-known/openid-configuration")
			.forStatusCode(200)
			.withStartupTimeout(Duration.ofSeconds(120)));

	@DynamicPropertySource
	static void keycloakProperties(DynamicPropertyRegistry registry) {
		// Every Keycloak URL in application.yml comes from these two. Compose has a
		// public and an internal address, the test has just the one.
		registry.add("KEYCLOAK_ISSUER_URI", WaybillApplicationTests::issuerUri);
		registry.add("KEYCLOAK_INTERNAL_URI", WaybillApplicationTests::issuerUri);
	}

	private static String issuerUri() {
		return "http://%s:%d/auth/realms/%s".formatted(keycloak.getHost(), keycloak.getMappedPort(8080), REALM);
	}

	@LocalServerPort
	private int port;

	@LocalManagementPort
	private int managementPort;

	@Autowired
	private RedisConnectionFactory redisConnectionFactory;

	@Autowired
	private SessionRepository<? extends Session> sessions;

	private final HttpClient httpClient = HttpClient.newHttpClient();

	// All tests share one Redis and one source IP, so earlier requests would count
	// toward the next test's rate limit. Easier to flush than to tune capacity.
	@BeforeEach
	void flushRateLimitCounters() {
		redisConnectionFactory.getConnection().serverCommands().flushAll();
	}

	@Test
	void contextLoads() {
	}

	@Test
	void healthEndpointReportsAllDependenciesUp() throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient
			.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/actuator/health"))
				.GET()
				.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).contains("\"status\":\"UP\"")
			.contains("\"db\"")
			.contains("\"redis\"")
			.contains("\"rabbit\"")
			.doesNotContain("\"details\"");
	}

	// The Accept header Prometheus 3.16 sends, verbatim. Prometheus 3.0.1 repeated a
	// parameter in it, which Spring Framework 7.1 rejects, so every scrape got a 406
	// and the dashboards went blank without anything failing. A plain GET would
	// still have passed.
	@Test
	void prometheusCanScrape() throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient.send(HttpRequest
			.newBuilder(URI.create("http://localhost:" + managementPort + "/actuator/prometheus"))
			.header("Accept", "application/openmetrics-text;version=1.0.0;escaping=allow-utf-8;q=0.6,"
					+ "application/openmetrics-text;version=0.0.1;q=0.5,"
					+ "text/plain;version=1.0.0;escaping=allow-utf-8;q=0.4,text/plain;version=0.0.4;q=0.3,*/*;q=0.2")
			.GET()
			.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).contains("tracking_partitions_months_ready");
	}

	@Test
	void infoEndpointReportsTheBuild() throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient
			.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/actuator/info"))
				.GET()
				.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).contains("\"artifact\":\"waybill-backend\"")
			.contains("\"version\":\"0.0.1-SNAPSHOT\"")
			.contains("\"commit\":\"unknown\"");
	}

	@Test
	void actuatorIsNotOpenOnThePublicPort() throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient.send(
				HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health")).GET().build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(401);
	}

	@Test
	void meEndpointRejectsRequestsWithNoToken() throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient.send(
				HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me")).GET().build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(401);
		assertThat(response.headers().firstValue("WWW-Authenticate").orElse("")).startsWith("Bearer");
		assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
		assertThat(response.body()).contains("\"status\":401").contains("\"title\":\"Unauthorized\"");
	}

	@Test
	void protectedResourceMetadataNamesKeycloakAsTheAuthorizationServer() throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient.send(
				HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/.well-known/oauth-protected-resource"))
					.GET()
					.build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).contains("\"authorization_servers\":[\"" + issuerUri() + "\"]")
			.contains("\"tls_client_certificate_bound_access_tokens\":false");
	}

	// other-client is a real client in the same realm, but its tokens aren't
	// minted for this API (no awb-backend aud).
	@Test
	void meEndpointRejectsATokenMintedForAnotherClient() throws IOException, InterruptedException {
		String token = fetchAccessToken("other-client", "other-client-dev-secret");

		HttpResponse<String> response = httpClient
			.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me"))
				.header("Authorization", "Bearer " + token)
				.GET()
				.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(401);
		assertThat(response.headers().firstValue("WWW-Authenticate").orElse("")).contains("error=\"invalid_token\"");
		assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
	}

	// The realm gives tracking:write to the dev integrator alone. ScanEventsTests covers
	// the endpoint itself with mock tokens; this is about which real tokens get in.
	@Test
	void onlyTheIntegratorClientCanSendScans() throws IOException, InterruptedException {
		String integrator = fetchAccessToken("awb-integrator-dev", "awb-integrator-dev-secret");
		assertThat(sendScan(HttpRequest.newBuilder(URI.create("http://localhost:" + port + SCANS))
			.header("Authorization", "Bearer " + integrator)).statusCode()).isEqualTo(202);

		HttpResponse<String> backend = sendScan(HttpRequest.newBuilder(URI.create("http://localhost:" + port + SCANS))
			.header("Authorization", "Bearer " + fetchAccessToken()));
		assertThat(backend.statusCode()).isEqualTo(403);
		assertThat(backend.headers().firstValue("WWW-Authenticate").orElse("")).contains("insufficient_scope");
	}

	// A signed-in person, past CSRF, still has no scope to write with.
	@Test
	void browserSessionCannotSendScans() throws IOException, InterruptedException {
		Map<String, String> cookies = logIn();

		HttpRequest.Builder request = behindProxy(SCANS).header("X-XSRF-TOKEN", cookies.get("XSRF-TOKEN"))
			.header("Cookie",
					cookies.entrySet()
						.stream()
						.map(cookie -> cookie.getKey() + "=" + cookie.getValue())
						.collect(Collectors.joining("; ")));
		HttpResponse<String> response = sendScan(request);

		assertThat(response.statusCode()).isEqualTo(403);
		assertThat(response.body()).contains("Access to this resource is denied.");
		// A CSRF rejection looks the same. The same cookies and header log out, so the
		// token was good and the 403 was the missing scope.
		HttpResponse<String> logout = sendWithCookies(cookies,
				behindProxy("/logout").header("X-XSRF-TOKEN", cookies.get("XSRF-TOKEN"))
					.POST(HttpRequest.BodyPublishers.noBody()));
		assertThat(logout.statusCode()).isEqualTo(302);
	}

	private HttpResponse<String> sendScan(HttpRequest.Builder request) throws IOException, InterruptedException {
		// A number nothing else uses (ZY isn't seeded), and a recent time: the test
		// database only has partitions from this month on.
		String body = """
				{"events":[{"eventId":"kc-1","number":"ZY000000178RO","type":"ANNOUNCED_ELECTRONICALLY",\
				"occurredAt":"%s"}]}""".formatted(Instant.now().minusSeconds(60).atOffset(ZoneOffset.ofHours(2)));
		return httpClient.send(request.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build(), HttpResponse.BodyHandlers.ofString());
	}

	@Test
	void meEndpointAcceptsAValidTokenFromKeycloak() throws IOException, InterruptedException {
		String token = fetchAccessToken();

		HttpResponse<String> response = httpClient
			.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me"))
				.header("Authorization", "Bearer " + token)
				.GET()
				.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).contains("\"subject\"");
	}

	// No handler of ours for this one, it comes from ResponseEntityExceptionHandler.
	@Test
	void unmappedRouteReturnsAProblemDetail404() throws IOException, InterruptedException {
		String token = fetchAccessToken();

		HttpResponse<String> response = httpClient
			.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/does-not-exist"))
				.header("Authorization", "Bearer " + token)
				.GET()
				.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
		// Our uniform body, not Spring's "No static resource ..."
		// (GlobalExceptionHandler).
		assertThat(response.body()).contains("\"status\":404").contains("Nothing was found at this address.");
	}

	@Test
	void unknownApiGroupIsA404NotA500() throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient.send(behindProxy("/docs/openapi/nothing-here").GET().build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(response.body()).contains("Nothing was found at this address.");
	}

	// /api/v1/me only maps GET. Also from ResponseEntityExceptionHandler.
	@Test
	void wrongHttpMethodReturnsAProblemDetail405() throws IOException, InterruptedException {
		String token = fetchAccessToken();

		HttpResponse<String> response = httpClient
			.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me"))
				.header("Authorization", "Bearer " + token)
				.POST(HttpRequest.BodyPublishers.noBody())
				.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(405);
		assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
		assertThat(response.body()).contains("\"status\":405");
	}

	// A real user's token works the same as the service account's above, the app
	// doesn't care which grant produced it. The user is seeded in
	// realm-awb-dev.json rather than signed up through the register form.
	@Test
	void meEndpointAcceptsAValidTokenForARealUser() throws IOException, InterruptedException {
		String token = fetchUserAccessToken("test-user@example.com", "test-user-dev-password");

		HttpResponse<String> response = httpClient
			.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me"))
				.header("Authorization", "Bearer " + token)
				.GET()
				.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).contains("\"subject\"");
	}

	@Test
	void exceedingRateLimitReturns429() throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me"))
			.GET()
			.build();

		// 25 requests from one IP (always localhost here) is past the dev limit
		// of 20/10s in application.yml.
		HttpResponse<String> last = null;
		for (int i = 0; i < 25; i++) {
			last = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
		}

		assertThat(last.statusCode()).isEqualTo(429);
		assertThat(last.headers().firstValue("Retry-After")).isPresent();
		assertThat(last.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
		assertThat(last.body()).contains("\"status\":429").contains("\"title\":\"Too Many Requests\"");
	}

	// A client-credentials token is limited per client, not per address.
	@Test
	void integratorIsLimitedPerClient() throws IOException, InterruptedException {
		String token = fetchAccessToken();
		HttpResponse<String> last = null;
		for (int i = 0; i < 25; i++) {
			last = httpClient.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me"))
				.header("Authorization", "Bearer " + token)
				.GET()
				.build(), HttpResponse.BodyHandlers.ofString());
		}

		assertThat(last.statusCode()).isEqualTo(429);
		assertThat(redisConnectionFactory.getConnection()
			.keyCommands()
			.exists("ratelimit:integrator:awb-backend".getBytes())).isTrue();
	}

	// One Swagger UI load is about 11 requests, so docs get their own, looser bucket.
	@Test
	void docsAreNotHeldToTheApiLimit() throws IOException, InterruptedException {
		HttpResponse<String> last = null;
		for (int i = 0; i < 40; i++) {
			last = httpClient.send(behindProxy("/docs/openapi/swagger-config").GET().build(),
					HttpResponse.BodyHandlers.ofString());
		}

		assertThat(last.statusCode()).isEqualTo(200);
	}

	// Tomcat trusts loopback as a proxy, so with the forwarded strategy on,
	// the limit follows X-Forwarded-For rather than the socket address.
	@Test
	void rateLimitKeysOnTheForwardedClientAddress() throws IOException, InterruptedException {
		HttpResponse<String> last = null;
		for (int i = 0; i < 25; i++) {
			last = httpClient.send(meRequestFrom("203.0.113.7"), HttpResponse.BodyHandlers.ofString());
		}
		assertThat(last.statusCode()).isEqualTo(429);

		HttpResponse<String> other = httpClient.send(meRequestFrom("203.0.113.8"),
				HttpResponse.BodyHandlers.ofString());
		assertThat(other.statusCode()).isEqualTo(401);
	}

	// Behind the proxy, the RFC 9728 resource uses the forwarded host and scheme.
	@Test
	void protectedResourceMetadataUsesTheForwardedHost() throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient.send(
				HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/.well-known/oauth-protected-resource"))
					.header("X-Forwarded-Host", "awb.example")
					.header("X-Forwarded-Proto", "https")
					.GET()
					.build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).contains("\"resource\":\"https://awb.example");
	}

	// The SPA's language reaches Keycloak; anything but ro or en doesn't.
	@Test
	void loginRedirectCarriesTheChosenLanguage() throws IOException, InterruptedException {
		String english = location(
				sendWithCookies(new LinkedHashMap<>(), behindProxy("/oauth2/authorization/keycloak?lang=en").GET()));
		assertThat(english).contains("ui_locales=en").contains("code_challenge_method=S256");

		String unknown = location(
				sendWithCookies(new LinkedHashMap<>(), behindProxy("/oauth2/authorization/keycloak?lang=xx").GET()));
		assertThat(unknown).doesNotContain("ui_locales").contains("code_challenge_method=S256");
	}

	// The whole BFF flow without a browser: redirect to Keycloak, its login form,
	// the callback, the session cookie, CSRF on logout, and RP-initiated logout.
	@Test
	void browserLoginSessionAndLogout() throws IOException, InterruptedException {
		Map<String, String> cookies = logIn();
		String session = cookies.get("SESSION");

		HttpResponse<String> me = sendWithCookies(cookies, behindProxy("/api/v1/me").GET());
		assertThat(me.statusCode()).isEqualTo(200);
		assertThat(me.body()).contains("\"issuer\":\"" + issuerUri() + "\"")
			.contains("\"email\":\"test-user@example.com\"");

		HttpResponse<String> noCsrf = sendWithCookies(cookies,
				behindProxy("/logout").POST(HttpRequest.BodyPublishers.noBody()));
		assertThat(noCsrf.statusCode()).isEqualTo(403);
		assertThat(noCsrf.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");

		String csrfToken = cookies.get("XSRF-TOKEN");
		assertThat(csrfToken).isNotNull();
		HttpResponse<String> logout = sendWithCookies(cookies,
				behindProxy("/logout").header("X-XSRF-TOKEN", csrfToken).POST(HttpRequest.BodyPublishers.noBody()));
		assertThat(logout.statusCode()).isEqualTo(302);
		// Logout has to end Keycloak's session too, not just ours.
		assertThat(location(logout)).startsWith(issuerUri() + "/protocol/openid-connect/logout?")
			.contains("id_token_hint=")
			.contains("post_logout_redirect_uri=http://localhost/");

		HttpResponse<String> afterLogout = httpClient.send(
				behindProxy("/api/v1/me").header("Cookie", "SESSION=" + session).GET().build(),
				HttpResponse.BodyHandlers.ofString());
		assertThat(afterLogout.statusCode()).isEqualTo(401);
	}

	// Keycloak ends the session (an admin signing the user out here), calls the app
	// back, and the app deletes the session it had linked to Keycloak's sid.
	@Test
	void backChannelLogoutEndsTheSession() throws IOException, InterruptedException {
		String adminToken = fetchAdminToken();
		pointBackChannelLogoutAtThisApp(adminToken);
		// One refresh first, so this also proves the mapping survives it.
		setWebClientAttribute(adminToken, "access.token.lifespan", "5");
		try {
			Map<String, String> cookies = logIn();
			HttpResponse<String> me = sendWithCookies(cookies, behindProxy("/api/v1/me").GET());
			assertThat(me.statusCode()).isEqualTo(200);
			assertThat(me.body()).contains("\"sid\"");
			assertThat(redisConnectionFactory.getConnection().keyCommands().keys("oidc-session:*".getBytes()))
				.hasSize(1);

			HttpResponse<String> signedOut = httpClient
				.send(adminRequest(adminToken, "/users/" + testUserId(adminToken) + "/logout")
					.POST(HttpRequest.BodyPublishers.noBody())
					.build(), HttpResponse.BodyHandlers.ofString());
			assertThat(signedOut.statusCode()).isEqualTo(204);

			// Checked before the next request, which would refresh and end the
			// session on its own.
			assertThat(redisConnectionFactory.getConnection().keyCommands().keys("spring:session:*".getBytes()))
				.isEmpty();
			assertThat(redisConnectionFactory.getConnection().keyCommands().keys("oidc-session:*".getBytes()))
				.isEmpty();
			HttpResponse<String> afterLogout = httpClient.send(
					behindProxy("/api/v1/me").header("Cookie", "SESSION=" + cookies.get("SESSION")).GET().build(),
					HttpResponse.BodyHandlers.ofString());
			assertThat(afterLogout.statusCode()).isEqualTo(401);
		}
		finally {
			setWebClientAttribute(adminToken, "access.token.lifespan", "600");
		}
	}

	// Tokens shorter than Spring's 60s clock skew count as expiring, so every request
	// refreshes. The new ID token replaces the old one in the session.
	@Test
	void browserRequestsRefreshTheTokens() throws IOException, InterruptedException {
		String adminToken = fetchAdminToken();
		setWebClientAttribute(adminToken, "access.token.lifespan", "5");
		try {
			Map<String, String> cookies = logIn();
			HttpResponse<String> first = sendWithCookies(cookies, behindProxy("/api/v1/me").GET());
			Thread.sleep(1100);
			HttpResponse<String> second = sendWithCookies(cookies, behindProxy("/api/v1/me").GET());

			assertThat(first.statusCode()).isEqualTo(200);
			assertThat(second.statusCode()).isEqualTo(200);
			assertThat(issuedAt(second)).isNotEqualTo(issuedAt(first));
		}
		finally {
			setWebClientAttribute(adminToken, "access.token.lifespan", "600");
		}
	}

	// The safety net under back-channel logout: with no callback, the next refresh
	// finds Keycloak's session gone and ends ours.
	@Test
	void refreshEndsASessionKeycloakNoLongerHas() throws IOException, InterruptedException {
		String adminToken = fetchAdminToken();
		setWebClientAttribute(adminToken, "backchannel.logout.url", "");
		setWebClientAttribute(adminToken, "access.token.lifespan", "5");
		try {
			Map<String, String> cookies = logIn();
			assertThat(sendWithCookies(cookies, behindProxy("/api/v1/me").GET()).statusCode()).isEqualTo(200);

			HttpResponse<String> signedOut = httpClient
				.send(adminRequest(adminToken, "/users/" + testUserId(adminToken) + "/logout")
					.POST(HttpRequest.BodyPublishers.noBody())
					.build(), HttpResponse.BodyHandlers.ofString());
			assertThat(signedOut.statusCode()).isEqualTo(204);

			HttpResponse<String> afterLogout = sendWithCookies(cookies, behindProxy("/api/v1/me").GET());
			assertThat(afterLogout.statusCode()).isEqualTo(401);
			assertThat(afterLogout.headers().firstValue("Content-Type").orElse(""))
				.contains("application/problem+json");
			assertThat(redisConnectionFactory.getConnection().keyCommands().keys("spring:session:*".getBytes()))
				.isEmpty();
		}
		finally {
			setWebClientAttribute(adminToken, "access.token.lifespan", "600");
		}
	}

	// Only a logout token signed by Keycloak ends anything.
	@Test
	void backChannelLogoutRejectsAForgedToken() throws IOException, InterruptedException {
		Map<String, String> cookies = logIn();

		HttpResponse<String> forged = httpClient.send(
				HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/logout/connect/back-channel/keycloak"))
					.header("Content-Type", "application/x-www-form-urlencoded")
					.POST(HttpRequest.BodyPublishers.ofString("logout_token=not.a.jwt"))
					.build(),
				HttpResponse.BodyHandlers.ofString());
		assertThat(forged.statusCode()).isEqualTo(400);

		HttpResponse<String> me = sendWithCookies(cookies, behindProxy("/api/v1/me").GET());
		assertThat(me.statusCode()).isEqualTo(200);
	}

	// Keycloak in the test can't reach the realm's app:8080, so the client is pointed
	// at this run's port.
	private void pointBackChannelLogoutAtThisApp(String adminToken) throws IOException, InterruptedException {
		org.testcontainers.Testcontainers.exposeHostPorts(port);
		setWebClientAttribute(adminToken, "backchannel.logout.url",
				"http://host.testcontainers.internal:%d/logout/connect/back-channel/keycloak".formatted(port));
	}

	// Partial update, Keycloak keeps the attributes left out.
	private void setWebClientAttribute(String adminToken, String name, String value)
			throws IOException, InterruptedException {
		HttpResponse<String> clients = httpClient.send(
				adminRequest(adminToken, "/clients?clientId=awb-web").GET().build(),
				HttpResponse.BodyHandlers.ofString());
		String update = """
				{"attributes": {"%s": "%s"}}""".formatted(name, value);
		HttpResponse<String> updated = httpClient.send(adminRequest(adminToken, "/clients/" + firstId(clients.body()))
			.header("Content-Type", "application/json")
			.PUT(HttpRequest.BodyPublishers.ofString(update))
			.build(), HttpResponse.BodyHandlers.ofString());
		assertThat(updated.statusCode()).isEqualTo(204);
	}

	private static String issuedAt(HttpResponse<String> me) {
		Matcher matcher = Pattern.compile("\"iat\":\"?([^\",}]+)").matcher(me.body());
		assertThat(matcher.find()).isTrue();
		return matcher.group(1);
	}

	private String testUserId(String adminToken) throws IOException, InterruptedException {
		HttpResponse<String> users = httpClient.send(
				adminRequest(adminToken, "/users?exact=true&email=test-user@example.com").GET().build(),
				HttpResponse.BodyHandlers.ofString());
		return firstId(users.body());
	}

	private HttpRequest.Builder adminRequest(String adminToken, String path) {
		String adminBase = "http://%s:%d/auth/admin/realms/%s".formatted(keycloak.getHost(),
				keycloak.getMappedPort(8080), REALM);
		return HttpRequest.newBuilder(URI.create(adminBase + path)).header("Authorization", "Bearer " + adminToken);
	}

	private static String firstId(String json) {
		Matcher matcher = Pattern.compile("\"id\":\"([^\"]+)\"").matcher(json);
		assertThat(matcher.find()).isTrue();
		return matcher.group(1);
	}

	private String fetchAdminToken() throws IOException, InterruptedException {
		String body = "grant_type=password&client_id=admin-cli&username=admin&password=" + ADMIN_PASSWORD;
		String tokenUri = "http://%s:%d/auth/realms/master/protocol/openid-connect/token".formatted(keycloak.getHost(),
				keycloak.getMappedPort(8080));

		HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder(URI.create(tokenUri))
			.header("Content-Type", "application/x-www-form-urlencoded")
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);
		Matcher matcher = Pattern.compile("\"access_token\":\"([^\"]+)\"").matcher(response.body());
		assertThat(matcher.find()).isTrue();
		return matcher.group(1);
	}

	// The access and refresh tokens live in the Redis session, so every replica
	// sees them. Boot's default keeps them in one replica's memory.
	@Test
	void loginKeepsTheTokensInTheSession() throws IOException, InterruptedException {
		Map<String, String> cookies = logIn();

		String sessionId = new String(Base64.getDecoder().decode(cookies.get("SESSION")), StandardCharsets.UTF_8);
		Session session = sessions.findById(sessionId);
		assertThat(session).isNotNull();
		assertThat(session.getAttributeNames()).contains(
				"org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository.AUTHORIZED_CLIENTS");
	}

	@Test
	void apiReferenceIsPublic() throws IOException, InterruptedException {
		HttpResponse<String> docs = httpClient.send(behindProxy("/docs/openapi/internal").GET().build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(docs.statusCode()).isEqualTo(200);
		assertThat(docs.body()).contains("\"title\":\"AWB API\"")
			.contains("\"/api/v1/me\"")
			.contains("\"client-credentials\"")
			.contains("/protocol/openid-connect/token");
	}

	// A browser with a login session goes through the browser chain, which
	// authenticates everything else.
	@Test
	void apiReferenceIsPublicWithASessionCookieToo() throws IOException, InterruptedException {
		HttpResponse<String> ui = httpClient.send(
				behindProxy("/docs/swagger-ui/index.html").header("Cookie", "SESSION=stale").GET().build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(ui.statusCode()).isEqualTo(200);
	}

	@Test
	void docsRedirectsToTheUi() throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient.send(behindProxy("/docs").GET().build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(302);
		assertThat(location(response)).isEqualTo("/docs/swagger-ui.html");
	}

	// Lands next to the SPA, not on Spring's default /login page.
	@Test
	void failedLoginRedirectsToTheApp() throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient.send(
				behindProxy("/login/oauth2/code/keycloak?state=forged&code=forged").GET().build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(302);
		// Relative since Boot 4.2 (Tomcat's use-relative-redirects); the browser
		// resolves it against the public URL it is on.
		assertThat(location(response)).isEqualTo("/?login_error");
	}

	// No session for anonymous traffic, with or without a stale cookie.
	@Test
	void anonymousRequestsCreateNoSession() throws IOException, InterruptedException {
		httpClient.send(behindProxy("/api/v1/me").GET().build(), HttpResponse.BodyHandlers.ofString());
		HttpResponse<String> staleCookie = httpClient.send(
				behindProxy("/api/v1/me").header("Cookie", "SESSION=bm90LWEtc2Vzc2lvbg").GET().build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(staleCookie.statusCode()).isEqualTo(401);
		assertThat(redisConnectionFactory.getConnection().keyCommands().keys("spring:session:*".getBytes())).isEmpty();
	}

	// The browser login, up to the session cookie. The forwarded headers make the app
	// see http://localhost, the only redirect URI the realm allows.
	private Map<String, String> logIn() throws IOException, InterruptedException {
		Map<String, String> cookies = new LinkedHashMap<>();

		HttpResponse<String> start = sendWithCookies(cookies, behindProxy("/oauth2/authorization/keycloak").GET());
		assertThat(start.statusCode()).isEqualTo(302);
		String authorize = location(start);
		assertThat(authorize).startsWith(issuerUri() + "/protocol/openid-connect/auth")
			.contains("client_id=awb-web")
			.contains("code_challenge_method=S256");

		HttpResponse<String> loginPage = sendWithCookies(cookies, HttpRequest.newBuilder(URI.create(authorize)).GET());
		Matcher action = Pattern.compile("<form[^>]*action=\"([^\"]+)\"").matcher(loginPage.body());
		assertThat(action.find()).isTrue();
		String form = "username=" + URLEncoder.encode("test-user@example.com", StandardCharsets.UTF_8) + "&password="
				+ URLEncoder.encode("test-user-dev-password", StandardCharsets.UTF_8);
		HttpResponse<String> loggedIn = sendWithCookies(cookies,
				HttpRequest.newBuilder(URI.create(action.group(1).replace("&amp;", "&")))
					.header("Content-Type", "application/x-www-form-urlencoded")
					.POST(HttpRequest.BodyPublishers.ofString(form)));
		assertThat(loggedIn.statusCode()).isEqualTo(302);
		String callback = location(loggedIn);
		assertThat(callback).startsWith("http://localhost/login/oauth2/code/keycloak?");

		HttpResponse<String> landed = sendWithCookies(cookies,
				behindProxy(callback.substring("http://localhost".length())).GET());
		assertThat(landed.statusCode()).isEqualTo(302);
		assertThat(location(landed)).isEqualTo("/");
		assertThat(cookies).containsKey("SESSION");
		return cookies;
	}

	private HttpRequest.Builder behindProxy(String path) {
		return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("X-Forwarded-Host", "localhost")
			.header("X-Forwarded-Port", "80")
			.header("X-Forwarded-Proto", "http");
	}

	private static String location(HttpResponse<?> response) {
		return response.headers().firstValue("Location").orElseThrow();
	}

	// Not java.net.CookieManager: it sends Keycloak's cookies back in RFC 2965 form
	// ($Path, $Domain), which Keycloak rejects. Name=value pairs are all we need.
	private HttpResponse<String> sendWithCookies(Map<String, String> cookies, HttpRequest.Builder request)
			throws IOException, InterruptedException {
		if (!cookies.isEmpty()) {
			request.header("Cookie",
					cookies.entrySet()
						.stream()
						.map(cookie -> cookie.getKey() + "=" + cookie.getValue())
						.collect(Collectors.joining("; ")));
		}
		HttpResponse<String> response = httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
		for (String setCookie : response.headers().allValues("Set-Cookie")) {
			String[] pair = setCookie.split(";", 2)[0].split("=", 2);
			if (setCookie.contains("Max-Age=0")) {
				cookies.remove(pair[0]);
			}
			else {
				cookies.put(pair[0], pair[1]);
			}
		}
		return response;
	}

	private HttpRequest meRequestFrom(String forwardedFor) {
		return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me"))
			.header("X-Forwarded-For", forwardedFor)
			.GET()
			.build();
	}

	// Fetched from the same host:port as issuer-uri, so the token's iss matches.
	private String fetchAccessToken() throws IOException, InterruptedException {
		return fetchAccessToken(CLIENT_ID, CLIENT_SECRET);
	}

	private String fetchAccessToken(String clientId, String clientSecret) throws IOException, InterruptedException {
		String body = "grant_type=client_credentials&client_id=%s&client_secret=%s".formatted(clientId, clientSecret);

		HttpResponse<String> response = httpClient
			.send(HttpRequest.newBuilder(URI.create(issuerUri() + "/protocol/openid-connect/token"))
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(body))
				.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);

		Matcher matcher = Pattern.compile("\"access_token\":\"([^\"]+)\"").matcher(response.body());
		assertThat(matcher.find()).isTrue();
		return matcher.group(1);
	}

	// Password grant (ROPC), enabled on awb-backend only so tests can get a user
	// token without a browser. Real logins never use it, see docs/architecture.md.
	private String fetchUserAccessToken(String username, String password) throws IOException, InterruptedException {
		String body = "grant_type=password&client_id=%s&client_secret=%s&username=%s&password=%s".formatted(CLIENT_ID,
				CLIENT_SECRET, username, password);

		HttpResponse<String> response = httpClient
			.send(HttpRequest.newBuilder(URI.create(issuerUri() + "/protocol/openid-connect/token"))
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(body))
				.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);

		Matcher matcher = Pattern.compile("\"access_token\":\"([^\"]+)\"").matcher(response.body());
		assertThat(matcher.find()).isTrue();
		return matcher.group(1);
	}

}
