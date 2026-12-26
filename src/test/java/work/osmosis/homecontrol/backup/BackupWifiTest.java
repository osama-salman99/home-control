package work.osmosis.homecontrol.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import work.osmosis.homecontrol.backup.BackupWifi.State;

class BackupWifiTest {

    private static State parse(String json) {
        return State.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static BackupGateway pi(State state, List<Boolean> asked) {
        return new BackupGateway() {
            @Override
            public State backupWifi() {
                return state;
            }

            @Override
            public void tryBackupWifi(boolean on) {
                asked.add(on);
            }
        };
    }

    @Test
    void readsWhatThePiReports() {
        assertThat(parse("{\"on\": false, \"why\": null, \"until\": null, \"joined\": null}")).isEqualTo(new State(false, null, null, null));
        assertThat(parse("{\"on\": true, \"why\": \"try\", \"until\": 1798306507, \"joined\": 1798300000}"))
                .isEqualTo(new State(true, "try", 1798306507L, 1798300000L));
        assertThat(parse("{\"on\": true, \"why\": \"<b>\", \"until\": \"soon\", \"joined\": -1}")).isEqualTo(new State(true, null, null, null));
    }

    @Test
    void anythingElseIsNoReport() {
        for (String s : List.of("", "{", "[]", "3", "\"on\"", "{\"on\":\"yes\"}")) {
            assertThat(parse(s)).as(s).isNull();
        }
    }

    @Test
    void aHomeWithoutOneShowsNothingAndAsksNothing() {
        List<Boolean> asked = new ArrayList<>();
        State off = new State(false, null, null, null);
        for (BackupWifi w : List.of(new BackupWifi(pi(null, asked), "Lights", "secret"), new BackupWifi(pi(off, asked), "", ""))) {
            assertThat(w.view()).isNull();
            assertThatThrownBy(() -> w.attempt(true)).isInstanceOf(IllegalStateException.class);
        }
        assertThat(asked).isEmpty();
    }

    @Test
    void theViewNeverCarriesThePassword() {
        List<Boolean> asked = new ArrayList<>();
        BackupWifi w = new BackupWifi(pi(new State(false, null, null, 5L), asked), "Lights", "not-for-the-view");
        assertThat(w.view().toString()).contains("Lights").doesNotContain("not-for-the-view");
        w.attempt(true);
        w.attempt(false);
        assertThat(asked).containsExactly(true, false);
    }
}
