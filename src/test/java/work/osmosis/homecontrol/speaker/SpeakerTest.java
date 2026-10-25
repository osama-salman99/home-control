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
        Speaker s = read("{\"available\": true, \"name\": \"Speaker\", \"on\": true, \"battery\": 64, \"volume\": 35, \"error\": null}");
        assertThat(s).isEqualTo(new Speaker(true, "Speaker", true, false, 64, 35, null));
        // Its last will, said by the hub when the bridge goes away.
        assertThat(read("{\"available\": false}").available()).isFalse();
        assertThat(read("not json").available()).isFalse();
        // Off: nothing known about battery or volume; numbers out of range are held to 0-100.
        assertThat(read("{\"available\": true, \"on\": false, \"volume\": null, \"battery\": 140}"))
                .isEqualTo(new Speaker(true, null, false, false, 100, null, null));
    }

    @Test
    void playingFromAPhoneIsOnButItsVolumeIsThePhones() {
        Speaker s = read("{\"available\": true, \"on\": true, \"elsewhere\": true, \"battery\": 63, \"volume\": null}");
        assertThat(s).isEqualTo(new Speaker(true, null, true, true, 63, null, null));
        // An older bridge says nothing about it; and an off speaker plays from nowhere.
        assertThat(read("{\"available\": true, \"on\": true}").elsewhere()).isFalse();
        assertThat(read("{\"available\": true, \"on\": false, \"elsewhere\": true}").elsewhere()).isFalse();

        Fake f = new Fake();
        f.speaker = s;
        Speakers speakers = new Speakers(f);
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request(null, 40)))
                .isInstanceOf(Speakers.Refused.class).hasMessageContaining("device that's playing");
        // Switching off still works: the speaker takes that from the Pi whoever is playing.
        speakers.apply(new Speakers.Request("off", null));
        assertThat(f.sent).containsExactly("{\"power\":\"off\"}");
    }

    @Test
    void itCanBeToldWhereToPlayFrom() {
        Fake f = new Fake();
        f.speaker = new Speaker(true, "Speaker", false, false, 64, null, null);
        Speakers speakers = new Speakers(f);
        speakers.apply(new Speakers.Request("on", null, "pi"));
        speakers.apply(new Speakers.Request(null, null, "phone"));
        speakers.apply(new Speakers.Request("on", null, null));
        assertThat(f.sent).containsExactly("{\"power\":\"on\",\"to\":\"pi\"}", "{\"to\":\"phone\"}", "{\"power\":\"on\"}");
        // Nowhere else, never with switching off or a volume, and never nothing at all.
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request(null, null, "tv\"}"))).isInstanceOf(Speakers.Refused.class);
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request("off", null, "pi"))).isInstanceOf(Speakers.Refused.class);
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request(null, 20, "pi"))).isInstanceOf(Speakers.Refused.class);
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request(null, null, null))).isInstanceOf(Speakers.Refused.class);
        assertThat(f.sent).hasSize(3);
    }

    @Test
    void sendsOnlyWhatTheBridgeUnderstands() {
        Fake f = new Fake();
        f.speaker = new Speaker(true, "Speaker", true, false, 64, 35, null);
        Speakers speakers = new Speakers(f);
        speakers.apply(new Speakers.Request("off", null));
        speakers.apply(new Speakers.Request(null, 0));
        speakers.apply(new Speakers.Request(null, 100));
        assertThat(f.sent).containsExactly("{\"power\":\"off\"}", "{\"volume\":0}", "{\"volume\":100}");
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request("on\",\"x\":\"", null)))
                .isInstanceOf(Speakers.Refused.class);
    }

    @Test
    void nothingGoesOutWhileTheSpeakerCantBeReached() {
        Fake f = new Fake();
        Speakers speakers = new Speakers(f);
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request("on", null))).isInstanceOf(IllegalStateException.class);
        f.speaker = new Speaker(true, "Speaker", true, false, 64, 35, null).unreachable();
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request("on", null))).isInstanceOf(IllegalStateException.class);
        assertThat(f.sent).isEmpty();
    }

    @Test
    void aFloodOfCommandsIsCut() {
        Fake f = new Fake();
        f.speaker = new Speaker(true, "Speaker", true, false, 64, 35, null);
        Speakers speakers = new Speakers(f);
        for (int i = 0; i < Speakers.BURST; i++) {
            speakers.apply(new Speakers.Request(null, i));
        }
        assertThatThrownBy(() -> speakers.apply(new Speakers.Request(null, 50))).isInstanceOf(Speakers.Refused.class);
    }
}
