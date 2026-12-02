package dev.simi.waybill.tracking;

/** What a facility is, stored as a smallint. */
enum FacilityKind {

	POST_OFFICE(1),

	SORTING_CENTRE(2),

	/** Where international mail is exchanged with other operators, ours or theirs. */
	EXCHANGE_OFFICE(3),

	PARCEL_LOCKER(4);

	private static final FacilityKind[] VALUES = values();

	private final short code;

	FacilityKind(int code) {
		this.code = (short) code;
	}

	short code() {
		return code;
	}

	static FacilityKind fromCode(short code) {
		for (FacilityKind kind : VALUES) {
			if (kind.code == code) {
				return kind;
			}
		}
		throw new IllegalArgumentException("unknown facility kind code " + code);
	}

}
