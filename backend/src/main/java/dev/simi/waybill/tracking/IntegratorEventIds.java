package dev.simi.waybill.tracking;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.UUID;

/**
 * The source event id for a scan an integrator sends. Every API client is the one source
 * {@link EventSource#INTEGRATOR}, so their own ids are scoped to the client here: one
 * integrator reusing another's ids must not get the other's scans dropped as duplicates.
 * <p>
 * Deterministic, so a retry maps to the same id and dedups. RFC 9562 version 8: the first
 * 48 bits are the event's time like a v7, keeping inserts into the dedup index
 * time-ordered, the rest a hash of the client and its id. The same id resent with a
 * different time is a different event.
 */
final class IntegratorEventIds {

	private IntegratorEventIds() {
	}

	static UUID of(String clientId, String eventId, Instant occurredAt) {
		byte[] hash = sha256(clientId, eventId);
		long hashHigh = ByteBuffer.wrap(hash, 0, 8).getLong();
		long hashLow = ByteBuffer.wrap(hash, 8, 8).getLong();
		long high = (occurredAt.toEpochMilli() << 16) | 0x8000L | (hashHigh & 0x0FFFL);
		long low = (hashLow & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
		return new UUID(high, low);
	}

	// The client id's length goes first so no two (client, id) pairs hash the same input.
	private static byte[] sha256(String clientId, String eventId) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			digest.update((clientId.length() + ":" + clientId + eventId).getBytes(StandardCharsets.UTF_8));
			return digest.digest();
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("every JVM has SHA-256", ex);
		}
	}

}
