package work.osmosis.homecontrol.speaker;

import work.osmosis.homecontrol.Numbers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The speaker as the Pi last reported it. {@code available} is false while the Pi's speaker bridge isn't
 * running or the Pi can't be reached; {@code on} is the speaker's own on/off, whichever device plays on it;
 * battery is 0-100, or null when not known; {@code error} is why the last command didn't work.
 */
public record Speaker(boolean available, String name, boolean on, Integer battery, String error) {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Reads the bridge's report; anything it can't read counts as no bridge. */
    public static Speaker parse(byte[] payload) {
        try {
            JsonNode n = JSON.readTree(payload);
            if (!n.path("available").asBoolean(false)) {
                return new Speaker(false, null, false, null, null);
            }
            return new Speaker(true, n.path("name").isString() ? n.path("name").asString() : null,
                    n.path("on").asBoolean(false), percent(n.path("battery")),
                    n.path("error").isString() ? n.path("error").asString() : null);
        } catch (JacksonException e) {
            return new Speaker(false, null, false, null, null);
        }
    }

    private static Integer percent(JsonNode n) {
        Integer v = Numbers.intOf(n);
        return v == null ? null : (Integer) Math.max(0, Math.min(100, v));
    }

    /** The same speaker, while the Pi can't be heard. */
    public Speaker unreachable() {
        return new Speaker(false, name, false, null, null);
    }
}
