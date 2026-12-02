package dev.simi.waybill.tracking;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.jooq.CommonTableExpression;
import org.jooq.DSLContext;
import org.jooq.Record2;

import org.springframework.stereotype.Repository;

import dev.simi.waybill.tracking.TrackedItem.Facility;
import dev.simi.waybill.tracking.TrackedItem.TimelineEvent;

import static org.jooq.impl.DSL.name;
import static org.jooq.impl.DSL.select;
import static dev.simi.waybill.jooq.Tables.FACILITY;
import static dev.simi.waybill.jooq.Tables.ITEM;
import static dev.simi.waybill.jooq.Tables.ITEM_NUMBER;
import static dev.simi.waybill.jooq.Tables.TRACKING_EVENT;

@Repository
class TrackingRepository {

	private final DSLContext dsl;

	TrackingRepository(DSLContext dsl) {
		this.dsl = dsl;
	}

	// One round trip. The newest item_number row gives the month, and Postgres prunes
	// the partitioned joins at run time, so only that month's partitions are read
	// (checked with EXPLAIN ANALYZE on a generic plan). The event columns are all in
	// the primary key or its INCLUDE, so the timeline is an index-only scan.
	Optional<TrackedItem> findByNumber(AwbNumber number) {
		CommonTableExpression<Record2<UUID, LocalDate>> newest = name("number")
			.as(select(ITEM_NUMBER.ITEM_ID, ITEM_NUMBER.ITEM_MONTH).from(ITEM_NUMBER)
				.where(ITEM_NUMBER.CODE.eq(number.code()))
				.orderBy(ITEM_NUMBER.ITEM_MONTH.desc())
				.limit(1));
		var itemId = newest.field(ITEM_NUMBER.ITEM_ID);
		var itemMonth = newest.field(ITEM_NUMBER.ITEM_MONTH);

		List<Row> rows = dsl.with(newest)
			.select(ITEM.STATUS, ITEM.STATUS_OCCURRED_AT, ITEM.STATUS_PRECEDENCE, TRACKING_EVENT.OCCURRED_AT,
					TRACKING_EVENT.UTC_OFFSET_MINUTES, TRACKING_EVENT.EVENT_TYPE, FACILITY.NAME, FACILITY.COUNTY_CODE,
					FACILITY.COUNTRY_CODE)
			.from(newest)
			.join(ITEM)
			.on(ITEM.ID.eq(itemId).and(ITEM.ITEM_MONTH.eq(itemMonth)))
			.leftJoin(TRACKING_EVENT)
			.on(TRACKING_EVENT.ITEM_ID.eq(itemId).and(TRACKING_EVENT.ITEM_MONTH.eq(itemMonth)))
			.leftJoin(FACILITY)
			.on(FACILITY.ID.eq(TRACKING_EVENT.FACILITY_ID))
			.orderBy(TRACKING_EVENT.OCCURRED_AT, TRACKING_EVENT.ID)
			.fetch(record -> {
				TimelineEvent event = null;
				if (record.get(TRACKING_EVENT.OCCURRED_AT) != null) {
					String facilityName = record.get(FACILITY.NAME);
					Facility facility = facilityName == null ? null : new Facility(facilityName,
							record.get(FACILITY.COUNTY_CODE), record.get(FACILITY.COUNTRY_CODE));
					event = new TimelineEvent(EventType.fromCode(record.get(TRACKING_EVENT.EVENT_TYPE)),
							record.get(TRACKING_EVENT.OCCURRED_AT).toInstant(),
							record.get(TRACKING_EVENT.UTC_OFFSET_MINUTES), facility);
				}
				return new Row(TrackingStatus.fromCode(record.get(ITEM.STATUS)),
						record.get(ITEM.STATUS_OCCURRED_AT).toInstant(), record.get(ITEM.STATUS_PRECEDENCE), event);
			});

		if (rows.isEmpty()) {
			return Optional.empty();
		}
		Row first = rows.getFirst();
		List<TimelineEvent> events = new ArrayList<>(rows.size());
		for (Row row : rows) {
			if (row.event() != null) {
				events.add(row.event());
			}
		}
		return Optional.of(new TrackedItem(number.code(), first.status(), first.statusOccurredAt(),
				first.statusPrecedence(), List.copyOf(events)));
	}

	private record Row(TrackingStatus status, Instant statusOccurredAt, short statusPrecedence, TimelineEvent event) {
	}

}
