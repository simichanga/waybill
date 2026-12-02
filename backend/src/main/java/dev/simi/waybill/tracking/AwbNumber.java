package dev.simi.waybill.tracking;

import java.util.Locale;

/**
 * A public tracking number, kept apart from the item's internal id so the format can
 * change without touching anything that references items.
 * <p>
 * S10 only for now. S26 is the target for our own numbers and becomes a second
 * implementation once its text is in hand (architecture.md, "AWB number"). Legacy codes
 * are not an {@code AwbNumber}: they only exist as aliases of migrated items.
 */
sealed interface AwbNumber permits S10Number {

	// Far beyond any real format, so junk is turned away before it gets normalized.
	int MAX_INPUT_LENGTH = 64;

	/** The canonical form: upper case, no spaces. What gets stored and compared. */
	String code();

	/**
	 * Reads a number as a person or a scanner gives it. Labels print S10 in groups
	 * ({@code RR 123 456 785 RO}), so whitespace anywhere is dropped and case ignored.
	 * Nothing else is forgiven.
	 * @throws InvalidAwbNumberException if it isn't a well-formed number
	 */
	static AwbNumber parse(String input) {
		if (input == null || input.length() > MAX_INPUT_LENGTH) {
			throw new InvalidAwbNumberException("not a tracking number");
		}
		return S10Number.parse(normalize(input));
	}

	private static String normalize(String input) {
		StringBuilder normalized = new StringBuilder(input.length());
		input.codePoints().filter(c -> !Character.isWhitespace(c)).forEach(normalized::appendCodePoint);
		return normalized.toString().toUpperCase(Locale.ROOT);
	}

}
