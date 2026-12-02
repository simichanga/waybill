package dev.simi.waybill.tracking;

/**
 * An item's current status, derived from its events (see {@link EventType}). Stored as a
 * smallint. Provisional until domain experts have reviewed it. Codes are only ever added
 * once production exists, never renumbered or reused.
 */
enum TrackingStatus {

	ANNOUNCED(1, false),

	ACCEPTED(2, false),

	IN_TRANSIT(3, false),

	IN_CUSTOMS(4, false),

	AT_DELIVERY_OFFICE(5, false),

	OUT_FOR_DELIVERY(6, false),

	DELIVERY_FAILED(7, false),

	AWAITING_PICKUP(8, false),

	DELIVERED(9, true),

	RETURNING(10, false),

	RETURNED(11, true);

	private static final TrackingStatus[] VALUES = values();

	private final short code;

	private final boolean terminal;

	TrackingStatus(int code, boolean terminal) {
		this.code = (short) code;
		this.terminal = terminal;
	}

	short code() {
		return code;
	}

	/** Only a staff correction moves an item out of a terminal status. */
	boolean terminal() {
		return terminal;
	}

	static TrackingStatus fromCode(short code) {
		for (TrackingStatus status : VALUES) {
			if (status.code == code) {
				return status;
			}
		}
		throw new IllegalArgumentException("unknown tracking status code " + code);
	}

}
