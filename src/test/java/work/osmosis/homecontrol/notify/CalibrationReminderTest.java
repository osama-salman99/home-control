package work.osmosis.homecontrol.notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
    /** Whether the nightly look says the sensors have come to disagree. */
    boolean disagree;
    /** The sensors the last walk found to have been moved or turned. */
    List<Integer> moved = List.of();

    CalibrationReminder reminder() {
        return new CalibrationReminder(placements, () -> disagree, () -> moved, mock(WebPush.class), mock(Ntfy.class), dir.resolve("reminder.json"), () -> now);
    }

    void walked() {
        placements.walked(now.toEpochMilli(), null, 0, 0, Map.of());
    }

    @Test
    void remindsOnceAMonthAfterTheLastWalk() {
        CalibrationReminder r = reminder();
        assertThat(r.due()).as("never calibrated").isNull();
        walked();
        now = now.plus(Duration.ofDays(29));
        assertThat(r.due()).isNull();
        now = now.plus(Duration.ofDays(1));
        assertThat(r.due()).isEqualTo(CalibrationReminder.Why.MONTH);
        assertThat(r.due()).as("already reminded").isNull();
        // Nobody walked: once more a month on. A restart in between does not remind again.
        now = now.plus(Duration.ofDays(15));
        assertThat(reminder().due()).isNull();
        now = now.plus(Duration.ofDays(15));
        assertThat(reminder().due()).isEqualTo(CalibrationReminder.Why.MONTH);
    }

    @Test
    void aWalkStartsTheMonthAgain() {
        CalibrationReminder r = reminder();
        walked();
        now = now.plus(Duration.ofDays(31));
        assertThat(r.due()).isEqualTo(CalibrationReminder.Why.MONTH);
        now = now.plus(Duration.ofDays(2));
        walked();
        now = now.plus(Duration.ofDays(29));
        assertThat(r.due()).isNull();
        now = now.plus(Duration.ofDays(1));
        assertThat(r.due()).isEqualTo(CalibrationReminder.Why.MONTH);
    }

    @Test
    void sensorsThatDisagreeAreSaidSoonerAndAgainAfterAWeek() {
        CalibrationReminder r = reminder();
        walked();
        now = now.plus(Duration.ofDays(4));
        assertThat(r.due()).isNull();
        disagree = true;
        assertThat(r.due()).isEqualTo(CalibrationReminder.Why.APART);
        now = now.plus(Duration.ofDays(6));
        assertThat(r.due()).as("said this week").isNull();
        now = now.plus(Duration.ofDays(1));
        assertThat(r.due()).isEqualTo(CalibrationReminder.Why.APART);
        // The walk is done: nothing more until a month has gone by.
        disagree = false;
        walked();
        now = now.plus(Duration.ofDays(8));
        assertThat(r.due()).isNull();
    }

    @Test
    void aSensorThatSeemsMovedIsSaidByItsNumber() {
        CalibrationReminder r = reminder();
        walked();
        now = now.plus(Duration.ofDays(1));
        assertThat(r.due()).isNull();
        moved = List.of(2);
        assertThat(r.due()).isEqualTo(CalibrationReminder.Why.APART);
        assertThat(CalibrationReminder.title(moved)).isEqualTo("Sensor 2 seems to have moved or turned");
        assertThat(CalibrationReminder.title(List.of(1, 2))).isEqualTo("Sensor 1 or 2 seems to have moved or turned");
        assertThat(CalibrationReminder.title(List.of())).isEqualTo("A sensor seems to have moved or turned");
    }

    @Test
    void waitsForTheDay() {
        CalibrationReminder r = reminder();
        walked();
        // 23:00 at home a month on: tomorrow morning will do.
        now = now.plus(Duration.ofDays(30)).plus(Duration.ofHours(12));
        assertThat(r.due()).isNull();
        now = now.plus(Duration.ofHours(11));
        assertThat(r.due()).isEqualTo(CalibrationReminder.Why.MONTH);
    }
}
