package dev.simi.waybill.tracking;

/**
 * Who sent an event, stored as a smallint. Part of the dedup key: a source's event id is
 * only unique within that source.
 */
enum EventSource {

	/** The office workers' counter app. */
	COUNTER(1),

	/** Handheld scanners in sorting centres and on delivery rounds. */
	HANDHELD(2),

	/** Integrators through the API, platforms included. */
	INTEGRATOR(3),

	/** Other postal operators, through the UPU exchange. */
	PARTNER_POST(4),

	/** The one-off import from the legacy system. */
	MIGRATION(5);

	private static final EventSource[] VALUES = values();

	private final short code;

	EventSource(int code) {
		this.code = (short) code;
	}

	short code() {
		return code;
	}

	static EventSource fromCode(short code) {
		for (EventSource source : VALUES) {
			if (source.code == code) {
				return source;
			}
		}
		throw new IllegalArgumentException("unknown event source code " + code);
	}

}
