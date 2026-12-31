package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.Reading;

class EyeTest {

    static final Placement HANGS = new Placement(0.4, 0.4, 2.3, 45);
    static final long START = 1_798_700_000_000L;

    /** The tracker has someone straight ahead, {@code y} metres off, in a reading it measured at {@code measured} that got here at {@code heard}. */
    static Reading says(long heard, long measured, double y) {
        List<Integer> quiet = Collections.nCopies(LivingSensor.GATES, 0);
        return new Reading(true, Instant.ofEpochMilli(heard),
                new Reading.Tracker(true, true, false, List.of(new Reading.Target(1, 0.1, y, 1.0, 0.36))),
                new Reading.Range(true, true, false, null, null, 0, 0, 0.75, quiet, quiet), null,
                (double) (heard - measured), Instant.ofEpochMilli(measured));
    }

    static double speed(Eye eye) {
        double[] v = eye.slots[0].pace();
        return Math.hypot(v[0], v[1]);
    }

    /** How fast (m/s) over the floor someone goes who gets from {@code from} to {@code to} metres off the sensor in so many seconds. */
    static double walked(double from, double to, double seconds) {
        double[] a = HANGS.floor(0.1, from), b = HANGS.floor(0.1, to);
        return Math.hypot(b[0] - a[0], b[1] - a[1]) / seconds;
    }

    /**
     * Someone walks away from the sensor, a tenth of a metre further off with every reading. Six readings are held up
     * on the way and get here within 10 ms; the sensor measured them a tenth of a second apart, and that is how they
     * count: going by when they got here, the half metre of the bunch looked walked in no time, and for the next
     * 0.7 s they seemed to go up to 1.7 times as fast as they did.
     */
    @Test
    void readingsHeldUpOnTheWayTellTheSpeedTheyWereMeasuredAt() {
        Eye eye = new Eye(1);
        double y = 2.0;
        eye.take(says(START, START, y), HANGS, FloorPlan.Room.BEDROOM, Instant.ofEpochMilli(START));
        for (int i = 1; i <= 6; i++) {
            y += 0.1;
            long heard = START + 600 + 2 * (i - 1);
            eye.take(says(heard, START + 100 * i, y), HANGS, FloorPlan.Room.BEDROOM, Instant.ofEpochMilli(heard));
        }
        Instant now = Instant.ofEpochMilli(START + 610);
        assertThat(eye.slots[0].movedAt).isEqualTo(Instant.ofEpochMilli(START + 600));
        assertThat(speed(eye)).isCloseTo(walked(2.0, 2.6, 0.6), Offset.offset(0.01));
        for (int i = 7; i <= 13; i++) {
            y += 0.1;
            now = Instant.ofEpochMilli(START + 100 * i);
            eye.take(says(START + 100 * i, START + 100 * i, y), HANGS, FloorPlan.Room.BEDROOM, now);
            assertThat(speed(eye)).as("%d00 ms on", i).isCloseTo(walked(y - 0.7, y, 0.7), Offset.offset(0.01));
        }
        assertThat(eye.slots[0].walking(now)).isTrue();
    }

    /** A spot that changed over a second ago is not moving now, though the reading that says so only got here now. */
    @Test
    void aReadingIsAsOldAsItIsWhenItGetsHere() {
        Eye eye = new Eye(1);
        eye.take(says(START, START, 2.0), HANGS, FloorPlan.Room.BEDROOM, Instant.ofEpochMilli(START));
        eye.take(says(START + 100, START + 100, 2.1), HANGS, FloorPlan.Room.BEDROOM, Instant.ofEpochMilli(START + 100));
        assertThat(eye.slots[0].moving(Instant.ofEpochMilli(START + 100))).isTrue();
        Instant now = Instant.ofEpochMilli(START + 1500);
        eye.take(says(START + 1500, START + 200, 2.2), HANGS, FloorPlan.Room.BEDROOM, now);
        assertThat(eye.slots[0].moving(now)).isFalse();
        // Readings never go back in time: one that says it was measured before the last one counts for that one's moment.
        eye.take(says(START + 1501, START + 150, 2.3), HANGS, FloorPlan.Room.BEDROOM, Instant.ofEpochMilli(START + 1501));
        assertThat(eye.slots[0].movedAt).isEqualTo(Instant.ofEpochMilli(START + 200));
    }
}
