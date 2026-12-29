package work.osmosis.homecontrol.reflex;

import work.osmosis.homecontrol.home.Home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongPredicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.SensorGateway;
import work.osmosis.homecontrol.sensor.Sensors;

/** The living room's lamps keep it at a share of the week's brightest minute, as the sensor reads it, until someone changes them. */
class DaylightTest {

    final FakeSensor radar = new FakeSensor();
    final Sensors sensors = new Sensors(radar);
    final Lights lights = mock(Lights.class);
    final Reflex reflex = mock(Reflex.class);
    final History history = mock(History.class);
    Instant now = Instant.parse("2026-10-30T15:00:00Z");
    boolean someone = true;
    /** Whether the living room follows the sensor. */
    boolean follow = true;
    /** The two living-room bulbs as the house last reported them: on, and at this brightness. */
    boolean on = true;
    int a = 254, b = 254;
    /** What the lamps add to the sensor's reading at full; 0 is a sensor that doesn't see them. */
    double lampLux = 0;
    Daylight daylight;

    @BeforeEach
    void setUp() {
        // Brightest 400 lux held by day (40 by night, which nothing goes by any more).
        when(history.heldMax(eq(History.Air.LIGHT), any())).thenAnswer(i ->
                ((LongPredicate) i.getArgument(1)).test(Instant.parse("2026-10-30T12:00:00Z").toEpochMilli()) ? 400f : 40f);
        when(reflex.known()).thenReturn(true);
        when(reflex.state()).thenAnswer(i -> new Reflex.State(follow, true, 10, true, someone, now, null, null, Map.of(), Map.of(),
                Map.of(Reflex.ROOM, new Reflex.Where(someone, now, false, null, null, null,
                        someone ? "SOMEONE" : "NOBODY", someone ? 1 : 0, null, new Presence.Watch(1, true)))));
        when(lights.view()).thenAnswer(i -> new Lights.View(null, null, List.of(new Room(Reflex.ROOM, List.of("Living room 1", "Living room 2"))),
                List.of(bulb("Living room 1", a), bulb("Living room 2", b)), Map.of()));
        // The bulbs do as they are told.
        when(lights.apply(any(), any())).thenAnswer(i -> {
            Lights.Request r = i.getArgument(0);
            a = b = r.brightness();
            return List.of("Living room 1", "Living room 2");
        });
        daylight = new Daylight(sensors, lights, reflex, history, new Sun(40.0, -4.0), null, () -> now);
    }

    Light bulb(String name, int brightness) {
        return new Light(name, "IKEA", "bulb", true, true, false, 250, 454, on, brightness, 300, "warmth", null, null, null, true);
    }

    /** The sensor reads the daylight, and the lamps' share of what they add at full. */
    void after(Duration d, double daylight) {
        now = now.plus(d);
        radar.light(daylight + lampLux * (a + b) / 2.0 / Daylight.FULL);
    }

    void sentBrightness(int brightness) {
        verify(lights).apply(eq(new Lights.Request(Reflex.ROOM, "room", null, brightness, null, null, 2.0)), any());
    }

    @Test
    void theFirstMoveIsTheShareOfTheAimTheDaylightIsMissing() {
        assertThat(Daylight.target(400, 0)).isEqualTo(254);
        assertThat(Daylight.target(400, 100)).isEqualTo(191);
        assertThat(Daylight.target(400, 200)).isEqualTo(127);
        // Brighter than the aim: the lowest, never off.
        assertThat(Daylight.target(400, 500)).isEqualTo(1);

        // By day the aim is 75% of the brightest 400 lux: 300. 150 lux is half of it missing.
        after(Duration.ZERO, 150);
        sentBrightness(127);
    }

    @Test
    void fromThereTheLampsHeadForTheAimAsTheSensorReadsIt() {
        assertThat(Daylight.towards(100, 300, 290)).isEqualTo(100);
        assertThat(Daylight.towards(100, 300, 250)).isEqualTo(121);
        assertThat(Daylight.towards(100, 300, 0)).isEqualTo(164);
        assertThat(Daylight.towards(100, 300, 330)).isEqualTo(87);
        assertThat(Daylight.towards(250, 300, 0)).isEqualTo(254);
        assertThat(Daylight.towards(5, 300, 900)).isEqualTo(1);
        // At night a few tenths of a lux is as close as the sensor reads.
        assertThat(Daylight.towards(100, 1.6, 1.8)).isEqualTo(100);
        assertThat(Daylight.towards(100, 1.6, 2.0)).isEqualTo(68);

        // The lamps add 200 lux at full to 100 of daylight: the first move leaves the room short, so they go on up.
        lampLux = 200;
        a = b = 1;
        after(Duration.ZERO, 100);
        sentBrightness(169);
        for (int i = 0; i < 10; i++) {
            after(Duration.ofSeconds(11), 100);
        }
        double read = 100 + lampLux * a / Daylight.FULL;
        assertThat(a).isGreaterThan(169);
        assertThat(Math.abs(read - 300) / 300).isLessThanOrEqualTo(Daylight.NEAR);
        // There: nothing more moves.
        clearInvocations(lights);
        after(Duration.ofSeconds(11), 100);
        verify(lights, never()).apply(any(), any());
    }

    @Test
    void eachMoveWaitsForTheSensorToSeeTheLast() {
        after(Duration.ZERO, 150);
        sentBrightness(127);
        clearInvocations(lights);

        after(Duration.ofSeconds(4), 0);
        verify(lights, never()).apply(any(), any());
        after(Duration.ofSeconds(7), 0);
        sentBrightness(191);
    }

    @Test
    void brighterThanTheAimTheyStayAtTheirLowest() {
        after(Duration.ZERO, 500);
        sentBrightness(1);
        clearInvocations(lights);
        after(Duration.ofSeconds(11), 500);
        after(Duration.ofSeconds(11), 500);
        verify(lights, never()).apply(any(), any());
    }

    @Test
    void neverSwitchesTheLampsOn() {
        on = false;
        after(Duration.ZERO, 200);
        after(Duration.ofMinutes(1), 0);
        verify(lights, never()).apply(any(), any());
    }

    @Test
    void aChangeByHandStandsUntilTheRoomEmpties() {
        after(Duration.ZERO, 200);
        sentBrightness(85);
        clearInvocations(lights);

        // Turned up on the page.
        a = b = 220;
        after(Duration.ofMinutes(1), 210);
        assertThat(daylight.handsOff()).isTrue();
        after(Duration.ofMinutes(1), 0);
        after(Duration.ofMinutes(1), 380);
        verify(lights, never()).apply(any(), any());

        // They leave; the next time someone is in, the daylight rules again.
        someone = false;
        after(Duration.ofMinutes(5), 380);
        assertThat(daylight.handsOff()).isFalse();
        someone = true;
        after(Duration.ofMinutes(5), 380);
        sentBrightness(1);
    }

    @Test
    void followingTheSensorAgainUndoesAChangeByHand() {
        after(Duration.ZERO, 200);
        sentBrightness(85);
        clearInvocations(lights);
        a = b = 220;
        after(Duration.ofMinutes(1), 210);
        assertThat(daylight.handsOff()).isTrue();

        // The rule switched off and on again: the daylight rules once more, someone still in the room.
        follow = false;
        after(Duration.ofMinutes(1), 210);
        follow = true;
        after(Duration.ofMinutes(1), 380);
        assertThat(daylight.handsOff()).isFalse();
        sentBrightness(1);
    }

    @Test
    void switchedOffByHandIsAChangeByHandToo() {
        after(Duration.ZERO, 200);
        sentBrightness(85);
        clearInvocations(lights);

        on = false;
        after(Duration.ofMinutes(1), 0);
        on = true;
        after(Duration.ofMinutes(1), 0);
        verify(lights, never()).apply(any(), any());
    }

    @Test
    void bulbsStillFadingAreNotAChangeByHand() {
        after(Duration.ZERO, 200);
        sentBrightness(85);

        // Halfway through the fade, a bulb reports where it has got to.
        a = 180;
        after(Duration.ofSeconds(1), 200);
        assertThat(daylight.handsOff()).isFalse();
        a = 85;
        after(Duration.ofSeconds(15), 200);
        assertThat(daylight.handsOff()).isFalse();
    }

    Daylight.Part partAt(String local) {
        return daylight.part(java.time.LocalDateTime.parse(local).atZone(Home.zoneId()).toInstant());
    }

    @Test
    void theDayRunsToSunsetOrFiveWhicheverIsLaterThenEveningToMidnightThenNightToSunrise() {
        // Midwinter: sunrise 08:34, sunset 17:54.
        assertThat(partAt("2026-12-21T08:00")).isEqualTo(Daylight.Part.NIGHT);
        assertThat(partAt("2026-12-21T09:00")).isEqualTo(Daylight.Part.DAY);
        assertThat(partAt("2026-12-21T17:45")).isEqualTo(Daylight.Part.DAY);
        assertThat(partAt("2026-12-21T18:00")).isEqualTo(Daylight.Part.EVENING);
        assertThat(partAt("2026-12-21T23:59")).isEqualTo(Daylight.Part.EVENING);
        assertThat(partAt("2026-12-22T00:00")).isEqualTo(Daylight.Part.NIGHT);
        // Midsummer: sunrise 06:47, sunset 21:48.
        assertThat(partAt("2026-06-21T06:00")).isEqualTo(Daylight.Part.NIGHT);
        assertThat(partAt("2026-06-21T07:00")).isEqualTo(Daylight.Part.DAY);
        assertThat(partAt("2026-06-21T21:30")).isEqualTo(Daylight.Part.DAY);
        assertThat(partAt("2026-06-21T22:30")).isEqualTo(Daylight.Part.EVENING);
    }

    @Test
    void byDayTheLivingRoomComesOnStraightAtTheDaylightsLevelNotAtFullThenDimmed() {
        // Empty and dark, the sensor reads the daylight alone: 150 lux is half the aim of 300 missing.
        someone = false;
        on = false;
        after(Duration.ZERO, 150);
        assertThat(daylight.arrival(Reflex.ROOM)).isEqualTo(new Reflex.Level(127, 366, "50% for the daylight"));
        // The kitchen has no lamps that follow the daylight.
        assertThat(daylight.arrival("Kitchen")).isEqualTo(new Reflex.Level(254, 366, "full for the day"));

        // It comes on at that level, and nothing moves it again at once: the next move waits for the sensor to see it.
        someone = true;
        on = true;
        a = b = 127;
        after(Duration.ofSeconds(1), 150);
        after(Duration.ofSeconds(5), 150);
        verify(lights, never()).apply(any(), any());
        after(Duration.ofSeconds(6), 150);
        sentBrightness(127 + 64);
    }

    @Test
    void theDaylightsLevelIsReadOnlyWithTheLampsOffAndOnlyByDay() {
        someone = false;
        // Lamps still on (fading out, or on by hand): the reading holds their light too, so a room comes on at full.
        after(Duration.ZERO, 150);
        assertThat(daylight.arrival(Reflex.ROOM).brightness()).isEqualTo(254);
        // A reading gone stale is not taken either.
        on = false;
        after(Duration.ofSeconds(1), 150);
        now = now.plus(Duration.ofMinutes(2));
        assertThat(daylight.arrival(Reflex.ROOM).brightness()).isEqualTo(254);
        // In the evening the evening's level stands.
        now = java.time.LocalDateTime.parse("2026-10-30T20:00").atZone(Home.zoneId()).toInstant();
        after(Duration.ZERO, 0);
        assertThat(daylight.arrival(Reflex.ROOM)).isEqualTo(new Reflex.Level(127, 447, "50% for the evening"));
    }

    @Test
    void roomsComeOnAtThePartsLevel() {
        now = java.time.LocalDateTime.parse("2026-10-30T14:00").atZone(Home.zoneId()).toInstant();
        assertThat(daylight.level(now)).isEqualTo(new Reflex.Level(254, 366, "full for the day"));
        now = java.time.LocalDateTime.parse("2026-10-30T20:00").atZone(Home.zoneId()).toInstant();
        assertThat(daylight.level(now)).isEqualTo(new Reflex.Level(127, 447, "50% for the evening"));
        now = java.time.LocalDateTime.parse("2026-10-31T03:00").atZone(Home.zoneId()).toInstant();
        assertThat(daylight.level(now)).isEqualTo(new Reflex.Level(13, 500, "5% for the night"));
    }

    @Test
    void inTheEveningTheLampsAreLeftAtTheirLevel() {
        now = java.time.LocalDateTime.parse("2026-10-30T23:00").atZone(Home.zoneId()).toInstant();
        a = b = 127;
        after(Duration.ZERO, 15);
        after(Duration.ofSeconds(20), 15);
        verify(lights, never()).apply(any(), any());
    }

    @Test
    void theTurnToEveningDimsTheLivingRoomSlowlyAndBedtimeDimsEveryLitRoom() {
        // This day the sun sets at 18:16, so the evening starts then, not at five.
        now = java.time.LocalDateTime.parse("2026-10-30T18:12").atZone(Home.zoneId()).toInstant();
        after(Duration.ZERO, 0);
        sentBrightness(254);
        clearInvocations(lights);
        after(Duration.ofMinutes(10), 0);
        verify(lights).apply(eq(new Lights.Request(Reflex.ROOM, "room", null, 127, 447, null, 30.0)), any());

        clearInvocations(lights);
        now = java.time.LocalDateTime.parse("2026-10-30T23:59").atZone(Home.zoneId()).toInstant();
        after(Duration.ZERO, 3);
        verify(reflex, never()).relevel(any(), anyDouble());
        after(Duration.ofMinutes(2), 3);
        // Bedtime: the rule dims every room it lit to the night's level, over the evening's slow fade.
        verify(reflex).relevel(new Reflex.Level(13, 500, "5% for the night"), 30.0);
        verify(lights, never()).apply(any(), any());
    }

    /** A scene picked by hand is the person's own; the turn to evening does not dim it into the rule's white. */
    @Test
    void theTurnToEveningLeavesLampsSetByHandAsTheyAre() {
        now = java.time.LocalDateTime.parse("2026-10-30T18:12").atZone(Home.zoneId()).toInstant();
        after(Duration.ZERO, 0);
        clearInvocations(lights);
        when(lights.setByHand(Reflex.ROOM)).thenReturn(true);
        after(Duration.ofMinutes(10), 0);
        verify(lights, never()).apply(any(), any());
    }

    @Test
    void aNewLevelForNowReachesTheLitRoomsAtOnce() {
        now = java.time.LocalDateTime.parse("2026-11-04T00:41").atZone(Home.zoneId()).toInstant();
        daylight.setPlan(new Daylight.Plan(null, null, 10, null, null, null));
        verify(reflex).relevel(new Reflex.Level(25, 500, "10% for the night"));

        // Another part's level, or the same level again, changes nothing that is lit now.
        clearInvocations(reflex);
        daylight.setPlan(new Daylight.Plan(60, 40, 10, null, null, null));
        verify(reflex, never()).relevel(any());
    }

    @Test
    void thePlanCanBePickedAndIsKept(@TempDir Path dir) {
        Path file = dir.resolve("daylight.json");
        Daylight kept = new Daylight(sensors, lights, reflex, history, new Sun(40.0, -4.0), file, () -> now);
        assertThat(kept.plan()).isEqualTo(new Daylight.Plan(75, 50, 5, 1020, 0, Daylight.Part.DAY));
        kept.setPlan(new Daylight.Plan(50, null, 3, null, 23 * 60, null));
        assertThatThrownBy(() -> kept.setPlan(new Daylight.Plan(5, null, null, null, null, null))).isInstanceOf(Daylight.Refused.class);
        assertThatThrownBy(() -> kept.setPlan(new Daylight.Plan(null, 0, null, null, null, null))).isInstanceOf(Daylight.Refused.class);
        assertThatThrownBy(() -> kept.setPlan(new Daylight.Plan(null, null, null, 9 * 60, null, null))).isInstanceOf(Daylight.Refused.class);
        assertThat(new Daylight(sensors, lights, reflex, history, new Sun(40.0, -4.0), file, () -> now).plan())
                .isEqualTo(new Daylight.Plan(50, 50, 3, 1020, 1380, Daylight.Part.DAY));

        // Half the brightest 400 is 200; 100 lux is half of that missing.
        daylight = kept;
        clearInvocations(lights);
        radar.watchers.clear();
        radar.watch(kept::onReading);
        after(Duration.ZERO, 100);
        sentBrightness(127);
    }

    static class FakeSensor implements SensorGateway {
        final LivingSensor sensor = new LivingSensor();
        final List<Runnable> watchers = new ArrayList<>();

        @Override
        public Reading sensor() {
            return sensor.reading();
        }

        @Override
        public void watch(Runnable onReading) {
            watchers.add(onReading);
        }

        void light(double lux) {
            sensor.accept("sensor/ltr390_light/state", String.valueOf(lux).getBytes(StandardCharsets.UTF_8));
            watchers.forEach(Runnable::run);
        }
    }
}
