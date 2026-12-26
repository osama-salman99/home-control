package work.osmosis.homecontrol.notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.placement.Placements;

/** The monthly reminder: once, a month after the last walk, by day, and never for a home that was never calibrated. */
class CalibrationReminderTest {

    @TempDir
    Path dir;

    final Placements placements = new Placements(new ObjectMapper(), "");
    // 11:00 in the example home's time zone.
    Instant now = Instant.parse("2026-10-30T10:00:00Z");

    CalibrationReminder reminder() {
        return new CalibrationReminder(placements, mock(WebPush.class), mock(Ntfy.class), dir.resolve("reminder.json"), () -> now);
    }

    void walked() {
        placements.walked(now.toEpochMilli(), null, 0, 0, Map.of());
    }

    @Test
    void remindsOnceAMonthAfterTheLastWalk() {
        CalibrationReminder r = reminder();
        assertThat(r.due()).as("never calibrated").isFalse();
        walked();
        now = now.plus(Duration.ofDays(29));
        assertThat(r.due()).isFalse();
        now = now.plus(Duration.ofDays(1));
        assertThat(r.due()).isTrue();
        assertThat(r.due()).as("already reminded").isFalse();
        // Nobody walked: once more a month on. A restart in between does not remind again.
        now = now.plus(Duration.ofDays(15));
        assertThat(reminder().due()).isFalse();
        now = now.plus(Duration.ofDays(15));
        assertThat(reminder().due()).isTrue();
    }

    @Test
    void aWalkStartsTheMonthAgain() {
        CalibrationReminder r = reminder();
        walked();
        now = now.plus(Duration.ofDays(31));
        assertThat(r.due()).isTrue();
        now = now.plus(Duration.ofDays(2));
        walked();
        now = now.plus(Duration.ofDays(29));
        assertThat(r.due()).isFalse();
        now = now.plus(Duration.ofDays(1));
        assertThat(r.due()).isTrue();
    }

    @Test
    void waitsForTheDay() {
        CalibrationReminder r = reminder();
        walked();
        // 23:00 at home a month on: tomorrow morning will do.
        now = now.plus(Duration.ofDays(30)).plus(Duration.ofHours(12));
        assertThat(r.due()).isFalse();
        now = now.plus(Duration.ofHours(11));
        assertThat(r.due()).isTrue();
    }
}
