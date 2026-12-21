package works.bosk.boson.codec.io;

import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UtilTest {

	@Test
	void fastIsWhitespace_matchesWhitespaceCharacters() {
		for (int codePoint: probeCodePoints()) {
			boolean expected = codePoint == 0x20 || codePoint == 0x0A || codePoint == 0x0D || codePoint == 0x09;
			assertEquals(expected, Util.fast_isWhitespace(codePoint), "fast_isWhitespace(" + codePoint + ")");
		}
	}

	@Test
	void fastIsInsignificant_matchesInsignificantCharacters() {
		for (int codePoint: probeCodePoints()) {
			boolean expected = codePoint == 0x20 || codePoint == 0x0A || codePoint == 0x0D || codePoint == 0x09
				|| codePoint == ',' || codePoint == ':';
			assertEquals(expected, Util.fast_isInsignificant(codePoint), "fast_isInsignificant(" + codePoint + ")");
		}
	}

	private static int[] probeCodePoints() {
		return IntStream.concat(IntStream.range(-2, 130),
			IntStream.of(0x10000, Integer.MAX_VALUE, Integer.MIN_VALUE)).toArray();
	}

	@ParameterizedTest
	@ValueSource(strings = {"-128", "-1", "0", "1", "127"})
	void parseByte_acceptsFullRange(String text) {
		assertEquals(Byte.parseByte(text), Util.parseByte(text));
	}

	@ParameterizedTest
	@ValueSource(strings = {"-129", "128"})
	void parseByte_rejectsOutOfRange(String text) {
		assertThrows(NumberFormatException.class, () -> Util.parseByte(text));
	}

	@ParameterizedTest
	@ValueSource(strings = {"-32768", "-1", "0", "1", "32767"})
	void parseShort_acceptsFullRange(String text) {
		assertEquals(Short.parseShort(text), Util.parseShort(text));
	}

	@ParameterizedTest
	@ValueSource(strings = {"-32769", "32768"})
	void parseShort_rejectsOutOfRange(String text) {
		assertThrows(NumberFormatException.class, () -> Util.parseShort(text));
	}

}
