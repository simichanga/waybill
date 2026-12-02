package dev.simi.waybill.security;

import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

// The SPA links to /oauth2/authorization/keycloak?lang=ro|en. This hands the
// language to Keycloak as ui_locales, so its pages open in the one the visitor
// already picked. Anything else is dropped and Keycloak goes by the browser.
class UiLocalesAuthorizationRequestResolver implements OAuth2AuthorizationRequestResolver {

	private static final Set<String> LANGUAGES = Set.of("ro", "en");

	private final OAuth2AuthorizationRequestResolver delegate;

	UiLocalesAuthorizationRequestResolver(ClientRegistrationRepository clientRegistrations) {
		this.delegate = new DefaultOAuth2AuthorizationRequestResolver(clientRegistrations,
				OAuth2AuthorizationRequestRedirectFilter.DEFAULT_AUTHORIZATION_REQUEST_BASE_URI);
	}

	@Override
	public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
		return withLanguage(request, this.delegate.resolve(request));
	}

	@Override
	public OAuth2AuthorizationRequest resolve(HttpServletRequest request, String clientRegistrationId) {
		return withLanguage(request, this.delegate.resolve(request, clientRegistrationId));
	}

	private static OAuth2AuthorizationRequest withLanguage(HttpServletRequest request,
			OAuth2AuthorizationRequest authorization) {
		String lang = request.getParameter("lang");
		if (authorization == null || lang == null || !LANGUAGES.contains(lang)) {
			return authorization;
		}
		// from() keeps the parameters, PKCE too, and build() redoes the URI.
		return OAuth2AuthorizationRequest.from(authorization)
			.additionalParameters(parameters -> parameters.put("ui_locales", lang))
			.build();
	}

}
