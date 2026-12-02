package dev.simi.waybill.security;

import java.time.Duration;
import java.util.List;

import org.jspecify.annotations.Nullable;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.security.oauth2.client.oidc.authentication.logout.OidcLogoutToken;
import org.springframework.security.oauth2.client.oidc.session.OidcSessionInformation;
import org.springframework.security.oauth2.client.oidc.session.OidcSessionRegistry;
import org.springframework.stereotype.Component;

// Links Keycloak's session (the ID token's sid) to our Spring Session ids, so a
// back-channel logout reaching any replica finds the sessions to delete.
// Spring's InMemoryOidcSessionRegistry only works with a single replica.
//
// One hash per sid, field = Spring Session id. Usually one entry, more if a
// browser logs in again on the same Keycloak session after losing its cookie.
@Component
class RedisOidcSessionRegistry implements OidcSessionRegistry {

	private static final String KEY_PREFIX = "oidc-session:";

	private final RedisTemplate<String, Object> redis = new RedisTemplate<>();

	private final Duration ttl;

	// The TTL is Keycloak's SSO Session Max. Past it Keycloak has no session left to
	// log out, so it never sends a logout for that sid. Our own idle timeout slides,
	// so it can't bound this.
	RedisOidcSessionRegistry(RedisConnectionFactory connectionFactory,
			@Value("${app.login.sso-session-max-lifespan}") Duration ttl) {
		this.redis.setConnectionFactory(connectionFactory);
		this.redis.setKeySerializer(RedisSerializer.string());
		this.redis.setHashKeySerializer(RedisSerializer.string());
		this.redis.setHashValueSerializer(RedisSerializer.java());
		this.redis.afterPropertiesSet();
		this.ttl = ttl;
	}

	@Override
	public void saveSessionInformation(OidcSessionInformation info) {
		String sid = info.getPrincipal().getClaimAsString("sid");
		if (sid == null) {
			return;
		}
		String key = KEY_PREFIX + sid;
		this.redis.opsForHash().put(key, info.getSessionId(), info);
		this.redis.expire(key, this.ttl);
	}

	// Only Spring's session destroyed / id changed events call this, and the
	// non-indexed Spring Session repository publishes neither. Entries go with the TTL.
	@Override
	public @Nullable OidcSessionInformation removeSessionInformation(String clientSessionId) {
		return null;
	}

	// The realm requires sid in logout tokens (backchannel.logout.session.required),
	// so there is no lookup by sub.
	@Override
	public Iterable<OidcSessionInformation> removeSessionInformation(OidcLogoutToken token) {
		String sid = token.getSessionId();
		if (sid == null) {
			return List.of();
		}
		String key = KEY_PREFIX + sid;
		List<Object> infos = this.redis.opsForHash().values(key);
		this.redis.delete(key);
		return infos.stream().map(OidcSessionInformation.class::cast).toList();
	}

}
