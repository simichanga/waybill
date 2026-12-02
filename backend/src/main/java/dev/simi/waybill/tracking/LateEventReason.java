package dev.simi.waybill.tracking;

/** Why a scan went to {@code tracking.late_event}, stored as a smallint. */
enum LateEventReason {

	/**
	 * No item has this number: not created yet, never created here, or archived since.
	 * Only a birth event creates an item ({@link EventType#createsItem()}); when one
	 * does, the item takes over these scans if they fall inside the window.
	 */
	NO_ITEM(1),

	/**
	 * Dated well before the item holding the number was created, so most likely a scan of
	 * an earlier item that had the number before it was reused.
	 */
	BEFORE_ITEM(2);

	private static final LateEventReason[] VALUES = values();

	private final short code;

	LateEventReason(int code) {
		this.code = (short) code;
	}

	short code() {
		return code;
	}

	static LateEventReason fromCode(short code) {
		for (LateEventReason reason : VALUES) {
			if (reason.code == code) {
				return reason;
			}
		}
		throw new IllegalArgumentException("unknown late event reason code " + code);
	}

}
