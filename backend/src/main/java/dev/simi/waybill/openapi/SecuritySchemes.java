package dev.simi.waybill.openapi;

/** The security scheme names an operation can require in the OpenAPI document. */
public final class SecuritySchemes {

	/** A bearer token (JWT from Keycloak), however it was obtained. */
	public static final String BEARER = "bearer";

	/** How integrators get a token: client credentials against Keycloak. */
	public static final String CLIENT_CREDENTIALS = "client-credentials";

	private SecuritySchemes() {
	}

}
