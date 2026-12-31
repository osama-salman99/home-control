package work.osmosis.homecontrol;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class NumbersTest {

    private static JsonNode json(String s) {
        return new ObjectMapper().readTree(s);
    }

    @Test
    void aNumberThatFitsIsRead() {
        assertThat(Numbers.intOf(json("254"))).isEqualTo(254);
        assertThat(Numbers.intOf(json("-3.7"))).isEqualTo(-3);
        assertThat(Numbers.longOf(json("99999999999"))).isEqualTo(99_999_999_999L);
        assertThat(Numbers.longOf(json("9223372036854775807"))).isEqualTo(Long.MAX_VALUE);
        assertThat(Numbers.doubleOf(json("0.3127"))).isEqualTo(0.3127);
        assertThat(Numbers.doubleOf(json("7"))).isEqualTo(7.0);
    }

    /** Too large for the type, or no number at all: nothing, and nothing thrown. */
    @Test
    void aNumberThatDoesNotFitIsNoNumber() {
        String huge = "9".repeat(330);
        assertThat(Numbers.intOf(json("99999999999"))).isNull();
        assertThat(Numbers.intOf(json("1e300"))).isNull();
        assertThat(Numbers.intOf(json(huge))).isNull();
        assertThat(Numbers.longOf(json("99999999999999999999"))).isNull();
        assertThat(Numbers.longOf(json("1e300"))).isNull();
        assertThat(Numbers.longOf(json(huge))).isNull();
        assertThat(Numbers.doubleOf(json(huge))).isNull();
        assertThat(Numbers.doubleOf(json("1e999"))).isNull();
        for (String other : new String[] {"\"12\"", "null", "true", "[1]", "{}"}) {
            assertThat(Numbers.intOf(json(other))).isNull();
            assertThat(Numbers.longOf(json(other))).isNull();
            assertThat(Numbers.doubleOf(json(other))).isNull();
        }
        assertThat(Numbers.intOf(json("{}").path("missing"))).isNull();
        assertThat(Numbers.intOf(null)).isNull();
    }
}
