package work.osmosis.homecontrol;

import java.math.BigDecimal;
import java.math.BigInteger;
import tools.jackson.databind.JsonNode;

/**
 * Numbers out of a message from the hub. A device can send anything: a number too large for the type it is read as
 * counts as no number at all, never as an error. (Jackson's own {@code asInt()}, {@code asLong()} and
 * {@code asDouble()} throw on those.)
 */
public final class Numbers {

    private Numbers() {
    }

    /** The number as an int, a fraction dropped; null when it is no number or does not fit. */
    public static Integer intOf(JsonNode n) {
        Long v = longOf(n);
        return v == null || v < Integer.MIN_VALUE || v > Integer.MAX_VALUE ? null : (Integer) v.intValue();
    }

    /** The number as a long, a fraction dropped; null when it is no number or does not fit. */
    public static Long longOf(JsonNode n) {
        if (n == null || !n.isNumber()) {
            return null;
        }
        Number v = n.numberValue();
        if (v instanceof BigInteger b) {
            return b.bitLength() < Long.SIZE ? b.longValue() : null;
        }
        if (v instanceof BigDecimal || v instanceof Double || v instanceof Float) {
            double d = v.doubleValue();
            // Every long between these two is exact as a double; nothing a device measures comes near them.
            return Double.isFinite(d) && Math.abs(d) < (double) (1L << 53) ? (Long) (long) d : null;
        }
        return v.longValue();
    }

    /** The number as a double; null when it is no number or beyond what a double holds. */
    public static Double doubleOf(JsonNode n) {
        if (n == null || !n.isNumber()) {
            return null;
        }
        double d = n.numberValue().doubleValue();
        return Double.isFinite(d) ? d : null;
    }
}
