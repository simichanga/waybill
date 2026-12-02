package dev.simi.waybill.tracking;

/**
 * The input isn't a well-formed tracking number. Thrown before any lookup, so a malformed
 * number never reaches the database.
 */
class InvalidAwbNumberException extends IllegalArgumentException {

	InvalidAwbNumberException(String message) {
		super(message);
	}

}
