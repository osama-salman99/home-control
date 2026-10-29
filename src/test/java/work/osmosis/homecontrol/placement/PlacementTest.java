package work.osmosis.homecontrol.placement;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.SensorLog;

class PlacementTest {

    /** Where people in the example home keep staying, on the floor: where they sit, eat, cook and work. */
    static final double[][] SPOTS = {{1.5, 2.0}, {4.0, 1.5}, {4.6, 4.5}, {2.0, 5.1}, {7.5, 3.0}, {2.0, 7.5}};
    /** Where the example home says the sensor first stood. */
    static final Placement START = new Placement(1.0, 2.5, 1.5, 10);
    /** The sensor moved to the other side of the room, higher and turned. */
    static final Placement MOVED = new Placement(5.0, 5.5, 2.5, -135);
    /** Noon in the example home's zone: far from the night's check. */
    static final long T0 = Instant.parse("2026-10-01T10:00:00Z").toEpochMilli();
    static final long HOUR = Calibrator.HOUR;

    /** What the tracker reports for someone at a floor spot, seen from {@code p}: {x right, y ahead}. */
    static double[] tracker(Placement p, double[] floor) {
        double f = Math.toRadians(p.facing()), ax = Math.cos(f), az = Math.sin(f);
        double dx = floor[0] - p.x(), dz = floor[1] - p.z();
        double ahead = dx * ax + dz * az, right = -dx * az + dz * ax;
        double across = Math.hypot(ahead, right), r = Math.hypot(across, p.drop()), k = across / r;
        return new double[] {right / k, ahead / k};
    }

    static List<Fit.Spot> anchors(double[]... spots) {
        return Arrays.stream(spots).map(s -> new Fit.Spot(s[0], s[1], 300)).toList();
    }

    static List<Fit.Spot> seen(Placement p, double[]... spots) {
        return Arrays.stream(spots).map(s -> {
            double[] t = tracker(p, s);
            return new Fit.Spot(t[0], t[1], 200);
        }).toList();
    }

    @Test
    void theTrackerAndTheFloorAgree() {
        double[] t = tracker(MOVED, SPOTS[2]);
        assertThat(MOVED.floor(t[0], t[1])[0]).isCloseTo(SPOTS[2][0], org.assertj.core.data.Offset.offset(1e-9));
        assertThat(MOVED.floor(t[0], t[1])[1]).isCloseTo(SPOTS[2][1], org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void findsWhereItWasMovedTo() {
        Fit.Result r = Fit.fit(anchors(SPOTS), seen(MOVED, SPOTS), START);
        assertThat(r.sure()).as(r.problem()).isTrue();
        assertThat(r.placement().distance(MOVED)).isLessThan(0.1);
        assertThat(r.placement().height()).isCloseTo(MOVED.height(), org.assertj.core.data.Offset.offset(0.1));
    }

    @Test
    void waitsWhenAMirrorImageFitsNearlyAsWell() {
        // Five of the six spots: turned right round across the room, the sensor would line up four of them within
        // 0.1 m, as close as people ever stand on the same spot. It waits for the sixth rather than guess.
        Fit.Result r = Fit.fit(anchors(SPOTS), seen(MOVED, SPOTS[0], SPOTS[1], SPOTS[2], SPOTS[3], SPOTS[5]), START);
        assertThat(r.sure()).isFalse();
        assertThat(r.problem()).isEqualTo("two different places fit about as well");
    }

    @Test
    void staysPutWhenTheSpotsFitWhereItIs() {
        Fit.Result r = Fit.fit(anchors(SPOTS), seen(START, SPOTS), START);
        assertThat(r.sure()).as(r.problem()).isTrue();
        assertThat(r.placement()).isEqualTo(START);
    }

    @Test
    void waitsForEnoughSpots() {
        Fit.Result r = Fit.fit(anchors(SPOTS), seen(MOVED, SPOTS[0], SPOTS[1]), START);
        assertThat(r.sure()).isFalse();
        assertThat(r.problem()).contains("3 or more spots");
        assertThat(Fit.fit(anchors(SPOTS[0], SPOTS[1]), seen(MOVED, SPOTS), START).sure()).isFalse();
    }

    @Test
    void refusesWhenTwoPlacesFitAsWell() {
        // A row of evenly spaced spots fits just as well shifted by one: it can't tell which.
        double[][] row = {{1.5, 3.0}, {2.5, 3.0}, {3.5, 3.0}, {4.5, 3.0}};
        Fit.Result r = Fit.fit(anchors(row), seen(MOVED, row[0], row[1], row[2]), START);
        assertThat(r.sure()).isFalse();
    }

    // The echo of the empty room: a strong band near the sensor and almost nothing beyond, as on the real recordings.
    static Tape.Echo echo(long hour, double... still) {
        return new Tape.Echo(hour, 3000, still);
    }

    static List<Tape> echoes(int same, double[] usual, int changed, double[] other) {
        List<Tape> tapes = new ArrayList<>();
        for (int i = 0; i < same + changed; i++) {
            tapes.add(new Tape(List.of(), List.of(), echo(T0 + i * HOUR, i < same ? usual : other), List.of()));
        }
        return tapes;
    }

    static final double[] USUAL = {8, 1, 0, 0, 0, 0}, OTHER = {8, 1, 22, 21, 0, 0};

    @Test
    void anEchoChangeMustLastThreeHours() {
        assertThat(Calibrator.echoChanged(echoes(8, USUAL, 2, OTHER), 0)).isNull();
        assertThat(Calibrator.echoChanged(echoes(8, USUAL, 3, OTHER), 0)).isEqualTo(T0 + 8 * HOUR);
    }

    @Test
    void anEchoThatGoesBackMeansItHadNotMoved() {
        List<Tape> tapes = echoes(8, USUAL, 3, OTHER);
        long from = T0 + 8 * HOUR;
        assertThat(Calibrator.echoBack(tapes, from)).isFalse();
        tapes.add(new Tape(List.of(), List.of(), echo(T0 + 11 * HOUR, USUAL), List.of()));
        assertThat(Calibrator.echoBack(tapes, from)).isTrue();
    }

    // What's right in front of it, in five-minute stretches: between 4 and 10 for days, as before a real move.
    static final double[] FRONT = {7, 6, 8, 5, 9, 7, 4, 10, 7, 6};

    /** {@code usual} stretches from T0 as before that move, then each of {@code then}. */
    static List<Tape> front(int usual, double... then) {
        List<Tape.Near> near = new ArrayList<>();
        for (int i = 0; i < usual + then.length; i++) {
            near.add(new Tape.Near(T0 + i * Tape.WINDOW, 300, i < usual ? FRONT[i % FRONT.length] : then[i - usual]));
        }
        return new ArrayList<>(List.of(new Tape(List.of(), List.of(), echo(T0, USUAL), near)));
    }

    /** Moved without being unplugged: what was right in front of it went from about 7 to 0. */
    @Test
    void aChangeRightInFrontOfItForTwentyMinutesIsAMove() {
        long changed = T0 + 100 * Tape.WINDOW;
        assertThat(Calibrator.nearChanged(front(100, 0, 0, 0), 0)).isNull();
        assertThat(Calibrator.nearChanged(front(100, 0, 0, 0, 0), 0)).isEqualTo(changed);
        assertThat(Calibrator.nearChanged(front(100, 20, 20, 20, 20), 0)).isEqualTo(changed);
    }

    @Test
    void theUsualUpsAndDownsRightInFrontOfItAreNoMove() {
        assertThat(Calibrator.nearChanged(front(900), 0)).isNull();
        assertThat(Calibrator.nearChanged(front(100, 0, 0, 0, 7, 0, 0, 0, 7, 20, 20, 20), 0)).isNull();
        // Nothing to compare with until it has six hours of stretches.
        assertThat(Calibrator.nearChanged(front(Calibrator.NEAR_BEFORE - 10, new double[9]), 0)).isNull();
    }

    @Test
    void anEchoRightInFrontOfItThatGoesBackMeansItHadNotMoved() {
        long changed = T0 + 100 * Tape.WINDOW;
        Placements placements = new Placements(new ObjectMapper(), "");
        calibrator(placements, front(100, 20, 20, 20, 20), changed + 20 * 60_000, null).look();
        assertThat(placements.state().relearn()).isEqualTo(new Placements.Relearn(changed, Calibrator.NEARED));

        calibrator(placements, front(100, 20, 20, 20, 20, 7, 6), changed + 30 * 60_000, null).look();
        assertThat(placements.state().relearn()).isNotNull();
        calibrator(placements, front(100, 20, 20, 20, 20, 7, 6, 8, 7), changed + 40 * 60_000, null).look();
        assertThat(placements.state().relearn()).isNull();
        assertThat(placements.state().check().said()).isEqualTo("what's right in front of it echoes as before again, so it hadn't moved");
        assertThat(placements.current()).isEqualTo(START);
    }

    @Test
    void placesItselfAgainAfterAMoveThatChangedWhatIsRightInFrontOfIt() {
        Placements placements = new Placements(new ObjectMapper(), "");
        long movedAt = T0 + 100 * Tape.WINDOW;
        List<Tape> tapes = week(START, movedAt, MOVED, false);
        tapes.addAll(front(100, new double[24]));
        calibrator(placements, tapes, movedAt + 2 * HOUR, null).look();

        assertThat(placements.state().recalibrations()).hasSize(1);
        Placements.Recalibration r = placements.state().recalibrations().getFirst();
        assertThat(r.why()).isEqualTo(Calibrator.NEARED);
        assertThat(r.movedAt()).isEqualTo(movedAt);
        assertThat(placements.current().distance(MOVED)).isLessThan(0.1);
    }

    @Test
    void readsWhatIsRightInFrontOfItOnlyWhileNobodyIsTrackedThatClose() {
        float[] v = new float[SensorLog.FIELDS];
        Arrays.fill(v, Float.NaN);
        v[SensorLog.ONLINE] = 1;
        Arrays.fill(v, SensorLog.STILL_GATES, SensorLog.STILL_GATES + LivingSensor.GATES, 0);
        int x = SensorLog.TARGETS, y = SensorLog.TARGETS + 1, front = SensorLog.STILL_GATES + 1;
        v[front] = 7;
        long s = 1000;
        // Someone stands right in front of it for most of the first stretch, and echoes there too.
        Tape t = Tape.read(new SensorLog.Recording(T0, v, List.of(
                new SensorLog.Change(T0 + 60 * s, x, 0.4f), new SensorLog.Change(T0 + 60 * s, y, 0.8f),
                new SensorLog.Change(T0 + 60 * s, front, 30),
                new SensorLog.Change(T0 + 270 * s, x, Float.NaN), new SensorLog.Change(T0 + 270 * s, y, Float.NaN),
                new SensorLog.Change(T0 + 270 * s, front, 7),
                new SensorLog.Change(T0 + 300 * s, front, 2),
                new SensorLog.Change(T0 + 600 * s, front, 2))));

        assertThat(t.near()).containsExactly(new Tape.Near(T0, 90, 7), new Tape.Near(T0 + Tape.WINDOW, 300, 2));
    }

    @Test
    void keepsItsPlaceAndEveryMoveAcrossARestart(@TempDir Path dir) {
        String file = dir.resolve("placement.json").toString();
        Placements a = new Placements(new ObjectMapper(), file);
        assertThat(a.current()).isEqualTo(START);
        a.recalibrate(T0 + HOUR, T0, "it went offline for 2 minutes", MOVED, 4, 0.12);

        Placements b = new Placements(new ObjectMapper(), file);
        assertThat(b.current()).isEqualTo(MOVED);
        assertThat(b.state().recalibrations()).hasSize(1);
        assertThat(b.at(T0 - 1)).isEqualTo(START);
        assertThat(b.at(T0)).isEqualTo(MOVED);
        assertThat(b.state().relearn()).isNull();
    }

    /** A week of recordings: people at the spots twice a day from where it first stood, then whatever {@code after} adds. */
    static List<Tape> week(Placement before, long movedAt, Placement after, boolean offline) {
        List<Tape> tapes = new ArrayList<>();
        for (long t = T0 - 3 * Calibrator.DAY; t < movedAt; t += 12 * HOUR) {
            tapes.add(stays(before, t));
        }
        if (offline) {
            tapes.add(new Tape(List.of(), List.of(new Tape.Away(movedAt, movedAt + 60_000)), echo(movedAt, USUAL), List.of()));
        }
        tapes.add(stays(after, movedAt + HOUR));
        return tapes;
    }

    static Tape stays(Placement p, long hour) {
        List<Tape.Stay> stays = new ArrayList<>();
        for (int i = 0; i < SPOTS.length; i++) {
            double[] t = tracker(p, SPOTS[i]);
            stays.add(new Tape.Stay(hour + i * 60_000, t[0], t[1], 120));
        }
        return new Tape(stays, List.of(), new Tape.Echo(hour, 0, USUAL), List.of());
    }

    static Calibrator calibrator(Placements placements, List<Tape> tapes, long now, ScheduledExecutorService timer) {
        return new Calibrator(placements, null, Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC), timer) {
            @Override
            synchronized List<Tape> tapes(long at) {
                return tapes;
            }
        };
    }

    @Test
    void placesItselfAgainAfterBeingUnplugged() {
        Placements placements = new Placements(new ObjectMapper(), "");
        calibrator(placements, week(START, T0, MOVED, true), T0 + 2 * HOUR, null).look();

        assertThat(placements.state().recalibrations()).hasSize(1);
        Placements.Recalibration r = placements.state().recalibrations().getFirst();
        assertThat(r.why()).isEqualTo("it went offline for 1 minute");
        assertThat(r.movedAt()).isEqualTo(T0);
        assertThat(r.from()).isEqualTo(START);
        assertThat(placements.current().distance(MOVED)).isLessThan(0.1);
        assertThat(placements.state().relearn()).isNull();
        // The recording from before the move is still drawn from where it stood then.
        assertThat(placements.at(T0 - HOUR)).isEqualTo(START);
    }

    @Test
    void unpluggedAndPutBackInPlaceChangesNothing() {
        Placements placements = new Placements(new ObjectMapper(), "");
        calibrator(placements, week(START, T0, START, true), T0 + 2 * HOUR, null).look();

        assertThat(placements.state().recalibrations()).isEmpty();
        assertThat(placements.current()).isEqualTo(START);
        assertThat(placements.state().relearn()).isNull();
        assertThat(placements.state().check().said()).isEqualTo("it hadn't moved");
    }

    @Test
    void waitsUntilItIsSure() {
        Placements placements = new Placements(new ObjectMapper(), "");
        List<Tape> tapes = week(START, T0, MOVED, true);
        Tape last = tapes.removeLast();
        tapes.add(new Tape(last.stays().subList(0, 2), List.of(), last.echo(), last.near()));
        calibrator(placements, tapes, T0 + 2 * HOUR, null).look();

        assertThat(placements.current()).isEqualTo(START);
        assertThat(placements.state().relearn().why()).isEqualTo("it went offline for 1 minute");
        assertThat(placements.state().check().said()).startsWith("not sure yet: ");
    }

    @Test
    void theButtonPlacesItFromWhatItSeesNext() throws Exception {
        Placements placements = new Placements(new ObjectMapper(), "");
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        try {
            // Moved without going offline: nothing to see by itself, until the button is pressed.
            long press = T0;
            List<Tape> tapes = week(START, press, MOVED, false);
            calibrator(placements, tapes, press, timer).recalibrate();
            assertThat(placements.state().relearn().why()).isEqualTo("you said you had moved it");

            calibrator(placements, tapes, press + 2 * HOUR, timer).look();
            assertThat(placements.current().distance(MOVED)).isLessThan(0.1);
            assertThat(placements.state().recalibrations().getFirst().why()).isEqualTo("you said you had moved it");
        } finally {
            timer.shutdownNow();
        }
    }

    @Test
    void stopKeepsItWhereItStandsAndEndsTheWait() throws Exception {
        Placements placements = new Placements(new ObjectMapper(), "");
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        try {
            List<Tape> tapes = week(START, T0, MOVED, false);
            Calibrator c = calibrator(placements, tapes, T0, timer);
            c.recalibrate();
            assertThat(placements.state().relearn()).isNotNull();

            c.stopRelearning();
            assertThat(placements.state().relearn()).isNull();
            assertThat(placements.current()).isEqualTo(START);
            assertThat(placements.state().check().said()).isEqualTo("you stopped it, so it stays where it was");
            assertThat(placements.state().recalibrations()).isEmpty();
        } finally {
            timer.shutdownNow();
        }
    }
}
