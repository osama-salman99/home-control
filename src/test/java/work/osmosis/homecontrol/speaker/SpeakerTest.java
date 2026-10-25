package work.osmosis.homecontrol.speaker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SpeakerTest {

    static Speaker read(String json) {
        return Speaker.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    static class Fake implements SpeakerGateway {
        Speaker speaker;
        final List<String> sent = new ArrayList<>();

        @Override
        public Speaker speaker() {
            return speaker;
        }

        @Override
        public void command(String json) {
            sent.add(json);
        }

        @Override
        public void listen(Runnable onChange) {
        }
    }

    @Test
    void readsTheBridgesReport() {
        Speaker s = read("{\"available\": true, \"name\": \"Speaker\", \"on\": true, \"battery\": 64, \"error\": null}");
        assertThat(s).isEqualTo(new Speaker(true, "Speaker", true, 64, null));
        // Its last will, said by the hub when the bridge goes away.
        assertThat(read("{\"available\": false}").available()).isFalse();
        assertThat(read("not json").available()).isFalse();
        // An older bridge's extra fields mean nothing now; numbers out of range are held to 0-100.
        assertThat(read("{\"available\": true, \"on\": false, \"volume\": 35, \"elsewhere\": true, \"battery\": 140}"))
                .isEqualTo(new Speaker(true, null, false, 100, null));
    }

    @Test
    void sendsOnlyOnOrOff() {
        Fake f = new Fake();
        f.speaker = new Speaker(true, "Speaker", true, 64, null);
        Speakers speakers = new Speakers(f);
        speakers.apply(new Speakers.Request("off"));
        speakers.apply(new Speakers.Request("on"));
        assertThat(f.sent).containsExactly("{\"power\":\"off\"}", "{\"power\":\"on\"}");
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request("on\",\"x\":\"")))
                .isInstanceOf(Speakers.Refused.class);
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request(null))).isInstanceOf(Speakers.Refused.class);
        assertThat(f.sent).hasSize(2);
    }

    @Test
    void nothingGoesOutWhileTheSpeakerCantBeReached() {
        Fake f = new Fake();
        Speakers speakers = new Speakers(f);
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request("on"))).isInstanceOf(IllegalStateException.class);
        f.speaker = new Speaker(true, "Speaker", true, 64, null).unreachable();
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request("on"))).isInstanceOf(IllegalStateException.class);
        assertThat(f.sent).isEmpty();
    }

    @Test
    void aFloodOfCommandsIsCut() {
        Fake f = new Fake();
        f.speaker = new Speaker(true, "Speaker", true, 64, null);
        Speakers speakers = new Speakers(f);
        for (int i = 0; i < Speakers.BURST; i++) {
            speakers.apply(new Speakers.Request(i % 2 == 0 ? "off" : "on"));
        }
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request("off"))).isInstanceOf(Speakers.Refused.class);
    }
}
