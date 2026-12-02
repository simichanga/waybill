package dev.simi.waybill.tracking;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * RFC 9562 version 7 ids, the same kind Postgres's {@code uuidv7()} makes. Generated here
 * so an item's id, and so its month, is known before it is written.
 */
final class UuidV7 {

	private UuidV7() {
	}

	/** An id carrying {@code time} to the millisecond, the rest random. */
	static UUID at(Instant time) {
		ThreadLocalRandom random = ThreadLocalRandom.current();
		long high = (time.toEpochMilli() << 16) | 0x7000L | (random.nextLong() & 0x0FFFL);
		long low = (random.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
		return new UUID(high, low);
	}

	static UUID now() {
		return at(Instant.now());
	}

	/** The time inside the id, what Postgres's {@code uuid_extract_timestamp} reads. */
	static Instant timeOf(UUID id) {
		return Instant.ofEpochMilli(id.getMostSignificantBits() >>> 16);
	}

	/**
	 * The item_month an item with this id belongs to, which the schema checks: the first
	 * day of the id's month, UTC.
	 */
	static LocalDate monthOf(UUID id) {
		return LocalDate.ofInstant(timeOf(id), ZoneOffset.UTC).withDayOfMonth(1);
	}

}
