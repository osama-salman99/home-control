package work.osmosis.homecontrol.notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.lights.Change;
import work.osmosis.homecontrol.lights.House;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.LightGateway;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Link;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.SensorGateway;
import work.osmosis.homecontrol.sensor.Sensors;
import work.osmosis.homecontrol.speaker.Speaker;
import work.osmosis.homecontrol.speaker.SpeakerGateway;
import work.osmosis.homecontrol.speaker.Speakers;

/** Something left on in an empty home: told once after the wait, whether or not the lights follow the sensor. */
class LeftOnAlertTest {

    @TempDir
    Path dir;

    final Radar radar = new Radar();
    final Bulbs bulbs = new Bulbs();
    final Box speaker = new Box();
    final WebPush push = mock(WebPush.class);
    final Ntfy ntfy = mock(Ntfy.class);
    Instant now = Instant.parse("2026-11-02T09:00:00Z");

    @BeforeEach
    void pushWorks() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
    }

    LeftOnAlert alert() {
        return new LeftOnAlert(new Sensors(radar), new Lights(bulbs, 30, 10), new Speakers(speaker), push, ntfy,
                dir.resolve("left-on.json"), () -> now, Runnable::run);
    }

    void after(Duration d, LeftOnAlert a) {
        now = now.plus(d);
        a.check();
    }

    @Test
    void aLightOnAfterAnHourWithNobodySeenIsToldOnce() {
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        radar.someone(true);
        radar.someone(false);
        after(Duration.ofMinutes(59), a);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());

        after(Duration.ofMinutes(1), a);
        verify(push).send("Kitchen is still on", "Nobody has been seen at home for an hour.", "/", "left-on");
        after(Duration.ofMinutes(30), a);
        verify(push, times(1)).send(anyString(), anyString(), anyString(), anyString());
        assertThat(a.told()).isTrue();
    }

    @Test
    void thePublicFallbackNeverSaysTheHomeIsEmpty() {
        // ntfy topics can be read by anyone who guesses the name: "nobody at home" must never go there.
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(false);
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        radar.someone(false);
        after(Duration.ofMinutes(60), a);
        org.mockito.ArgumentCaptor<String> title = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<String> body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(ntfy).send(title.capture(), body.capture(), anyString());
        assertThat(title.getValue() + " " + body.getValue()).doesNotContainIgnoringCase("nobody")
                .doesNotContainIgnoringCase("still on").doesNotContainIgnoringCase("kitchen");
    }

    @Test
    void aLightSwitchedOnWhileAwayGetsTheWholeWait() {
        // A room switched on from the phone after five hours away was told about at once.
        LeftOnAlert a = alert();
        radar.someone(false);
        after(Duration.ofMinutes(1), a);
        after(Duration.ofHours(5), a);
        bulbs.on.add("Living room 1");
        after(Duration.ofSeconds(30), a);
        after(Duration.ofMinutes(59), a);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());

        after(Duration.ofMinutes(1), a);
        verify(push).send("Living room is still on", "Nobody has been seen at home for 6 hours and 1 minutes.", "/", "left-on");
    }

    @Test
    void onlyWhatHasWaitedLongEnoughIsNamed() {
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        radar.someone(false);
        after(Duration.ofMinutes(40), a);
        bulbs.on.add("Living room 1");
        after(Duration.ofMinutes(20), a);
        verify(push).send("Kitchen is still on", "Nobody has been seen at home for an hour.", "/", "left-on");
    }

    @Test
    void aDeployKeepsWhenEachLightCameOn() {
        LeftOnAlert a = alert();
        radar.someone(false);
        after(Duration.ofMinutes(1), a);
        after(Duration.ofHours(2), a);
        bulbs.on.add("Kitchen 1");
        after(Duration.ofSeconds(30), a);
        LeftOnAlert b = alert();
        after(Duration.ofMinutes(59), b);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        after(Duration.ofMinutes(1), b);
        verify(push).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void namesEveryRoomAndTheSpeaker() {
        bulbs.on.addAll(List.of("Kitchen 1", "Living room 2", "Hall"));
        speaker.on = true;
        LeftOnAlert a = alert();
        radar.someone(false);
        after(Duration.ofMinutes(75), a);
        verify(push).send("Living room, Kitchen, Hall and the speaker are still on",
                "Nobody has been seen at home for an hour and 15 minutes.", "/", "left-on");
    }

    @Test
    void someoneSeenStartsTheHourAgain() {
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        radar.someone(false);
        after(Duration.ofMinutes(50), a);
        radar.someone(true);
        radar.someone(false);
        after(Duration.ofMinutes(50), a);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        after(Duration.ofMinutes(10), a);
        verify(push).send(anyString(), anyString(), anyString(), anyString());

        // Back home and out again: a new empty spell is told again.
        radar.someone(true);
        radar.someone(false);
        after(Duration.ofMinutes(60), a);
        verify(push, times(2)).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void nothingOnNothingSaid() {
        bulbs.on.add("Kitchen 1");
        bulbs.offline.add("Kitchen 1");
        LeftOnAlert a = alert();
        radar.someone(false);
        after(Duration.ofHours(3), a);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aSensorThatIsNotAnsweringRulesNobodyOut() {
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        radar.someone(false);
        after(Duration.ofMinutes(50), a);
        radar.offline();
        after(Duration.ofMinutes(20), a);
        radar.online();
        after(Duration.ofMinutes(50), a);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aDeployNeitherRestartsTheHourNorTellsTwice() {
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        radar.someone(false);
        after(Duration.ofMinutes(40), a);

        LeftOnAlert b = alert();
        after(Duration.ofMinutes(20), b);
        verify(push).send(anyString(), anyString(), anyString(), anyString());

        LeftOnAlert c = alert();
        after(Duration.ofMinutes(10), c);
        verify(push, times(1)).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void theWaitIsPickedOnThePageAndKept() {
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        a.set(new LeftOnAlert.Request(30));
        assertThat(alert().settings().afterMinutes()).isEqualTo(30);
        radar.someone(false);
        after(Duration.ofMinutes(30), a);
        verify(push).send("Kitchen is still on", "Nobody has been seen at home for 30 minutes.", "/", "left-on");

        a.set(new LeftOnAlert.Request(0));
        radar.someone(true);
        radar.someone(false);
        after(Duration.ofHours(5), a);
        verify(push, times(1)).send(anyString(), anyString(), anyString(), anyString());

        assertThatThrownBy(() -> a.set(new LeftOnAlert.Request(2))).isInstanceOf(LeftOnAlert.Refused.class);
        assertThatThrownBy(() -> a.set(new LeftOnAlert.Request(5000))).isInstanceOf(LeftOnAlert.Refused.class);
        assertThatThrownBy(() -> a.set(new LeftOnAlert.Request(null))).isInstanceOf(LeftOnAlert.Refused.class);
    }

    @Test
    void spansReadNaturally() {
        assertThat(LeftOnAlert.span(45)).isEqualTo("45 minutes");
        assertThat(LeftOnAlert.span(60)).isEqualTo("an hour");
        assertThat(LeftOnAlert.span(120)).isEqualTo("2 hours");
        assertThat(LeftOnAlert.span(150)).isEqualTo("2 hours and 30 minutes");
    }

    /** The sensor, with only presence and its connection. */
    static class Radar implements SensorGateway {
        final LivingSensor sensor = new LivingSensor();
        final List<Runnable> watchers = new ArrayList<>();

        Radar() {
            online();
        }

        @Override
        public Reading sensor() {
            return sensor.reading();
        }

        @Override
        public void watch(Runnable onReading) {
            watchers.add(onReading);
        }

        void someone(boolean there) {
            sensor.accept("binary_sensor/ld2450_presence/state", (there ? "ON" : "OFF").getBytes(StandardCharsets.UTF_8));
            sensor.accept("binary_sensor/ld2412_presence/state", (there ? "ON" : "OFF").getBytes(StandardCharsets.UTF_8));
            watchers.forEach(Runnable::run);
        }

        void offline() {
            sensor.accept("status", "offline".getBytes(StandardCharsets.UTF_8));
            watchers.forEach(Runnable::run);
        }

        void online() {
            sensor.accept("status", "online".getBytes(StandardCharsets.UTF_8));
            watchers.forEach(Runnable::run);
        }
    }

    /** Two rooms and a bulb in neither. */
    static class Bulbs implements LightGateway {
        final Set<String> on = new HashSet<>();
        final Set<String> offline = new HashSet<>();

        @Override
        public House house() {
            List<Light> all = List.of("Living room 1", "Living room 2", "Kitchen 1", "Hall").stream()
                    .map(n -> new Light(n, "", "", true, true, true, 153, 556, on.contains(n), 100, 370, "color_temp", "#ffffff",
                            null, null, !offline.contains(n)))
                    .toList();
            return new House(Link.CONNECTED, Instant.EPOCH,
                    List.of(new Room("Living room", List.of("Living room 1", "Living room 2")),
                            new Room("Kitchen", List.of("Kitchen 1"))), all);
        }

        @Override
        public void send(String name, Change change) {
        }

        @Override
        public void listen(Runnable onChange) {
        }
    }

    static class Box implements SpeakerGateway {
        boolean on;

        @Override
        public Speaker speaker() {
            return new Speaker(true, "Speaker", on, 80, null);
        }

        @Override
        public void command(String json) {
        }

        @Override
        public void listen(Runnable onChange) {
        }
    }
}
