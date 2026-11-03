package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Day and night over the example home follow the almanac's sunrise and sunset, which move with the date. */
class SunTest {

    final Sun sun = new Sun(40.0, -4.0);

    boolean day(String at) {
        return sun.isDay(Instant.parse(at));
    }

    @Test
    void midsummerDayRunsFromAboutSevenToTenInTheEvening() {
        // Midsummer: sunrise 06:47, sunset 21:48 summer time (04:47 and 19:48 UTC).
        assertThat(day("2026-06-21T04:41:00Z")).isFalse();
        assertThat(day("2026-06-21T04:53:00Z")).isTrue();
        assertThat(day("2026-06-21T19:42:00Z")).isTrue();
        assertThat(day("2026-06-21T19:54:00Z")).isFalse();
    }

    @Test
    void midwinterDayIsShort() {
        // Midwinter: sunrise 08:34, sunset 17:54 (07:34 and 16:54 UTC).
        assertThat(day("2026-12-21T07:28:00Z")).isFalse();
        assertThat(day("2026-12-21T07:40:00Z")).isTrue();
        assertThat(day("2026-12-21T16:48:00Z")).isTrue();
        assertThat(day("2026-12-21T17:00:00Z")).isFalse();
    }

    @Test
    void middayIsDayAndMidnightIsNight() {
        assertThat(day("2026-11-03T11:40:00Z")).isTrue();
        assertThat(day("2026-11-03T23:00:00Z")).isFalse();
    }
}
