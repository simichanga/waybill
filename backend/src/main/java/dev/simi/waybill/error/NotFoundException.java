package dev.simi.waybill.error;

/**
 * Nothing at this address. Answered with the same body as a route that doesn't exist, so
 * a 404 never says which of the two it was.
 */
public class NotFoundException extends RuntimeException {

	public NotFoundException() {
		super(null, null, false, false);
	}

}
