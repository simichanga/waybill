package dev.simi.waybill.tracking;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.IntStream;

import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Table;

import org.springframework.stereotype.Repository;

import static org.jooq.impl.DSL.all;
import static org.jooq.impl.DSL.any;
import static org.jooq.impl.DSL.row;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.val;
import static dev.simi.waybill.jooq.Tables.FACILITY;
import static dev.simi.waybill.jooq.Tables.ITEM;
import static dev.simi.waybill.jooq.Tables.ITEM_NUMBER;
import static dev.simi.waybill.jooq.Tables.LATE_EVENT;
import static dev.simi.waybill.jooq.Tables.TRACKING_EVENT;

/**
 * The SQL behind {@link ScanIngestion}. Every write is one statement per batch, the rows
 * unnested from arrays ({@link Unnest}), so a burst of scans is a few statements and not
 * one per row.
 */
@Repository
class ScanRepository {

	private static final Short[] TERMINAL = Arrays.stream(TrackingStatus.values())
		.filter(TrackingStatus::terminal)
		.map(TrackingStatus::code)
		.toArray(Short[]::new);

	private final DSLContext dsl;

	ScanRepository(DSLContext dsl) {
		this.dsl = dsl;
	}

	Map<String, Integer> facilityIds(Collection<String> codes) {
		return dsl.select(FACILITY.CODE, FACILITY.ID)
			.from(FACILITY)
			.where(FACILITY.CODE.eq(any(codes.toArray(String[]::new))))
			.fetchMap(FACILITY.CODE, FACILITY.ID);
	}

	/** The newest item holding each number, for the numbers that have one. */
	Map<String, ItemRef> resolve(Collection<String> codes) {
		Map<String, ItemRef> items = new HashMap<>();
		dsl.select(ITEM_NUMBER.CODE, ITEM_NUMBER.ITEM_ID, ITEM_NUMBER.ITEM_MONTH)
			.distinctOn(ITEM_NUMBER.CODE)
			.from(ITEM_NUMBER)
			.where(ITEM_NUMBER.CODE.eq(any(codes.toArray(String[]::new))))
			.orderBy(ITEM_NUMBER.CODE, ITEM_NUMBER.ITEM_MONTH.desc())
			.forEach(record -> items.put(record.value1(), new ItemRef(record.value2(), record.value3())));
		return items;
	}

	/**
	 * Takes a transaction-scoped lock per number, in one order for every batch so two
	 * can't deadlock. Collisions of the 64-bit hash only make two numbers wait for each
	 * other.
	 */
	void lockNumbers(Collection<String> codes) {
		dsl.fetch("""
				SELECT count(pg_advisory_xact_lock(k)) FROM (
				    SELECT hashtextextended('tracking.item_number:' || code, 0) AS k
				    FROM unnest({0}) AS code
				    ORDER BY k OFFSET 0) locks
				""", val(codes.toArray(String[]::new)));
	}

	/**
	 * Late scans parked because their number had no item, now that it may have one. Each
	 * comes back as an event for an item yet to be filled in, carrying the device's own
	 * time again where it was clamped, so the clamp is applied the same way.
	 */
	List<Adopted> lateWithoutItem(Collection<String> codes) {
		return dsl.selectFrom(LATE_EVENT)
			.where(LATE_EVENT.CODE.eq(any(codes.toArray(String[]::new))))
			.and(LATE_EVENT.REASON.eq(LateEventReason.NO_ITEM.code()))
			.fetch(row -> {
				Instant occurredAt = (row.getDeviceOccurredAt() != null ? row.getDeviceOccurredAt()
						: row.getOccurredAt())
					.toInstant();
				Scan scan = new Scan(EventSource.fromCode(row.getSource()), row.getSourceEventId(),
						AwbNumber.parse(row.getCode()), EventType.fromCode(row.getEventType()), occurredAt,
						row.getUtcOffsetMinutes(), null, row.getReceivedAt().toInstant(), row.getBagId());
				return new Adopted(row.getId(), new EventRow(scan, null, row.getFacilityId()));
			});
	}

	void deleteLate(List<UUID> ids) {
		dsl.deleteFrom(LATE_EVENT).where(LATE_EVENT.ID.eq(any(ids.toArray(UUID[]::new)))).execute();
	}

	/**
	 * Creates an item per birth scan, its id carrying the scan's time so the item lands
	 * in that month. The number row goes in first and only the numbers that went in get
	 * an item, so when two batches create one number at once the loser writes nothing and
	 * resolves the winner's item afterwards.
	 */
	void createItems(List<Scan> births) {
		List<UUID> ids = births.stream().map(scan -> UuidV7.at(scan.effectiveOccurredAt())).toList();

		Unnest numbers = new Unnest("n");
		Field<String> code = numbers.column(ITEM_NUMBER.CODE,
				births.stream().map(scan -> scan.number().code()).toList());
		Field<LocalDate> month = numbers.column(ITEM_NUMBER.ITEM_MONTH, ids.stream().map(UuidV7::monthOf).toList());
		Field<UUID> id = numbers.column(ITEM_NUMBER.ITEM_ID, ids);
		Set<UUID> created = dsl
			.insertInto(ITEM_NUMBER, ITEM_NUMBER.CODE, ITEM_NUMBER.ITEM_MONTH, ITEM_NUMBER.ITEM_ID, ITEM_NUMBER.KIND)
			.select(select(code, month, id, val(NumberKind.S10.code(), ITEM_NUMBER.KIND)).from(numbers.table())
				.orderBy(code))
			.onConflictDoNothing()
			.returning(ITEM_NUMBER.ITEM_ID)
			.fetchSet(ITEM_NUMBER.ITEM_ID);

		List<Integer> won = IntStream.range(0, births.size())
			.filter(i -> created.contains(ids.get(i)))
			.boxed()
			.toList();
		if (won.isEmpty()) {
			return;
		}
		Unnest items = new Unnest("i");
		Field<OffsetDateTime> occurredAt = items.column(ITEM.STATUS_OCCURRED_AT,
				won.stream().map(i -> utc(births.get(i).effectiveOccurredAt())).toList());
		Field<UUID> itemId = items.column(ITEM.ID, won.stream().map(ids::get).toList());
		Field<LocalDate> itemMonth = items.column(ITEM.ITEM_MONTH,
				won.stream().map(i -> UuidV7.monthOf(ids.get(i))).toList());
		Field<Short> status = items.column(ITEM.STATUS,
				won.stream().map(i -> births.get(i).type().status().code()).toList());
		Field<Short> precedence = items.column(ITEM.STATUS_PRECEDENCE,
				won.stream().map(i -> births.get(i).type().precedence()).toList());
		dsl.insertInto(ITEM, ITEM.STATUS_OCCURRED_AT, ITEM.ID, ITEM.ITEM_MONTH, ITEM.STATUS, ITEM.STATUS_PRECEDENCE)
			.select(select(occurredAt, itemId, itemMonth, status, precedence).from(items.table()))
			.execute();
	}

	/**
	 * Inserts the events and returns the ones that weren't already there. DO NOTHING
	 * covers the primary key and the dedup key, also for a scan sent twice within one
	 * batch, and only rows that went in come back, so a retry can't move a status.
	 */
	List<Written> insertEvents(List<EventRow> rows) {
		Unnest s = new Unnest("s");
		Field<OffsetDateTime> occurredAt = s.column(TRACKING_EVENT.OCCURRED_AT,
				map(rows, row -> utc(row.scan().effectiveOccurredAt())));
		Field<OffsetDateTime> receivedAt = s.column(TRACKING_EVENT.RECEIVED_AT,
				map(rows, row -> utc(row.scan().receivedAt())));
		Field<UUID> itemId = s.column(TRACKING_EVENT.ITEM_ID, map(rows, row -> row.item().id()));
		Field<UUID> id = s.column(TRACKING_EVENT.ID, map(rows, row -> UuidV7.now()));
		Field<UUID> sourceEventId = s.column(TRACKING_EVENT.SOURCE_EVENT_ID,
				map(rows, row -> row.scan().sourceEventId()));
		Field<LocalDate> itemMonth = s.column(TRACKING_EVENT.ITEM_MONTH, map(rows, row -> row.item().month()));
		Field<Integer> facilityId = s.column(TRACKING_EVENT.FACILITY_ID, map(rows, EventRow::facilityId));
		Field<Short> utcOffset = s.column(TRACKING_EVENT.UTC_OFFSET_MINUTES,
				map(rows, row -> (short) row.scan().utcOffsetMinutes()));
		Field<Short> eventType = s.column(TRACKING_EVENT.EVENT_TYPE, map(rows, row -> row.scan().type().code()));
		Field<Short> source = s.column(TRACKING_EVENT.SOURCE, map(rows, row -> row.scan().source().code()));
		Field<OffsetDateTime> deviceOccurredAt = s.column(TRACKING_EVENT.DEVICE_OCCURRED_AT,
				map(rows, row -> utc(row.scan().deviceOccurredAt())));
		Field<UUID> bagId = s.column(TRACKING_EVENT.BAG_ID, map(rows, row -> row.scan().bagId()));

		return dsl
			.insertInto(TRACKING_EVENT, TRACKING_EVENT.OCCURRED_AT, TRACKING_EVENT.RECEIVED_AT, TRACKING_EVENT.ITEM_ID,
					TRACKING_EVENT.ID, TRACKING_EVENT.SOURCE_EVENT_ID, TRACKING_EVENT.ITEM_MONTH,
					TRACKING_EVENT.FACILITY_ID, TRACKING_EVENT.UTC_OFFSET_MINUTES, TRACKING_EVENT.EVENT_TYPE,
					TRACKING_EVENT.SOURCE, TRACKING_EVENT.DEVICE_OCCURRED_AT, TRACKING_EVENT.BAG_ID)
			.select(select(occurredAt, receivedAt, itemId, id, sourceEventId, itemMonth, facilityId, utcOffset,
					eventType, source, deviceOccurredAt, bagId)
				.from(s.table())
				// A total order, so two batches sharing duplicates wait on each other's
				// keys in the same order and can't deadlock in ON CONFLICT.
				.orderBy(itemMonth, itemId, source, sourceEventId))
			.onConflictDoNothing()
			.returning(TRACKING_EVENT.ITEM_ID, TRACKING_EVENT.ITEM_MONTH, TRACKING_EVENT.OCCURRED_AT,
					TRACKING_EVENT.EVENT_TYPE)
			.fetch(record -> new Written(record.getItemId(), record.getItemMonth(), record.getOccurredAt().toInstant(),
					EventType.fromCode(record.getEventType())));
	}

	/**
	 * Moves each item to its event's status where that event is the latest: later by
	 * time, then by precedence, and never out of a terminal status. Late and repeated
	 * events write nothing.
	 */
	void updateStatus(List<Written> latest) {
		Unnest u = new Unnest("u");
		Field<UUID> itemId = u.column(ITEM.ID, map(latest, Written::itemId));
		Field<LocalDate> itemMonth = u.column(ITEM.ITEM_MONTH, map(latest, Written::itemMonth));
		Field<OffsetDateTime> occurredAt = u.column(ITEM.STATUS_OCCURRED_AT, map(latest, row -> utc(row.occurredAt())));
		Field<Short> status = u.column(ITEM.STATUS, map(latest, row -> row.type().status().code()));
		Field<Short> precedence = u.column(ITEM.STATUS_PRECEDENCE, map(latest, row -> row.type().precedence()));
		Table<Record> updates = u.table();

		// Row locks in (item_month, id) order, the same in every batch, so two batches
		// touching the same items can't deadlock. UPDATE ... FROM on its own locks in
		// whatever order the join produces.
		dsl.select(ITEM.ID)
			.from(ITEM)
			.join(updates)
			.on(ITEM.ID.eq(itemId).and(ITEM.ITEM_MONTH.eq(itemMonth)))
			.orderBy(ITEM.ITEM_MONTH, ITEM.ID)
			.forUpdate()
			.of(ITEM)
			.execute();
		dsl.update(ITEM)
			.set(ITEM.STATUS, status)
			.set(ITEM.STATUS_OCCURRED_AT, occurredAt)
			.set(ITEM.STATUS_PRECEDENCE, precedence)
			.from(updates)
			.where(ITEM.ID.eq(itemId))
			.and(ITEM.ITEM_MONTH.eq(itemMonth))
			.and(row(ITEM.STATUS_OCCURRED_AT, ITEM.STATUS_PRECEDENCE).lt(row(occurredAt, precedence)))
			.and(ITEM.STATUS.ne(all(TERMINAL)))
			.execute();
	}

	/** Returns how many were new. */
	int insertLate(List<LateRow> rows) {
		Unnest s = new Unnest("s");
		Field<OffsetDateTime> occurredAt = s.column(LATE_EVENT.OCCURRED_AT,
				map(rows, row -> utc(row.scan().effectiveOccurredAt())));
		Field<OffsetDateTime> receivedAt = s.column(LATE_EVENT.RECEIVED_AT,
				map(rows, row -> utc(row.scan().receivedAt())));
		Field<OffsetDateTime> deviceOccurredAt = s.column(LATE_EVENT.DEVICE_OCCURRED_AT,
				map(rows, row -> utc(row.scan().deviceOccurredAt())));
		Field<UUID> sourceEventId = s.column(LATE_EVENT.SOURCE_EVENT_ID, map(rows, row -> row.scan().sourceEventId()));
		Field<String> code = s.column(LATE_EVENT.CODE, map(rows, row -> row.scan().number().code()));
		Field<Integer> facilityId = s.column(LATE_EVENT.FACILITY_ID, map(rows, LateRow::facilityId));
		Field<Short> utcOffset = s.column(LATE_EVENT.UTC_OFFSET_MINUTES,
				map(rows, row -> (short) row.scan().utcOffsetMinutes()));
		Field<Short> eventType = s.column(LATE_EVENT.EVENT_TYPE, map(rows, row -> row.scan().type().code()));
		Field<Short> source = s.column(LATE_EVENT.SOURCE, map(rows, row -> row.scan().source().code()));
		Field<Short> reason = s.column(LATE_EVENT.REASON, map(rows, row -> row.reason().code()));
		Field<UUID> bagId = s.column(LATE_EVENT.BAG_ID, map(rows, row -> row.scan().bagId()));

		return dsl
			.insertInto(LATE_EVENT, LATE_EVENT.OCCURRED_AT, LATE_EVENT.RECEIVED_AT, LATE_EVENT.DEVICE_OCCURRED_AT,
					LATE_EVENT.SOURCE_EVENT_ID, LATE_EVENT.CODE, LATE_EVENT.FACILITY_ID, LATE_EVENT.UTC_OFFSET_MINUTES,
					LATE_EVENT.EVENT_TYPE, LATE_EVENT.SOURCE, LATE_EVENT.REASON, LATE_EVENT.BAG_ID)
			.select(select(occurredAt, receivedAt, deviceOccurredAt, sourceEventId, code, facilityId, utcOffset,
					eventType, source, reason, bagId)
				.from(s.table())
				.orderBy(source, sourceEventId, code))
			.onConflictDoNothing()
			.execute();
	}

	private static <T, R> List<R> map(List<T> rows, Function<? super T, ? extends R> field) {
		return rows.stream().<R>map(field).toList();
	}

	private static OffsetDateTime utc(Instant instant) {
		return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
	}

	/** An item as ingestion needs it: where it lives and when it was created. */
	record ItemRef(UUID id, LocalDate month) {

		Instant createdAt() {
			return UuidV7.timeOf(id);
		}

	}

	record EventRow(Scan scan, ItemRef item, Integer facilityId) {
	}

	/** A late scan moving onto an item's timeline, and the late_event row it leaves. */
	record Adopted(UUID lateId, EventRow event) {
	}

	record LateRow(Scan scan, LateEventReason reason, Integer facilityId) {
	}

	record Written(UUID itemId, LocalDate itemMonth, Instant occurredAt, EventType type) {
	}

}
