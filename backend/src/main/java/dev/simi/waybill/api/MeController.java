package dev.simi.waybill.api;

import java.util.Map;
import java.util.Objects;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.ClaimAccessor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.simi.waybill.openapi.SecuritySchemes;

// No business logic yet, just shows the caller's claims made it through.
// Works for a bearer JWT and a login session's ID token, both are ClaimAccessors.
@RestController
@Tag(name = "Identity")
class MeController {

	@GetMapping("/api/v1/me")
	@Operation(summary = "The caller's identity and token claims, as a diagnostic")
	@SecurityRequirement(name = SecuritySchemes.BEARER)
	Map<String, Object> me(@AuthenticationPrincipal ClaimAccessor principal) {
		// Never null, the issuer validators reject tokens without "iss".
		String issuer = Objects.requireNonNull(principal.getClaimAsString("iss"));
		return Map.of("subject", principal.getClaimAsString("sub"), "issuer", issuer, "claims", principal.getClaims());
	}

}
