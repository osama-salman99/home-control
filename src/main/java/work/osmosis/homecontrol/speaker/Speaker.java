package work.osmosis.homecontrol.speaker;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The speaker as the Pi last reported it. {@code available} is false while the Pi's speaker bridge isn't
 * running or the Pi can't be reached; {@code on} is the speaker's own on/off, whichever device plays on it;
 * {@code elsewhere} means on but playing from another device (a phone), so its volume is that device's to
 * set; battery and volume are 0-100, or null when not known; {@code error} is why the last command didn't
 * work.
 */
public record Speaker(boolean available, String name, boolean on, boolean elsewhere, Integer battery, Integer volume,
                      String error) {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Reads the bridge's report; anything it can't read counts as no bridge. */
    public static Speaker parse(byte[] payload) {
        try {
            JsonNode n = JSON.readTree(payload);
            if (!n.path("available").asBoolean(false)) {
                return new Speaker(false, null, false, false, null, null, null);
            }
            return new Speaker(true, n.path("name").isString() ? n.path("name").asString() : null,
                    n.path("on").asBoolean(false), n.path("on").asBoolean(false) && n.path("elsewhere").asBoolean(false),
                    percent(n.path("battery")), percent(n.path("volume")),
                    n.path("error").isString() ? n.path("error").asString() : null);
        } catch (JacksonException e) {
            return new Speaker(false, null, false, false, null, null, null);
        }
    }

    private static Integer percent(JsonNode n) {
        return n.isNumber() ? Math.max(0, Math.min(100, n.asInt())) : null;
    }

    /** The same speaker, while the Pi can't be heard. */
    public Speaker unreachable() {
        return new Speaker(false, name, false, false, null, null, null);
    }
}
