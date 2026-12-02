package dev.simi.waybill.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

// The production realm template is a second copy of the dev realm. Everything
// that isn't meant to differ is compared here, so a setting changed in one file
// and not the other fails the build instead of reaching staging unnoticed.
class RealmFilesTest {

	private static final Path DEV = Path.of("..", "keycloak", "realm-awb-dev.json");

	private static final Path PROD = Path.of("..", "keycloak", "realm-awb.json");

	private final JsonMapper json = JsonMapper.builder().build();

	@Test
	void prodMatchesDevOutsideClientsUsersAndMail() throws IOException {
		ObjectNode dev = read(DEV);
		ObjectNode prod = read(PROD);
		for (String differs : List.of("realm", "users", "clients", "smtpServer")) {
			dev.remove(differs);
			prod.remove(differs);
		}
		assertThat(prod).isEqualTo(dev);
	}

	@Test
	void prodHasOnlyTheWebAndBackendClientsAndNoUsers() throws IOException {
		ObjectNode prod = read(PROD);
		assertThat(prod.has("users")).isFalse();
		assertThat(prod.get("clients").valueStream().map((client) -> client.get("clientId").asString()))
			.containsExactlyInAnyOrder("awb-web", "awb-backend");
	}

	@Test
	void prodWebClientDiffersFromDevOnlyInSecretAndUrls() throws IOException {
		ObjectNode dev = client(read(DEV), "awb-web");
		ObjectNode prod = client(read(PROD), "awb-web");
		assertThat(prod.get("secret").asString()).isEqualTo("$(env:KEYCLOAK_WEB_CLIENT_SECRET)");
		assertThat(prod.get("redirectUris").get(0).asString()).startsWith("$(env:PUBLIC_URL)/");
		for (ObjectNode client : List.of(dev, prod)) {
			client.remove(List.of("secret", "redirectUris"));
			((ObjectNode) client.get("attributes"))
				.remove(List.of("post.logout.redirect.uris", "backchannel.logout.url"));
		}
		assertThat(prod).isEqualTo(dev);
	}

	// Only the audience target: no secret, no way to get a token for it (audit S5).
	@Test
	void prodBackendClientHasNoGrants() throws IOException {
		ObjectNode backend = client(read(PROD), "awb-backend");
		assertThat(backend.has("secret")).isFalse();
		assertThat(backend.get("standardFlowEnabled").asBoolean()).isFalse();
		assertThat(backend.get("directAccessGrantsEnabled").asBoolean()).isFalse();
		assertThat(backend.get("serviceAccountsEnabled").asBoolean()).isFalse();
		assertThat(backend.get("protocolMappers")).isEqualTo(client(read(DEV), "awb-backend").get("protocolMappers"));
	}

	// Every secret comes from the environment at apply time (audit S6).
	@Test
	void prodCommitsNoSecrets() throws IOException {
		ObjectNode prod = read(PROD);
		List<String> values = new ArrayList<>();
		values.add(client(prod, "awb-web").get("secret").asString());
		values.add(prod.get("smtpServer").get("password").asString());
		assertThat(values).allMatch((value) -> value.startsWith("$(env:"));
		assertThat(Files.readString(PROD)).doesNotContain("dev-secret", "dev-password", "awb-dev");
	}

	private ObjectNode read(Path file) throws IOException {
		return (ObjectNode) json.readTree(Files.readString(file));
	}

	private static ObjectNode client(ObjectNode realm, String clientId) {
		return (ObjectNode) realm.get("clients")
			.valueStream()
			.filter((client) -> client.get("clientId").asString().equals(clientId))
			.findFirst()
			.orElseThrow()
			.deepCopy();
	}

}
