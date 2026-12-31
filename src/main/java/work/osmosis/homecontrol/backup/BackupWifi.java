package work.osmosis.homecontrol.backup;

import work.osmosis.homecontrol.Numbers;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The Pi's own Wi-Fi, with a small lights page behind it, for when the internet or this server is gone (see
 * pi/backup-lights). The Pi switches it on by itself then; here the owner reads its name and password, and switches it
 * on for ten minutes so a phone can join once and remember it.
 */
@Service
public class BackupWifi {

    /**
     * @param on     whether the Wi-Fi is on now
     * @param why    "outage" or "try" while it is on, else null
     * @param until  when a try ends, in seconds since 1970; null when there is none
     * @param joined when a phone last joined it, in seconds since 1970; null when none ever has
     */
    public record State(boolean on, String why, Long until, Long joined) {

        private static final ObjectMapper JSON = new ObjectMapper();

        /** What the Pi reports; null for anything that is not such a report. */
        public static State parse(byte[] payload) {
            try {
                JsonNode n = JSON.readTree(payload);
                if (!n.isObject() || !n.path("on").isBoolean()) {
                    return null;
                }
                String why = n.path("why").asString("");
                return new State(n.path("on").booleanValue(), why.equals("outage") || why.equals("try") ? why : null,
                        seconds(n.path("until")), seconds(n.path("joined")));
            } catch (JacksonException e) {
                return null;
            }
        }

        private static Long seconds(JsonNode n) {
            Long v = n.isIntegralNumber() ? Numbers.longOf(n) : null;
            return v != null && v > 0 ? v : null;
        }
    }

    /** What the page shows; everything but the password, which is asked for apart. */
    public record View(String name, State state) {
    }

    private final BackupGateway gateway;
    private final String name;
    private final String password;

    public BackupWifi(BackupGateway gateway, @Value("${home.backup-wifi.name:}") String name,
                      @Value("${home.backup-wifi.password:}") String password) {
        this.gateway = gateway;
        this.name = name.trim();
        this.password = password.trim();
    }

    /** Null when this home has none: no name set, or the Pi never reported it. */
    public View view() {
        State s = gateway.backupWifi();
        return name.isEmpty() || s == null ? null : new View(name, s);
    }

    public String password() {
        return password;
    }

    /** Switches it on for a try, or ends one. */
    public void attempt(boolean on) {
        if (view() == null) {
            throw new IllegalStateException("There is no backup Wi-Fi here");
        }
        gateway.tryBackupWifi(on);
    }
}
