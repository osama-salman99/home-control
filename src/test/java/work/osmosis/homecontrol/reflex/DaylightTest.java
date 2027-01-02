package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.home.Home;

/** The level a room comes on at goes by the time of day, and the rooms that are lit follow it as the day turns. */
class DaylightTest {

    final Reflex reflex = mock(Reflex.class);
    Instant now = at("2026-10-30T16:00");
    Daylight daylight;

    @BeforeEach
    void setUp() {
        when(reflex.known()).thenReturn(true);
        daylight = new Daylight(reflex, new Sun(40.0, -4.0), null, () -> now);
    }

    static Instant at(String local) {
        return java.time.LocalDateTime.parse(local).atZone(Home.zoneId()).toInstant();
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
    void roomsComeOnAtThePartsLevel() {
        assertThat(daylight.level(at("2026-10-30T14:00"))).isEqualTo(new Reflex.Level(254, 366, "full for the day"));
        assertThat(daylight.level(at("2026-10-30T20:00"))).isEqualTo(new Reflex.Level(127, 447, "50% for the evening"));
        assertThat(daylight.level(at("2026-10-31T03:00"))).isEqualTo(new Reflex.Level(13, 500, "5% for the night"));
        daylight.setPlan(new Daylight.Plan(80, null, null, null, null, null));
        assertThat(daylight.level(at("2026-10-30T14:00"))).isEqualTo(new Reflex.Level(203, 366, "80% for the day"));
    }

    @Test
    void theRoomsKeptLitDimSlowlyAsTheEveningAndTheNightStart() {
        // This day the sun sets at 18:16, so the evening starts then, not at five.
        now = at("2026-10-30T18:12");
        daylight.look();
        now = at("2026-10-30T18:13");
        daylight.look();
        verify(reflex, never()).relevel(any(), anyDouble());
        now = at("2026-10-30T18:22");
        daylight.look();
        daylight.look();
        verify(reflex).relevel(new Reflex.Level(127, 447, "50% for the evening"), 30.0);

        now = at("2026-10-31T00:01");
        daylight.look();
        verify(reflex).relevel(new Reflex.Level(13, 500, "5% for the night"), 30.0);

        // Lit at night, a room is not turned up in the morning while someone is in it.
        clearInvocations(reflex);
        now = at("2026-10-31T10:00");
        daylight.look();
        verify(reflex, never()).relevel(any(), anyDouble());
    }

    @Test
    void aTurnDuringARestartIsNotMissed(@TempDir Path dir) {
        Path file = dir.resolve("daylight.json");
        now = at("2026-10-30T23:59");
        new Daylight(reflex, new Sun(40.0, -4.0), file, () -> now).look();
        now = at("2026-10-31T00:01");
        new Daylight(reflex, new Sun(40.0, -4.0), file, () -> now).look();
        verify(reflex).relevel(new Reflex.Level(13, 500, "5% for the night"), 30.0);
    }

    @Test
    void aNewLevelForNowReachesTheLitRoomsAtOnce() {
        now = at("2026-11-04T00:41");
        daylight.setPlan(new Daylight.Plan(null, null, 10, null, null, null));
        verify(reflex).relevel(new Reflex.Level(25, 500, "10% for the night"));

        // Another part's level, or the same level again, changes nothing that is lit now.
        clearInvocations(reflex);
        daylight.setPlan(new Daylight.Plan(60, 40, 10, null, null, null));
        verify(reflex, never()).relevel(any());
    }

    @Test
    void thePlanCanBePickedAndIsKept(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("daylight.json");
        // The day's level was once a share of the brightest the sensor had read: that says nothing of full, so it is not taken over.
        Files.writeString(file, "{\"aimPercent\":90,\"eveningPercent\":80,\"nightPercent\":10,\"eveningFrom\":1020,\"bedtime\":60,"
                + "\"now\":{\"followed\":true,\"handsOff\":false,\"part\":\"NIGHT\"}}");
        Daylight kept = new Daylight(reflex, new Sun(40.0, -4.0), file, () -> now);
        assertThat(kept.plan()).isEqualTo(new Daylight.Plan(100, 80, 10, 1020, 60, Daylight.Part.DAY));
        kept.setPlan(new Daylight.Plan(70, null, 3, null, 23 * 60, null));
        assertThatThrownBy(() -> kept.setPlan(new Daylight.Plan(0, null, null, null, null, null))).isInstanceOf(Daylight.Refused.class);
        assertThatThrownBy(() -> kept.setPlan(new Daylight.Plan(null, 0, null, null, null, null))).isInstanceOf(Daylight.Refused.class);
        assertThatThrownBy(() -> kept.setPlan(new Daylight.Plan(null, null, null, 9 * 60, null, null))).isInstanceOf(Daylight.Refused.class);
        assertThat(new Daylight(reflex, new Sun(40.0, -4.0), file, () -> now).plan())
                .isEqualTo(new Daylight.Plan(70, 80, 3, 1020, 1380, Daylight.Part.DAY));
    }
}
