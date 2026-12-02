package dev.simi.waybill.security;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.ContainerLaunchException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// keycloak-config-cli applying the production realm template to a real Keycloak,
// the way a deploy does. RealmFilesTest covers what the file says; this covers what
// Keycloak ends up with, including a second apply over the first.
@Testcontainers
class ProdRealmTests {

	private static final String ADMIN_PASSWORD = "admin-test-password";

	private static final Network network = Network.newNetwork();

	@Container
	static GenericContainer<?> keycloak = new GenericContainer<>(System.getenv("KEYCLOAK_IMAGE"))
		.withCommand("start-dev")
		.withEnv("KC_HTTP_RELATIVE_PATH", "/auth")
		.withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
		.withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", ADMIN_PASSWORD)
		.withNetwork(network)
		.withNetworkAliases("keycloak")
		.withExposedPorts(8080)
		.waitingFor(Wait.forHttp("/auth/realms/master/.well-known/openid-configuration")
			.forStatusCode(200)
			.withStartupTimeout(Duration.ofSeconds(120)));

	private final HttpClient httpClient = HttpClient.newHttpClient();

	private final JsonMapper json = JsonMapper.builder().build();

	@BeforeAll
	static void applyTheTemplate() {
		apply(variables("first-secret"));
	}

	@Test
	void realmHasNoTestClientsOrUsers() throws Exception {
		String token = adminToken();
		assertThat(get("/admin/realms/awb/clients", token).valueStream().map((c) -> c.get("clientId").asString()))
			.contains("awb-web", "awb-backend")
			.doesNotContain("other-client", "awb-integrator-dev");
		assertThat(get("/admin/realms/awb/users/count", token).asInt()).isZero();
	}

	@Test
	void backendClientCannotGetTokens() throws Exception {
		JsonNode backend = client("awb-backend", adminToken());
		assertThat(backend.get("directAccessGrantsEnabled").asBoolean()).isFalse();
		assertThat(backend.get("serviceAccountsEnabled").asBoolean()).isFalse();
		assertThat(backend.get("standardFlowEnabled").asBoolean()).isFalse();
	}

	@Test
	void webClientRedirectsOnlyToThePublicUrl() throws Exception {
		JsonNode web = client("awb-web", adminToken());
		assertThat(web.get("redirectUris").valueStream().map(JsonNode::asString))
			.containsExactly("https://awb.example/login/oauth2/code/keycloak");
		assertThat(web.get("attributes").get("backchannel.logout.url").asString())
			.isEqualTo("http://app:8080/logout/connect/back-channel/keycloak");
	}

	// Integrator clients are made by hand, so a deploy must leave them alone. The
	// web secret follows the environment, which is how it gets rotated.
	@Test
	void reapplyKeepsClientsMadeByHandAndTakesTheNewSecret() throws Exception {
		String token = adminToken();
		HttpResponse<String> created = httpClient.send(HttpRequest.newBuilder(uri("/admin/realms/awb/clients"))
			.header("Authorization", "Bearer " + token)
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers
				.ofString("{\"clientId\":\"integrator-by-hand\",\"serviceAccountsEnabled\":true}"))
			.build(), HttpResponse.BodyHandlers.ofString());
		assertThat(created.statusCode()).isEqualTo(201);

		apply(variables("rotated-secret"));

		token = adminToken();
		assertThat(client("integrator-by-hand", token)).isNotNull();
		String webId = client("awb-web", token).get("id").asString();
		assertThat(get("/admin/realms/awb/clients/" + webId + "/client-secret", token).get("value").asString())
			.isEqualTo("rotated-secret");
	}

	// What the CLI is for: a setting changed by hand goes back on the next deploy,
	// even when the file and its variables are the same as last time.
	@Test
	void reapplyUndoesChangesMadeByHand() throws Exception {
		apply(variables("drift-secret"));
		String token = adminToken();
		HttpResponse<String> changed = httpClient.send(HttpRequest.newBuilder(uri("/admin/realms/awb"))
			.header("Authorization", "Bearer " + token)
			.header("Content-Type", "application/json")
			.PUT(HttpRequest.BodyPublishers.ofString("{\"passwordPolicy\":\"length(8)\"}"))
			.build(), HttpResponse.BodyHandlers.ofString());
		assertThat(changed.statusCode()).isEqualTo(204);

		apply(variables("drift-secret"));

		assertThat(get("/admin/realms/awb", adminToken()).get("passwordPolicy").asString())
			.isEqualTo("length(12) and notUsername and notEmail");
	}

	@Test
	void missingVariableFailsTheApply() {
		Map<String, String> variables = variables("any-secret");
		variables.remove("SMTP_HOST");
		assertThatThrownBy(() -> apply(variables)).isInstanceOf(ContainerLaunchException.class);
	}

	private static Map<String, String> variables(String webSecret) {
		Map<String, String> variables = new HashMap<>();
		variables.put("PUBLIC_URL", "https://awb.example");
		variables.put("KEYCLOAK_WEB_CLIENT_SECRET", webSecret);
		variables.put("SMTP_HOST", "smtp.example");
		variables.put("SMTP_PORT", "587");
		variables.put("SMTP_FROM", "no-reply@awb.example");
		variables.put("SMTP_USER", "awb");
		variables.put("SMTP_PASSWORD", "smtp-test-password");
		return variables;
	}

	// One run of the CLI. The start returns once it exits 0 and throws otherwise.
	private static void apply(Map<String, String> variables) {
		try (GenericContainer<?> cli = new GenericContainer<>(System.getenv("KEYCLOAK_CONFIG_CLI_IMAGE"))) {
			cli.withNetwork(network)
				.withEnv("KEYCLOAK_URL", "http://keycloak:8080/auth")
				.withEnv("KEYCLOAK_USER", "admin")
				.withEnv("KEYCLOAK_PASSWORD", ADMIN_PASSWORD)
				.withEnv("IMPORT_FILES_LOCATIONS", "/config/realm-awb.json")
				.withEnv("IMPORT_VARSUBSTITUTION_ENABLED", "true")
				// On by default, and then an unchanged file is skipped: changes made by
				// hand would stay. The production deploy sets the same.
				.withEnv("IMPORT_CACHE_ENABLED", "false")
				.withEnv(variables)
				.withCopyFileToContainer(MountableFile.forHostPath(Path.of("..", "keycloak", "realm-awb.json")),
						"/config/realm-awb.json")
				.withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(2)))
				.start();
		}
	}

	private String adminToken() throws IOException, InterruptedException {
		String form = "grant_type=password&client_id=admin-cli&username=admin&password="
				+ URLEncoder.encode(ADMIN_PASSWORD, StandardCharsets.UTF_8);
		HttpResponse<String> response = httpClient
			.send(HttpRequest.newBuilder(uri("/realms/master/protocol/openid-connect/token"))
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(form))
				.build(), HttpResponse.BodyHandlers.ofString());
		return json.readTree(response.body()).get("access_token").asString();
	}

	private JsonNode client(String clientId, String token) throws IOException, InterruptedException {
		JsonNode found = get("/admin/realms/awb/clients?clientId=" + clientId, token);
		assertThat(found.size()).as(clientId).isEqualTo(1);
		return found.get(0);
	}

	private JsonNode get(String path, String token) throws IOException, InterruptedException {
		HttpResponse<String> response = httpClient.send(
				HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token).GET().build(),
				HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(path).isEqualTo(200);
		return json.readTree(response.body());
	}

	private static URI uri(String path) {
		return URI.create("http://%s:%d/auth%s".formatted(keycloak.getHost(), keycloak.getMappedPort(8080), path));
	}

}
