package dev.simi.waybill.tracking;

import static dev.simi.waybill.tracking.TrackingStatus.ACCEPTED;
import static dev.simi.waybill.tracking.TrackingStatus.ANNOUNCED;
import static dev.simi.waybill.tracking.TrackingStatus.AT_DELIVERY_OFFICE;
import static dev.simi.waybill.tracking.TrackingStatus.AWAITING_PICKUP;
import static dev.simi.waybill.tracking.TrackingStatus.DELIVERED;
import static dev.simi.waybill.tracking.TrackingStatus.DELIVERY_FAILED;
import static dev.simi.waybill.tracking.TrackingStatus.IN_CUSTOMS;
import static dev.simi.waybill.tracking.TrackingStatus.IN_TRANSIT;
import static dev.simi.waybill.tracking.TrackingStatus.OUT_FOR_DELIVERY;
import static dev.simi.waybill.tracking.TrackingStatus.RETURNED;
import static dev.simi.waybill.tracking.TrackingStatus.RETURNING;

/**
 * What happened to an item, stored as a smallint on each event. Provisional: reviewed by
 * domain experts before production, and codes are only ever added after that.
 * <p>
 * The UPU codes are the commonly published EMSEVT ones, not yet checked against the M40
 * text. Null means a domestic event with no UPU equivalent.
 * <p>
 * Status comes from the latest event by time, with precedence breaking a tie. Precedence
 * follows the item's journey, so on a tie the event further along wins. It is stored on
 * the item with the status, which makes changing it a backfill; the gaps of 10 leave room
 * for new types without that.
 */
enum EventType {

	ANNOUNCED_ELECTRONICALLY(1, null, ANNOUNCED, 10),

	POSTED(2, "EMA", ACCEPTED, 20),

	ARRIVED_AT_SORTING_CENTRE(3, null, IN_TRANSIT, 30),

	DEPARTED_SORTING_CENTRE(4, null, IN_TRANSIT, 40),

	ARRIVED_AT_OUTWARD_EXCHANGE(5, "EMB", IN_TRANSIT, 50),

	DEPARTED_OUTWARD_EXCHANGE(6, "EMC", IN_TRANSIT, 60),

	ARRIVED_AT_TRANSIT_EXCHANGE(7, "EMJ", IN_TRANSIT, 70),

	DEPARTED_TRANSIT_EXCHANGE(8, "EMK", IN_TRANSIT, 80),

	ARRIVED_AT_INWARD_EXCHANGE(9, "EMD", IN_TRANSIT, 90),

	HANDED_TO_CUSTOMS(10, "EME", IN_CUSTOMS, 100),

	DEPARTED_INWARD_EXCHANGE(11, "EMF", IN_TRANSIT, 110),

	ARRIVED_AT_DELIVERY_OFFICE(12, "EMG", AT_DELIVERY_OFFICE, 120),

	OUT_FOR_DELIVERY(13, null, TrackingStatus.OUT_FOR_DELIVERY, 130),

	DELIVERY_ATTEMPT_FAILED(14, "EMH", DELIVERY_FAILED, 140),

	READY_FOR_PICKUP(15, null, AWAITING_PICKUP, 150),

	DELIVERED(16, "EMI", TrackingStatus.DELIVERED, 160),

	RETURN_STARTED(17, null, RETURNING, 170),

	RETURNED_TO_SENDER(18, null, RETURNED, 180);

	private static final EventType[] VALUES = values();

	private final short code;

	private final String upuCode;

	private final TrackingStatus status;

	private final short precedence;

	EventType(int code, String upuCode, TrackingStatus status, int precedence) {
		this.code = (short) code;
		this.upuCode = upuCode;
		this.status = status;
		this.precedence = (short) precedence;
	}

	short code() {
		return code;
	}

	/** The M40 EMSEVT event code with the same meaning, or null. */
	String upuCode() {
		return upuCode;
	}

	/** The status an item takes when this is its latest event. */
	TrackingStatus status() {
		return status;
	}

	short precedence() {
		return precedence;
	}

	/**
	 * Whether this event can bring an item into being: a scan for a number we don't know
	 * is otherwise a late event. Any later scan creating items would quietly reopen
	 * archived ones.
	 */
	boolean createsItem() {
		return this == ANNOUNCED_ELECTRONICALLY || this == POSTED;
	}

	static EventType fromCode(short code) {
		for (EventType type : VALUES) {
			if (type.code == code) {
				return type;
			}
		}
		throw new IllegalArgumentException("unknown event type code " + code);
	}

}
