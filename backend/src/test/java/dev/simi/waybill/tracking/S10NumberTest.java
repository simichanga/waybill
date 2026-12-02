package dev.simi.waybill.tracking;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class S10NumberTest {

	@ParameterizedTest
	@CsvSource({
			// The worked example in architecture.md.
			"47312482, 9",
			// RR123456785RO, the usual S10 example.
			"12345678, 5",
			// sum mod 11 = 0, so 11, which S10 maps to 5.
			"00000000, 5",
			// sum mod 11 = 1, so 10, which S10 maps to 0.
			"00300000, 0" })
	void checkDigitFollowsS10(String serial, int expected) {
		assertThat(S10Number.checkDigitOf(serial)).isEqualTo(expected);
	}

	@Test
	void parsesIntoItsParts() {
		AwbNumber number = AwbNumber.parse("RR123456785RO");

		assertThat(number).isEqualTo(new S10Number("RR", "12345678", 5, "RO"));
		assertThat(number.code()).isEqualTo("RR123456785RO");
		assertThat(number).hasToString("RR123456785RO");
	}

	@ParameterizedTest
	@ValueSource(strings = { "rr123456785ro", "RR 123 456 785 RO", " RR123456785RO\t", "Rr 12345678 5 rO" })
	void forgivesCaseAndWhitespace(String input) {
		assertThat(AwbNumber.parse(input).code()).isEqualTo("RR123456785RO");
	}

	@Test
	void acceptsOtherOperatorsNumbers() {
		assertThat(AwbNumber.parse("CP473124829US").code()).isEqualTo("CP473124829US");
	}

	@ParameterizedTest
	@ValueSource(strings = { "RR123456784RO", // wrong check digit
			"RR12345678RO", // too short
			"RR1234567855RO", // too long
			"R1123456785RO", // digit in the indicator
			"RR123456785R0", // digit in the country
			"RR-123-456-785-RO", // only whitespace is forgiven
			"RR12345678٥RO", // Arabic-Indic five
			"RRI23456785RO", // letter in the serial
			"AB12345678901", // legacy shape: 2 letters, 11 digits
			"" })
	void rejectsMalformedNumbers(String input) {
		assertThatThrownBy(() -> AwbNumber.parse(input)).isInstanceOf(InvalidAwbNumberException.class);
	}

	@ParameterizedTest
	@NullSource
	void rejectsNull(String input) {
		assertThatThrownBy(() -> AwbNumber.parse(input)).isInstanceOf(InvalidAwbNumberException.class);
	}

	@Test
	void rejectsOverlongInputBeforeNormalizing() {
		String padded = "RR123456785RO" + " ".repeat(AwbNumber.MAX_INPUT_LENGTH);

		assertThatThrownBy(() -> AwbNumber.parse(padded)).isInstanceOf(InvalidAwbNumberException.class);
	}

	@Test
	void issuesWithTheCheckDigitComputed() {
		S10Number number = S10Number.of("PA", "00000001", "RO");

		assertThat(number.code()).isEqualTo("PA000000014RO");
		assertThat(AwbNumber.parse(number.code())).isEqualTo(number);
	}

	@Test
	void cannotBeBuiltWithAWrongCheckDigit() {
		assertThatThrownBy(() -> new S10Number("RR", "12345678", 4, "RO"))
			.isInstanceOf(InvalidAwbNumberException.class);
	}

}
