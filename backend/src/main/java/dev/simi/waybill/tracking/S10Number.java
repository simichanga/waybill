package dev.simi.waybill.tracking;

import java.util.regex.Pattern;

/**
 * UPU S10-12: two-letter service indicator, eight-digit serial, check digit, two-letter
 * country code of the issuing operator ({@code RR123456785RO}).
 * <p>
 * Any country parses, since items from other operators carry their own numbers. The
 * country isn't checked against ISO 3166 and the indicator isn't checked against the
 * ranges S10 assigns: a number another operator printed still has to resolve, and a
 * lookup that finds nothing is a 404 anyway.
 */
record S10Number(String serviceIndicator, String serial, int checkDigit, String countryCode) implements AwbNumber {

	// ASCII on purpose: \d and Character.isDigit also take Arabic-Indic and other digits.
	private static final Pattern SHAPE = Pattern.compile("[A-Z]{2}[0-9]{8}[0-9][A-Z]{2}");

	private static final Pattern INDICATOR = Pattern.compile("[A-Z]{2}");

	private static final Pattern SERIAL = Pattern.compile("[0-9]{8}");

	private static final int[] WEIGHTS = { 8, 6, 4, 2, 3, 5, 9, 7 };

	S10Number {
		if (serviceIndicator == null || !INDICATOR.matcher(serviceIndicator).matches()) {
			throw new InvalidAwbNumberException("service indicator must be two letters A-Z");
		}
		if (serial == null || !SERIAL.matcher(serial).matches()) {
			throw new InvalidAwbNumberException("serial must be eight digits");
		}
		if (countryCode == null || !INDICATOR.matcher(countryCode).matches()) {
			throw new InvalidAwbNumberException("country code must be two letters A-Z");
		}
		if (checkDigit != checkDigitOf(serial)) {
			throw new InvalidAwbNumberException("check digit does not match the serial");
		}
	}

	/** A new number, check digit computed. This is how we issue ours. */
	static S10Number of(String serviceIndicator, String serial, String countryCode) {
		if (serial == null || !SERIAL.matcher(serial).matches()) {
			throw new InvalidAwbNumberException("serial must be eight digits");
		}
		return new S10Number(serviceIndicator, serial, checkDigitOf(serial), countryCode);
	}

	/** Expects the normalized form, see {@link AwbNumber#parse}. */
	static S10Number parse(String normalized) {
		if (!SHAPE.matcher(normalized).matches()) {
			throw new InvalidAwbNumberException("not an S10 number");
		}
		return new S10Number(normalized.substring(0, 2), normalized.substring(2, 10), normalized.charAt(10) - '0',
				normalized.substring(11));
	}

	// S10-12: weights 8 6 4 2 3 5 9 7, then 11 - (sum mod 11), where 10 becomes 0 and 11
	// becomes 5.
	static int checkDigitOf(String serial) {
		int sum = 0;
		for (int i = 0; i < WEIGHTS.length; i++) {
			sum += (serial.charAt(i) - '0') * WEIGHTS[i];
		}
		int digit = 11 - sum % 11;
		return switch (digit) {
			case 10 -> 0;
			case 11 -> 5;
			default -> digit;
		};
	}

	@Override
	public String code() {
		return serviceIndicator + serial + checkDigit + countryCode;
	}

	// The code, not the record's component dump, in logs and problem details.
	@Override
	public String toString() {
		return code();
	}

}
