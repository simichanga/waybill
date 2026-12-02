package dev.simi.waybill.tracking;

/**
 * The format of a code in {@code tracking.item_number}, stored as a smallint. S26 gets
 * the next code once its text is in hand.
 */
enum NumberKind {

	S10(1),

	/**
	 * A migrated item's legacy code, kept so old labels still resolve. Not an AwbNumber.
	 */
	LEGACY(2);

	private static final NumberKind[] VALUES = values();

	private final short code;

	NumberKind(int code) {
		this.code = (short) code;
	}

	short code() {
		return code;
	}

	static NumberKind fromCode(short code) {
		for (NumberKind kind : VALUES) {
			if (kind.code == code) {
				return kind;
			}
		}
		throw new IllegalArgumentException("unknown number kind code " + code);
	}

}
