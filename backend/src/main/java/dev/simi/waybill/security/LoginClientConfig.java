package dev.simi.waybill.security;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientProperties;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientPropertiesMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.RefreshTokenOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.endpoint.RestClientRefreshTokenTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistration.ClientSettings;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.web.client.RestClient;

// The login client has no issuer-uri, because the app can't reach Keycloak's
// public URL to run discovery. This puts back the iss check and the end-session
// endpoint discovery would have given us, and turns on PKCE.
@Configuration
@EnableConfigurationProperties(OAuth2ClientProperties.class)
class LoginClientConfig {

	@Bean
	ClientRegistrationRepository clientRegistrationRepository(OAuth2ClientProperties properties,
			@Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}") String issuerUri,
			@Value("${app.login.end-session-uri}") String endSessionUri) {
		List<ClientRegistration> registrations = new OAuth2ClientPropertiesMapper(properties).asClientRegistrations()
			.values()
			.stream()
			.map(registration -> ClientRegistration.withClientRegistration(registration)
				.issuerUri(issuerUri)
				.providerConfigurationMetadata(Map.of("end_session_endpoint", endSessionUri))
				// Spring only adds PKCE on its own for public clients.
				.clientSettings(ClientSettings.builder().requireProofKey(true).build())
				.build())
			.toList();
		return new InMemoryClientRegistrationRepository(registrations);
	}

	// Boot's default keeps the tokens in one replica's memory, keyed by user and
	// never evicted. In the Redis session they follow the browser to any replica
	// and go away with the session.
	@Bean
	OAuth2AuthorizedClientRepository authorizedClientRepository() {
		return new HttpSessionOAuth2AuthorizedClientRepository();
	}

	// Refresh only, used by TokenRefreshFilter. The event publisher is what lets
	// Spring swap in the refreshed ID token, so the session's OidcUser stays current.
	@Bean
	OAuth2AuthorizedClientManager authorizedClientManager(ClientRegistrationRepository clientRegistrations,
			OAuth2AuthorizedClientRepository authorizedClients, ApplicationEventPublisher events) {
		RefreshTokenOAuth2AuthorizedClientProvider refresh = new RefreshTokenOAuth2AuthorizedClientProvider();
		refresh.setAccessTokenResponseClient(refreshTokenClient());
		refresh.setApplicationEventPublisher(events);
		DefaultOAuth2AuthorizedClientManager manager = new DefaultOAuth2AuthorizedClientManager(clientRegistrations,
				authorizedClients);
		manager.setAuthorizedClientProvider(refresh);
		return manager;
	}

	// Spring's default client has no timeouts, so a hung Keycloak would hang the
	// user's request with it. Converters and error handler are Spring's defaults.
	private static RestClientRefreshTokenTokenResponseClient refreshTokenClient() {
		JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(
				HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
		requestFactory.setReadTimeout(Duration.ofSeconds(3));
		RestClient restClient = RestClient.builder()
			.requestFactory(requestFactory)
			.configureMessageConverters(converters -> {
				converters.addCustomConverter(new FormHttpMessageConverter());
				converters.addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter());
			})
			.defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
			.build();
		RestClientRefreshTokenTokenResponseClient client = new RestClientRefreshTokenTokenResponseClient();
		client.setRestClient(restClient);
		return client;
	}

}
