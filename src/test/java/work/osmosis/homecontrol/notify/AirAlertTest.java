package work.osmosis.homecontrol.notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.HomeAir;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.SensorGateway;
import work.osmosis.homecontrol.sensor.Sensors;

/** The CO2 alert: once per stuffy spell, only after a whole minute above the line, and never twice across a restart. */
class AirAlertTest {

    @TempDir
    Path dir;

    final FakeSensor radar = new FakeSensor();
    final MoreSensors sensors = new MoreSensors(radar, new Sensors(radar), new History("", 7),
            "src/test/resources/example/sensor-rooms.json", "", 1, 1, Standby.alone());
    final HomeAir air = new HomeAir(sensors);

    final WebPush push = mock(WebPush.class);
    final Ntfy ntfy = mock(Ntfy.class);
    // 10:00 in the home's time zone (UTC+1): the day, when the phone is told at once.
    Instant now = Instant.parse("2026-10-30T09:00:00Z");

    AirAlert alert() {
        // Sends right away, on the test's thread.
        return new AirAlert(air, push, ntfy, dir.resolve("air-alert.json"), () -> now, Runnable::run);
    }

    void after(Duration d, int co2) {
        now = now.plus(d);
        radar.co2(co2);
    }

    @Test
    void atNightItWaitsForTheMorning() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        now = Instant.parse("2026-11-12T23:30:00Z"); // 00:30 in the home's time
        AirAlert alert = alert();
        after(Duration.ZERO, 900);
        after(Duration.ofMinutes(5), 950);
        after(Duration.ofHours(5), 1000); // 05:35
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());

        now = Instant.parse("2026-11-13T06:00:30Z"); // 07:00 in the home's time, still high
        radar.co2(980);
        verify(push).send("CO2 above 800 ppm", "The living room is at 980 ppm. A window open for a few minutes clears it.", "/", "co2-living_room");
        assertThat(alert.told()).isTrue();
    }

    @Test
    void airThatClearsInTheNightIsNeverMentioned() {
        now = Instant.parse("2026-11-12T23:30:00Z");
        alert();
        after(Duration.ZERO, 900);
        after(Duration.ofMinutes(30), 900);
        after(Duration.ofHours(2), 600);
        now = Instant.parse("2026-11-13T06:30:00Z");
        radar.co2(620);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        verify(ntfy, never()).send(anyString(), anyString(), anyString());
    }

    @Test
    void tellsOnceTheLevelHasStayedHighForAMinute() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        AirAlert alert = alert();

        after(Duration.ZERO, 820);
        after(Duration.ofSeconds(30), 830);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());

        after(Duration.ofSeconds(31), 840);
        verify(push).send("CO2 above 800 ppm", "The living room is at 840 ppm. A window open for a few minutes clears it.", "/", "co2-living_room");
        verify(ntfy, never()).send(anyString(), anyString(), anyString());
        assertThat(alert.told()).isTrue();
    }

    @Test
    void aBriefRiseIsNotTold() {
        alert();
        after(Duration.ZERO, 850);
        after(Duration.ofSeconds(40), 790);
        after(Duration.ofSeconds(40), 810);
        after(Duration.ofSeconds(40), 805);

        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void hoveringAroundTheLineSendsOneNotificationNotMany() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        alert();
        after(Duration.ZERO, 810);
        after(Duration.ofMinutes(2), 820);
        // Dips under 800 but not under 750, then up again for minutes: still the same stuffy spell.
        after(Duration.ofMinutes(1), 780);
        after(Duration.ofMinutes(1), 815);
        after(Duration.ofMinutes(3), 830);
        verify(push, times(1)).send(anyString(), anyString(), anyString(), anyString());

        // Aired: below 750, then stuffy again for a minute — a new spell, told again.
        after(Duration.ofMinutes(5), 700);
        after(Duration.ofMinutes(30), 805);
        after(Duration.ofMinutes(2), 820);
        verify(push, times(2)).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aRestartDuringTheSameSpellSaysNothingNew() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        alert();
        after(Duration.ZERO, 900);
        after(Duration.ofMinutes(2), 910);
        verify(push, times(1)).send(anyString(), anyString(), anyString(), anyString());

        // The new copy after a deploy reads the file and listens too.
        AirAlert again = alert();
        assertThat(again.told()).isTrue();
        after(Duration.ofMinutes(2), 920);
        after(Duration.ofMinutes(2), 930);
        verify(push, times(1)).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void ntfyCarriesItUntilThePhoneHasSignedUp() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(false);
        alert();
        after(Duration.ZERO, 900);
        after(Duration.ofMinutes(2), 900);

        // ntfy topics can be read by anyone who guesses the name: no reading and no room go there.
        verify(ntfy).send(eq("Home Control"), eq("Open the app to see an alert."), anyString());
    }

    @Test
    void aLevelPickedOnThePageMovesTheLineAndIsKept() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        AirAlert alert = alert();
        List<AirAlert.Levels> heard = new ArrayList<>();
        alert.listen(() -> heard.add(alert.levels()));
        alert.set(new AirAlert.Request(1000, 1200));
        assertThat(heard).containsExactly(new AirAlert.Levels(1000, 1200));

        after(Duration.ZERO, 900);
        after(Duration.ofSeconds(70), 950);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        after(Duration.ofSeconds(1), 1010);
        after(Duration.ofSeconds(61), 1020);
        verify(push).send("CO2 above 1000 ppm", "The living room is at 1020 ppm. A window open for a few minutes clears it.", "/", "co2-living_room");

        assertThat(alert().levels()).as("after a restart").isEqualTo(new AirAlert.Levels(1000, 1200));
        assertThatThrownBy(() -> alert.set(new AirAlert.Request(100, null))).isInstanceOf(AirAlert.Refused.class);
        assertThatThrownBy(() -> alert.set(new AirAlert.Request(null, null))).isInstanceOf(AirAlert.Refused.class);
        assertThat(alert.levels()).isEqualTo(new AirAlert.Levels(1000, 1200));
    }

    @Test
    void theStuffiestRoomIsTheOneTold() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        alert();
        radar.bedroom(990);
        after(Duration.ZERO, 600);
        after(Duration.ofMinutes(2), 610);

        verify(push).send("CO2 above 800 ppm", "The bedroom is at 990 ppm. A window open for a few minutes clears it.", "/", "co2-bedroom");
    }

    @Test
    void aSecondRoomGoingStuffyIsToldTooWhileTheFirstStillIs() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        alert();
        radar.bedroom(600);
        after(Duration.ZERO, 900);
        after(Duration.ofSeconds(61), 910);
        verify(push).send("CO2 above 800 ppm", "The living room is at 910 ppm. A window open for a few minutes clears it.", "/", "co2-living_room");

        // Never the stuffiest, so nothing about the whole home changes.
        radar.bedroom(850);
        after(Duration.ofMinutes(20), 910);
        after(Duration.ofSeconds(61), 910);
        verify(push).send("CO2 above 800 ppm", "The bedroom is at 850 ppm. A window open for a few minutes clears it.", "/", "co2-bedroom");
        after(Duration.ofMinutes(30), 920);
        verify(push, times(2)).send(anyString(), anyString(), anyString(), anyString());

        // The bedroom is aired and goes stuffy again, the living room never cleared: only the bedroom is told again.
        radar.bedroom(600);
        after(Duration.ofMinutes(1), 920);
        radar.bedroom(860);
        after(Duration.ofMinutes(30), 920);
        after(Duration.ofSeconds(61), 920);
        verify(push).send("CO2 above 800 ppm", "The bedroom is at 860 ppm. A window open for a few minutes clears it.", "/", "co2-bedroom");
        verify(push, times(3)).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void theMinuteIsOneRoomsOwn() {
        alert();
        radar.bedroom(850);
        after(Duration.ZERO, 600);
        // The bedroom drops as the living room rises: neither has been above the line for a minute.
        radar.bedroom(700);
        after(Duration.ofSeconds(40), 850);
        after(Duration.ofSeconds(30), 850);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void twoRoomsGoingStuffyWithinAMinuteMakeOneNotification() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        alert();
        radar.bedroom(600);
        after(Duration.ZERO, 850);
        radar.bedroom(900);
        after(Duration.ofSeconds(40), 860);
        after(Duration.ofSeconds(30), 870);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        after(Duration.ofSeconds(31), 880);
        verify(push).send("CO2 above 800 ppm",
                "The bedroom is at 900 ppm and the living room is at 880 ppm. A window open in each for a few minutes clears it.", "/", "co2");
        after(Duration.ofMinutes(5), 880);
        verify(push, times(1)).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aRoomIsNotHeldUpByOneThatOnlyBrieflyRose() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        alert();
        radar.bedroom(600);
        after(Duration.ZERO, 850);
        radar.bedroom(900);
        after(Duration.ofSeconds(50), 850);
        radar.bedroom(700);
        after(Duration.ofSeconds(15), 850);
        verify(push).send("CO2 above 800 ppm", "The living room is at 850 ppm. A window open for a few minutes clears it.", "/", "co2-living_room");
    }

    /** Kept before each room was watched on its own: it was about the stuffiest room, and the other one is still to tell. */
    @Test
    void aFileFromBeforeTheRoomsIsPutDownToTheStuffiest() throws Exception {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        java.nio.file.Files.writeString(dir.resolve("air-alert.json"), "{\"told\":true,\"notifyAt\":800,\"stuffyAt\":1000}");
        AirAlert alert = alert();
        after(Duration.ZERO, 850);
        radar.bedroom(950);
        after(Duration.ofSeconds(5), 850);
        assertThat(alert.told()).isTrue();
        after(Duration.ofSeconds(60), 850);
        after(Duration.ofSeconds(1), 850);
        verify(push).send("CO2 above 800 ppm", "The living room is at 850 ppm. A window open for a few minutes clears it.", "/", "co2-living_room");
        after(Duration.ofMinutes(5), 850);
        verify(push, times(1)).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aSensorThatComesBackGetsAWholeMinute() {
        alert();
        after(Duration.ZERO, 900);
        radar.offline();
        after(Duration.ofMinutes(5), 900);
        after(Duration.ofSeconds(50), 900);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void anOfflineSensorCountsForNothing() {
        alert();
        after(Duration.ZERO, 900);
        radar.offline();
        // Still holding its last 900 five minutes on, but the sensor is gone: that figure is stale.
        now = now.plus(Duration.ofMinutes(5));
        radar.offline();

        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        verify(ntfy, never()).send(anyString(), anyString(), anyString());
    }

    static class FakeSensor implements SensorGateway {
        final LivingSensor sensor = new LivingSensor();
        LivingSensor bedroom = new LivingSensor();
        final List<Runnable> watchers = new ArrayList<>();

        @Override
        public Reading sensor() {
            return sensor.reading();
        }

        @Override
        public void watch(Runnable onReading) {
            watchers.add(onReading);
        }

        @Override
        public List<Integer> more() {
            return List.of(2);
        }

        @Override
        public Reading more(int number) {
            return bedroom.reading();
        }

        void bedroom(int ppm) {
            bedroom.accept("status", "online".getBytes(StandardCharsets.UTF_8));
            bedroom.accept("sensor/co2/state", String.valueOf(ppm).getBytes(StandardCharsets.UTF_8));
        }

        void co2(int ppm) {
            sensor.accept("sensor/co2/state", String.valueOf(ppm).getBytes(StandardCharsets.UTF_8));
            watchers.forEach(Runnable::run);
        }

        void offline() {
            sensor.accept("status", "offline".getBytes(StandardCharsets.UTF_8));
            watchers.forEach(Runnable::run);
        }
    }

    /** The next copy of the app, on the same file; the one before hears nothing more. */
    AirAlert restarted() {
        radar.watchers.clear();
        HomeAir heard = new HomeAir(new MoreSensors(radar, new Sensors(radar), new History("", 7),
                "src/test/resources/example/sensor-rooms.json", "", 1, 1, Standby.alone()));
        return new AirAlert(heard, push, ntfy, dir.resolve("air-alert.json"), () -> now, Runnable::run);
    }

    @Test
    void aMinuteThatHadBegunGoesOnAfterARestart() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        alert();
        radar.bedroom(850);
        after(Duration.ZERO, 600);
        after(Duration.ofSeconds(40), 600);

        // The next copy hears the living room first, the bedroom a moment later.
        radar.bedroom = new LivingSensor();
        restarted();
        after(Duration.ofSeconds(10), 600);
        radar.bedroom(860);
        after(Duration.ofSeconds(11), 600);
        verify(push).send("CO2 above 800 ppm", "The bedroom is at 860 ppm. A window open for a few minutes clears it.", "/", "co2-bedroom");
    }

    @Test
    void aMinuteThatBeganLongBeforeTheRestartStartsOver() {
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        alert();
        after(Duration.ZERO, 900);
        restarted();
        after(Duration.ofHours(1), 900);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        after(Duration.ofSeconds(60), 900);
        verify(push, times(1)).send(anyString(), anyString(), anyString(), anyString());
    }
}
