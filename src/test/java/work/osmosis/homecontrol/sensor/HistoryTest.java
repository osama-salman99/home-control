package work.osmosis.homecontrol.sensor;

import static org.assertj.core.api.Assertions.assertThat;
import static work.osmosis.homecontrol.sensor.LivingSensorTest.say;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HistoryTest {

    /** 2026-10-26 13:00:00 UTC. */
    private static final Instant ONE_PM = Instant.parse("2026-10-26T13:00:00Z");
    private static final long T0 = ONE_PM.toEpochMilli();

    private final AtomicReference<Instant> now = new AtomicReference<>(ONE_PM);
    private final LivingSensor sensor = new LivingSensor(now::get);

    private void hear(Recorder r, long ms, String topic, String value) {
        now.set(now.get().plusMillis(ms));
        if (say(sensor, topic, value)) {
            r.capture();
        }
    }

    /** Someone at a new spot, as the tracker's whole reading: x and y change in the same moment. */
    private void walkIn(Recorder r, long ms, String x, String y) {
        sees(r, ms, x + "," + y);
    }

    /** The tracker's whole reading: everyone it holds, each as "x,y"; nobody with none. */
    private void sees(Recorder r, long ms, String... people) {
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < LivingSensor.TARGETS; i++) {
            all.append(i > 0 ? "," : "").append(i < people.length ? "[" + people[i] + ",0,null]" : "null");
        }
        hear(r, ms, "sensor/ld2450_frame/state", "{\"p\":0,\"t\":[" + all + "]}");
    }

    private History history(Path dir) {
        return new History(dir, Duration.ofDays(7), now::get);
    }

    @Test
    void aMomentPlaysBackAsTheSensorSaidIt(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "binary_sensor/ld2450_presence/state", "ON");
        hear(r, 0, "sensor/co2/state", "612");
        walkIn(r, 1000, "-788", "1620");
        hear(r, 35, "sensor/ld2412_g03_move_energy/state", "42");
        float[] then = SensorLog.flatten(sensor.reading());
        walkIn(r, 2000, "-300", "2400");
        r.flush();

        List<History.Frame> one = history(dir).frames(T0 + 1500, 0);
        assertThat(one).hasSize(1);
        Reading back = one.get(0).reading();
        assertThat(SensorLog.flatten(back)).containsExactly(then);
        // Positions to the millimetre, not as the float they were kept in.
        assertThat(back.tracker().targets().get(0).x()).isEqualTo(0.788);
        assertThat(back.heardAt()).isEqualTo(Instant.ofEpochMilli(T0 + 1035));
    }

    /** The shadow model learns from moments older than the week the page shows. */
    @Test
    void aMomentOlderThanTheDaysShownStillPlaysBack(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(365), now::get);
        hear(r, 0, "binary_sensor/ld2450_presence/state", "ON");
        walkIn(r, 1000, "-788", "1620");
        r.flush();
        now.set(now.get().plus(Duration.ofDays(30)));

        List<History.Frame> one = history(dir).frames(T0 + 1500, 0);
        assertThat(one).singleElement().extracting(History.Frame::reading).isNotNull();
    }

    @Test
    void aStretchPlaysFiveTimesASecond(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "binary_sensor/ld2450_presence/state", "ON");
        walkIn(r, 1000, "-788", "1620");
        walkIn(r, 1000, "-300", "2400");
        hear(r, 5000, "sensor/co2/state", "612");
        r.flush();

        List<History.Frame> frames = history(dir).frames(T0 + 600, 2);
        assertThat(frames).extracting(History.Frame::at)
                .containsExactly(T0 + 600, T0 + 800, T0 + 1000, T0 + 1200, T0 + 1400, T0 + 1600, T0 + 1800, T0 + 2000, T0 + 2200,
                        T0 + 2400, T0 + 2600);
        assertThat(frames).extracting(f -> f.reading().tracker().targets().size())
                .containsExactly(0, 0, 1, 1, 1, 1, 1, 1, 1, 1, 1);
        assertThat(frames.get(6).reading().tracker().targets().get(0).y()).isEqualTo(1.62);
        assertThat(frames.get(7).reading().tracker().targets().get(0).y()).isEqualTo(2.4);
    }

    @Test
    void playingOnCarriesIntoTheNextHourAndStopsAtNow(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "sensor/co2/state", "600");
        hear(r, Duration.ofMinutes(59).plusSeconds(59).toMillis(), "sensor/co2/state", "610");
        hear(r, 2000, "sensor/co2/state", "620");
        hear(r, 500, "sensor/co2/state", "630");
        r.flush();

        long end = now.get().toEpochMilli();
        List<History.Frame> frames = history(dir).frames(end - 3000, 30);
        assertThat(frames).extracting(History.Frame::at).last().isEqualTo(end);
        assertThat(frames).extracting(f -> f.reading() == null ? null : f.reading().air().co2())
                .containsExactly(600.0, 600.0, 600.0, 610.0, 610.0, 610.0, 610.0, 610.0,
                        // a new hour, a new file: nothing between the hour turning and its first change
                        null, null, null, null, null,
                        620.0, 620.0, 630.0);
    }

    @Test
    void afterTheRecordingStoppedThereIsNothingToShow(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "sensor/co2/state", "600");
        hear(r, 1000, "sensor/co2/state", "610");
        r.stop();
        now.set(ONE_PM.plus(Duration.ofMinutes(30)));

        History h = history(dir);
        assertThat(h.frames(T0 + 30_000, 0).get(0).reading().air().co2()).isEqualTo(610.0);
        assertThat(h.frames(T0 + 120_000, 0).get(0).reading()).isNull();
        assertThat(h.frames(T0 - 1, 0).get(0).reading()).isNull();
        assertThat(h.frames(T0 + 3_600_000, 0)).isEmpty();
    }

    @Test
    void theOutlineSaysWhoWasThereEachMinute(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "sensor/co2/state", "600");
        // Minute 1: someone the tracker can't place. Minute 2: one person for a moment, then gone.
        hear(r, 60_000, "binary_sensor/ld2412_presence/state", "ON");
        walkIn(r, 60_000, "-788", "1620");
        sees(r, 10_000);
        hear(r, 0, "binary_sensor/ld2412_presence/state", "OFF");
        // Minutes 3-4 hold that, then two people in minute 5.
        sees(r, 3 * 60_000, "-788,1620", "500,900");
        r.flush();

        History.Outline o = history(dir).outline();
        assertThat(o.step()).isEqualTo(60_000);
        assertThat(o.from()).isEqualTo(T0 + 5 * 60_000 - Duration.ofDays(7).toMillis());
        int at = (int) ((T0 - o.from()) / 60_000);
        assertThat(o.minutes()).hasSize(at + 6);
        assertThat(o.minutes().substring(0, at)).matches("\\.*");
        assertThat(o.minutes().substring(at)).isEqualTo("0s1002");
    }

    @Test
    void theHourBeingWrittenRunsUpToNowThroughAQuietSpell(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "binary_sensor/ld2412_presence/state", "ON");
        r.flush();
        now.set(ONE_PM.plus(Duration.ofMinutes(10)));

        History h = history(dir);
        // Eleven minutes of someone still, though only the first said anything.
        assertThat(h.outline().minutes()).endsWith("." + "s".repeat(11));
        assertThat(h.frames(T0 + 9 * 60_000, 0).get(0).reading().range().presence()).isTrue();
    }

    @Test
    void aFinishedHourKeepsItsOutline(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "binary_sensor/ld2412_presence/state", "ON");
        hear(r, 59 * 60_000, "binary_sensor/ld2412_presence/state", "OFF");
        hear(r, 2 * 60_000, "sensor/co2/state", "600");
        hear(r, 58 * 60_000, "binary_sensor/ld2412_presence/state", "ON");
        r.flush();

        History h = history(dir);
        String first = h.outline().minutes();
        // The first hour someone still throughout, a minute with no recording, then nobody until the last minute.
        assertThat(first.substring(first.length() - 120)).isEqualTo("s".repeat(60) + "." + "0".repeat(58) + "s");
        assertThat(h.outline().minutes()).isEqualTo(first);
    }

    /** The point of the series holding {@code at}. */
    private static int point(History.Series s, long at) {
        return (int) ((at - s.from()) / s.step());
    }

    @Test
    void theAirIsAveragedOverEachPointAsItStood(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "sensor/co2/state", "600");
        hear(r, 30_000, "sensor/co2/state", "800");
        hear(r, 10_000, "sensor/co2/state", "900");
        hear(r, 15_000, "sensor/ld2412_g03_move_energy/state", "42");
        r.flush();

        History.Series s = history(dir).series(History.Air.CO2, History.Span.HOUR);
        assertThat(s.step()).isEqualTo(15_000);
        assertThat(s.mean()).hasSize(240);
        int at = point(s, T0);
        assertThat(at).isEqualTo(236);
        assertThat(s.mean()[at - 1]).isNull();
        assertThat(s.mean()[at]).isEqualTo(600f);
        assertThat(s.mean()[at + 1]).isEqualTo(600f);
        // 800 for ten seconds, then 900 for five
        assertThat(s.mean()[at + 2]).isCloseTo(833.33f, org.assertj.core.data.Offset.offset(0.01f));
        assertThat(s.low()[at + 2]).isEqualTo(800f);
        assertThat(s.high()[at + 2]).isEqualTo(900f);
        // the last point is the one holding now, and things stand as last said
        assertThat(s.mean()[239]).isEqualTo(900f);
    }

    @Test
    void theLastLiveMomentIsFoundAcrossHoursOfSilence(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        assertThat(history(dir).lastLive()).as("nothing recorded").isNull();
        hear(r, 0, "status", "online");
        hear(r, 0, "sensor/co2/state", "600");
        hear(r, 5_000, "sensor/co2/state", "610");
        hear(r, 60_000, "status", "offline");
        // Hours later a restart writes a new hour that starts, and stays, offline.
        hear(r, 3 * 3_600_000, "status", "offline");
        r.capture();
        r.flush();
        now.set(now.get().plus(Duration.ofDays(2)));
        assertThat(history(dir).lastLive()).isEqualTo(Instant.ofEpochMilli(T0 + 65_000));
    }

    @Test
    void theFirstReadingsAfterTheSensorComesBackAreLeftOut(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "sensor/co2/state", "600");
        hear(r, 10_000, "status", "offline");
        hear(r, 10_000, "sensor/co2/state", "1500");
        hear(r, 10_000, "sensor/co2/state", "640");
        hear(r, 30_000, "sensor/ld2412_g03_move_energy/state", "42");
        r.flush();

        History.Series s = history(dir).series(History.Air.CO2, History.Span.HOUR);
        int at = point(s, T0);
        assertThat(s.mean()[at]).isEqualTo(600f);
        assertThat(s.mean()[at + 1]).isNull();
        assertThat(s.mean()[at + 2]).isEqualTo(640f);
        assertThat(s.high()).doesNotContain(1500f);
    }

    @Test
    void aWeekCountsAFinishedHourOnlyWhileItWasHeard(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "sensor/co2/state", "600");
        hear(r, Duration.ofMinutes(10).toMillis(), "sensor/co2/state", "700");
        hear(r, Duration.ofMinutes(80).toMillis(), "sensor/co2/state", "800");
        hear(r, Duration.ofMinutes(10).toMillis(), "sensor/ld2412_g03_move_energy/state", "42");
        r.flush();

        History h = history(dir);
        for (int twice = 0; twice < 2; twice++) {
            History.Series s = h.series(History.Air.CO2, History.Span.WEEK);
            assertThat(s.step()).isEqualTo(Duration.ofMinutes(30).toMillis());
            int at = point(s, T0);
            // 600 for ten minutes, 700 for the minute after the hour fell quiet
            assertThat(s.mean()[at]).isCloseTo((600f * 600 + 700f * 60) / 660, org.assertj.core.data.Offset.offset(0.01f));
            assertThat(s.mean()[at + 1]).isNull();
            assertThat(s.mean()[at + 3]).isEqualTo(800f);
            assertThat(s.mean()[s.mean().length - 1]).isEqualTo(800f);
        }
    }

    @Test
    void theLightHasItsOwnLineBesideTheCo2(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "sensor/co2/state", "600");
        hear(r, 0, "sensor/ltr390_light/state", "2.5");
        hear(r, 15_000, "sensor/ltr390_light/state", "40");
        hear(r, 15_000, "sensor/ld2412_g03_move_energy/state", "42");
        r.flush();

        History h = history(dir);
        History.Series light = h.series(History.Air.LIGHT, History.Span.HOUR);
        int at = point(light, T0);
        assertThat(light.mean()[at]).isEqualTo(2.5f);
        assertThat(light.mean()[at + 1]).isEqualTo(40f);
        assertThat(h.series(History.Air.CO2, History.Span.HOUR).mean()[at + 1]).isEqualTo(600f);
    }

    @Test
    void theBrightestIsWhatHeldForAWholeMinuteNotAFlash(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "sensor/ltr390_light/state", "2");
        hear(r, 15_000, "sensor/ltr390_light/state", "50");
        hear(r, 30_000, "sensor/ltr390_light/state", "10");
        hear(r, 90_000, "sensor/ltr390_light/state", "3");
        hear(r, 60_000, "sensor/ld2412_g03_move_energy/state", "42");
        r.flush();

        History h = history(dir);
        assertThat(h.heldMax(History.Air.LIGHT)).isEqualTo(10f);
    }

    @Test
    void nothingHeldForAMinuteMeansNoBrightest(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "sensor/ltr390_light/state", "2");
        hear(r, 30_000, "sensor/ld2412_g03_move_energy/state", "42");
        r.flush();

        assertThat(history(dir).heldMax(History.Air.LIGHT)).isNull();
    }

    @Test
    void theBrightestCanBeTakenOverPartOfTheTimeOnly(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(r, 0, "sensor/ltr390_light/state", "200");
        hear(r, 60_000, "sensor/ltr390_light/state", "30");
        hear(r, 60_000, "sensor/ld2412_g03_move_energy/state", "42");
        r.flush();

        History h = history(dir);
        long split = T0 + 60_000;
        assertThat(h.heldMax(History.Air.LIGHT, at -> at < split)).isEqualTo(200f);
        assertThat(h.heldMax(History.Air.LIGHT, at -> at >= split)).isEqualTo(30f);
        assertThat(h.heldMax(History.Air.LIGHT)).isEqualTo(200f);
    }

    @Test
    void playingOnGoesFromOneFileToTheNextWhenTheAppRestartedWithinTheHour(@TempDir Path dir) throws Exception {
        Recorder before = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(before, 0, "sensor/co2/state", "600");
        hear(before, 1000, "sensor/co2/state", "610");
        before.stop();
        Recorder after = new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
        hear(after, 100_000, "sensor/co2/state", "620");
        hear(after, 100_000, "sensor/co2/state", "630");
        after.flush();
        now.set(now.get().plusSeconds(1));

        assertThat(history(dir).sampled(T0 + 500, 5, 50_200)).extracting(f -> f.reading() == null ? null : f.reading().air().co2())
                .containsExactly(600.0, 610.0, null, 620.0, 630.0);
    }
}
