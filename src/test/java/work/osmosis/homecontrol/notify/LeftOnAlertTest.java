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
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.HomePresence;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.MoreSensors;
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
        HomePresence home = new HomePresence(new MoreSensors(radar, new Sensors(radar), new History("", 7), "", "", 1, 1, Standby.alone()));
        return new LeftOnAlert(home, new Lights(bulbs, 30, 10), new Speakers(speaker), push, ntfy,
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
    void someoneSeenOnlyByTheBedroomSensorIsHome() {
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        radar.someone(false);
        radar.bedroom("online", true);
        after(Duration.ofHours(3), a);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        assertThat(a.told()).isFalse();
        // They leave: the hour counts from then.
        radar.bedroom("online", false);
        after(Duration.ofMinutes(59), a);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        after(Duration.ofMinutes(1), a);
        verify(push).send("Kitchen is still on", "Nobody has been seen at home for an hour.", "/", "left-on");
    }

    @Test
    void aBedroomSensorThatIsNotAnsweringRulesNobodyOut() {
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        radar.someone(false);
        radar.bedroom("online", false);
        after(Duration.ofMinutes(30), a);
        radar.bedroom("offline", false);
        after(Duration.ofHours(2), a);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        radar.bedroom("online", false);
        after(Duration.ofMinutes(59), a);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        after(Duration.ofMinutes(1), a);
        verify(push, times(1)).send(anyString(), anyString(), anyString(), anyString());
    }

    /** The alert used to stay silent for good with nothing to show why. */
    @Test
    void aSensorNeverHeardKeepsItSilentAndIsNamed() {
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        List<String> heard = new ArrayList<>();
        a.listen(() -> heard.add(a.settings().cannotTell()));
        radar.bedroom = new LivingSensor();
        radar.someone(false);
        after(Duration.ofMinutes(59), a);
        assertThat(a.settings().cannotTell()).as("not for the whole wait yet").isNull();
        after(Duration.ofMinutes(1), a);
        after(Duration.ofHours(5), a);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        assertThat(heard).as("said once").containsExactly("Can't tell if anyone is home: sensor 2 is not answering");

        // Someone seen: nothing to tell, so nothing in the way. Then the sensor speaks up: an hour from there it tells.
        radar.someone(true);
        assertThat(a.settings().cannotTell()).isNull();
        radar.someone(false);
        radar.bedroom("online", false);
        after(Duration.ofMinutes(60), a);
        verify(push).send("Kitchen is still on", "Nobody has been seen at home for an hour.", "/", "left-on");
        assertThat(a.settings().cannotTell()).isNull();
    }

    @Test
    void withNothingOnASilentSensorIsNoMatter() {
        LeftOnAlert a = alert();
        radar.someone(false);
        radar.bedroom("offline", false);
        after(Duration.ofHours(5), a);
        assertThat(a.settings().cannotTell()).isNull();
        bulbs.on.add("Kitchen 1");
        a.set(new LeftOnAlert.Request(0));
        after(Duration.ofHours(5), a);
        assertThat(a.settings().cannotTell()).as("switched off by the owner").isNull();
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
        /** A second sensor, in the bedroom, once it has said anything. */
        LivingSensor bedroom;
        final List<java.util.function.IntConsumer> moreWatchers = new ArrayList<>();

        @Override
        public List<Integer> more() {
            return bedroom == null ? List.of() : List.of(2);
        }

        @Override
        public Reading more(int number) {
            return bedroom == null ? null : bedroom.reading();
        }

        @Override
        public void watchMore(java.util.function.IntConsumer onReading) {
            moreWatchers.add(onReading);
        }

        void bedroom(String status, boolean there) {
            if (bedroom == null) {
                bedroom = new LivingSensor();
            }
            bedroom.accept("status", status.getBytes(StandardCharsets.UTF_8));
            // A sensor that went away says nothing more: a reading would count as hearing from it again.
            if (status.equals("online")) {
                bedroom.accept("binary_sensor/ld2450_presence/state", (there ? "ON" : "OFF").getBytes(StandardCharsets.UTF_8));
                bedroom.accept("binary_sensor/ld2412_presence/state", (there ? "ON" : "OFF").getBytes(StandardCharsets.UTF_8));
            }
            moreWatchers.forEach(w -> w.accept(2));
        }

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

    /** After a start each sensor speaks in turn, then each bulb: the hour was forgotten the moment the first one did. */
    @Test
    void theHourGoesOnWhileTheSensorsAndBulbsSpeakUpAfterARestart() {
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        radar.someone(false);
        radar.bedroom("online", false);
        after(Duration.ofMinutes(40), a);

        radar.bedroom = new LivingSensor();
        bulbs.on.clear();
        LeftOnAlert b = alert();
        radar.someone(false);
        radar.bedroom("online", false);
        after(Duration.ofSeconds(30), b);
        bulbs.on.add("Kitchen 1");
        after(Duration.ofSeconds(30), b);
        after(Duration.ofMinutes(19), b);
        verify(push).send("Kitchen is still on", "Nobody has been seen at home for an hour.", "/", "left-on");

        // Told already, and not told again by the next copy; a sensor that stays silent still counts for nobody ruled out.
        radar.bedroom = new LivingSensor();
        LeftOnAlert c = alert();
        radar.someone(false);
        assertThat(c.told()).isTrue();
        after(Duration.ofMinutes(3), c);
        assertThat(c.told()).isFalse();
        verify(push, times(1)).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void whyItCannotTellIsStillSaidAfterARestart() {
        bulbs.on.add("Kitchen 1");
        LeftOnAlert a = alert();
        radar.bedroom = new LivingSensor();
        radar.someone(false);
        after(Duration.ofMinutes(40), a);

        // The wait goes on over a restart, and what came of it is there at once after the next one.
        LeftOnAlert b = alert();
        after(Duration.ofMinutes(20), b);
        String why = "Can't tell if anyone is home: sensor 2 is not answering";
        assertThat(b.settings().cannotTell()).isEqualTo(why);
        LeftOnAlert c = alert();
        assertThat(c.settings().cannotTell()).isEqualTo(why);
        radar.bedroom("online", false);
        assertThat(c.settings().cannotTell()).isNull();
    }

    @Test
    void aNotificationOnItsWayIsSentBeforeTheAppStops() {
        java.util.concurrent.ExecutorService sender = java.util.concurrent.Executors.newSingleThreadExecutor();
        List<String> sent = new ArrayList<>();
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenAnswer(i -> {
            Thread.sleep(300);
            return sent.add(i.getArgument(0));
        });
        bulbs.on.add("Kitchen 1");
        HomePresence home = new HomePresence(new MoreSensors(radar, new Sensors(radar), new History("", 7), "", "", 1, 1, Standby.alone()));
        LeftOnAlert a = new LeftOnAlert(home, new Lights(bulbs, 30, 10), new Speakers(speaker), push, ntfy,
                dir.resolve("left-on.json"), () -> now, sender);
        radar.someone(false);
        after(Duration.ofMinutes(60), a);
        a.stop();
        assertThat(sent).containsExactly("Kitchen is still on");
    }
}
