package dev.simi.waybill.tracking;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record4;
import org.springframework.stereotype.Repository;

import static org.jooq.impl.DSL.any;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.val;
import static dev.simi.waybill.jooq.Tables.BAG;
import static dev.simi.waybill.jooq.Tables.BAG_ITEM;
import static dev.simi.waybill.jooq.Tables.FACILITY;
import static dev.simi.waybill.jooq.Tables.HELD_BAG_SCAN;

@Repository
class BagRepository {

	private final DSLContext dsl;

	BagRepository(DSLContext dsl) {
		this.dsl = dsl;
	}

	/**
	 * Held to the end of the transaction, so a closing and a scan of the same bag see
	 * each other's work: the scan either finds the bag or is held, and the closing
	 * expands what was held once it commits.
	 */
	void lock(String code) {
		dsl.fetch("SELECT pg_advisory_xact_lock(hashtextextended('tracking.bag:' || {0}, 0))", val(code));
	}

	Optional<BagRef> find(String code) {
		return dsl.select(BAG.ID, BAG.SOURCE, BAG.SOURCE_EVENT_ID, BAG.CLIENT_ID)
			.from(BAG)
			.where(BAG.CODE.eq(code))
			.fetchOptional(BagRepository::bagRef);
	}

	/** Of these bag codes, the ones closed by someone other than the client. */
	Set<String> closedByOthers(Collection<String> codes, String clientId) {
		return dsl.select(BAG.CODE)
			.from(BAG)
			.where(BAG.CODE.eq(any(codes.toArray(String[]::new))))
			.and(BAG.CLIENT_ID.isDistinctFrom(clientId))
			.fetchSet(BAG.CODE);
	}

	/** The bag and its manifest. The caller holds the lock and has found no bag. */
	BagRef insert(BagClosing closing, Integer facilityId) {
		UUID id = UuidV7.at(closing.effectiveClosedAt());
		dsl.insertInto(BAG)
			.set(BAG.CLOSED_AT, utc(closing.effectiveClosedAt()))
			.set(BAG.RECEIVED_AT, utc(closing.receivedAt()))
			.set(BAG.ID, id)
			.set(BAG.SOURCE_EVENT_ID, closing.sourceEventId())
			.set(BAG.CODE, closing.code())
			.set(BAG.FACILITY_ID, facilityId)
			.set(BAG.ITEM_COUNT, closing.items().size())
			.set(BAG.UTC_OFFSET_MINUTES, (short) closing.utcOffsetMinutes())
			.set(BAG.SOURCE, closing.source().code())
			.set(BAG.CLIENT_ID, closing.clientId())
			.execute();
		Unnest i = new Unnest("i");
		Field<String> code = i.column(BAG_ITEM.CODE, closing.items().stream().map(AwbNumber::code).toList());
		dsl.insertInto(BAG_ITEM, BAG_ITEM.BAG_ID, BAG_ITEM.BAG_MONTH, BAG_ITEM.CODE)
			.select(select(val(id, BAG_ITEM.BAG_ID), val(UuidV7.monthOf(id), BAG_ITEM.BAG_MONTH), code).from(i.table()))
			.execute();
		return new BagRef(id, closing.source(), closing.sourceEventId(), closing.clientId());
	}

	/** In code order, so expansion chunks are the same on every retry. */
	List<String> itemCodes(BagRef bag) {
		return dsl.select(BAG_ITEM.CODE)
			.from(BAG_ITEM)
			.where(BAG_ITEM.BAG_ID.eq(bag.id()))
			.and(BAG_ITEM.BAG_MONTH.eq(bag.month()))
			.orderBy(BAG_ITEM.CODE)
			.fetch(BAG_ITEM.CODE);
	}

	/** Returns whether it was new. */
	boolean hold(BagScan scan, Integer facilityId) {
		return dsl.insertInto(HELD_BAG_SCAN)
			.set(HELD_BAG_SCAN.OCCURRED_AT, utc(scan.occurredAt()))
			.set(HELD_BAG_SCAN.RECEIVED_AT, utc(scan.receivedAt()))
			.set(HELD_BAG_SCAN.SOURCE_EVENT_ID, scan.sourceEventId())
			.set(HELD_BAG_SCAN.BAG_CODE, scan.bagCode())
			.set(HELD_BAG_SCAN.FACILITY_ID, facilityId)
			.set(HELD_BAG_SCAN.UTC_OFFSET_MINUTES, (short) scan.utcOffsetMinutes())
			.set(HELD_BAG_SCAN.EVENT_TYPE, scan.type().code())
			.set(HELD_BAG_SCAN.SOURCE, scan.source().code())
			.set(HELD_BAG_SCAN.CLIENT_ID, scan.clientId())
			.onConflictDoNothing()
			.execute() == 1;
	}

	/** As they were sent: the device's time, which expansion clamps like any scan's. */
	List<Held> held(String code) {
		return dsl
			.select(HELD_BAG_SCAN.ID, HELD_BAG_SCAN.SOURCE, HELD_BAG_SCAN.SOURCE_EVENT_ID, HELD_BAG_SCAN.EVENT_TYPE,
					HELD_BAG_SCAN.OCCURRED_AT, HELD_BAG_SCAN.UTC_OFFSET_MINUTES, FACILITY.CODE,
					HELD_BAG_SCAN.RECEIVED_AT, HELD_BAG_SCAN.CLIENT_ID)
			.from(HELD_BAG_SCAN)
			.leftJoin(FACILITY)
			.on(FACILITY.ID.eq(HELD_BAG_SCAN.FACILITY_ID))
			.where(HELD_BAG_SCAN.BAG_CODE.eq(code))
			.orderBy(HELD_BAG_SCAN.ID)
			.fetch(record -> new Held(record.value1(),
					new BagScan(EventSource.fromCode(record.value2()), record.value3(), code,
							EventType.fromCode(record.value4()), record.value5().toInstant(), record.value6(),
							record.value7(), record.value8().toInstant(), record.value9())));
	}

	void deleteHeld(List<UUID> ids) {
		dsl.deleteFrom(HELD_BAG_SCAN).where(HELD_BAG_SCAN.ID.eq(any(ids.toArray(UUID[]::new)))).execute();
	}

	private static BagRef bagRef(Record4<UUID, Short, UUID, String> record) {
		return new BagRef(record.value1(), EventSource.fromCode(record.value2()), record.value3(), record.value4());
	}

	private static OffsetDateTime utc(Instant instant) {
		return instant.atOffset(ZoneOffset.UTC);
	}

	/**
	 * A bag as expansion needs it, and the closing that made it. {@code clientId} is the
	 * API client that owns it, null for one of our own sources' bags.
	 */
	record BagRef(UUID id, EventSource source, UUID sourceEventId, String clientId) {

		LocalDate month() {
			return UuidV7.monthOf(id);
		}

	}

	record Held(UUID id, BagScan scan) {
	}

}
