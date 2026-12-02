package dev.simi.waybill.openapi;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.OAuthFlow;
import io.swagger.v3.oas.models.security.OAuthFlows;
import io.swagger.v3.oas.models.security.Scopes;
import io.swagger.v3.oas.models.security.SecurityScheme;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * What springdoc can't infer: the API's description and how a caller authenticates.
 * Operations name the scheme they need; one that names none is public.
 */
@Configuration
class OpenApiConfig implements WebMvcConfigurer {

	@Bean
	OpenAPI openApi(@Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}") String issuerUri) {
		return new OpenAPI().info(new Info().title("AWB API").version("v1").description("""
				Track and Trace and the rest of AWB. Within v1 changes are only additive: new endpoints \
				and new optional fields. Errors are application/problem+json (RFC 9457). Requests are \
				rate limited; a 429 carries Retry-After."""))
			.components(new Components()
				.addSecuritySchemes(SecuritySchemes.BEARER,
						new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT"))
				.addSecuritySchemes(SecuritySchemes.CLIENT_CREDENTIALS,
						new SecurityScheme().type(SecurityScheme.Type.OAUTH2)
							.flows(new OAuthFlows().clientCredentials(
									new OAuthFlow().tokenUrl(issuerUri + "/protocol/openid-connect/token")
										.scopes(new Scopes().addString("tracking:write", "Send scans"))))));
	}

	@Override
	public void addViewControllers(ViewControllerRegistry registry) {
		registry.addRedirectViewController("/docs", "/docs/swagger-ui.html");
	}

}
