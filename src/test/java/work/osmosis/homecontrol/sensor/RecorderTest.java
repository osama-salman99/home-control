package work.osmosis.homecontrol.sensor;

import static org.assertj.core.api.Assertions.assertThat;
import static work.osmosis.homecontrol.sensor.LivingSensorTest.say;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecorderTest {

    /** 2026-10-26 13:00:00 UTC. */
    private static final Instant ONE_PM = Instant.parse("2026-10-26T13:00:00Z");

    private final AtomicReference<Instant> now = new AtomicReference<>(ONE_PM);
    private final LivingSensor sensor = new LivingSensor(now::get);

    private Recorder recorder(Path dir) {
        return new Recorder(sensor::reading, dir, Duration.ofDays(7), now::get);
    }

    /** One message from the sensor, heard {@code ms} after the last, and recorded as the real gateway would. */
    private void hear(Recorder r, long ms, String topic, String value) {
        now.set(now.get().plusMillis(ms));
        if (say(sensor, topic, value)) {
            r.capture();
        }
    }

    private static List<Path> files(Path dir) throws Exception {
        try (Stream<Path> all = Files.walk(dir)) {
            return all.filter(Files::isRegularFile).sorted().toList();
        }
    }

    /** Plays a recording back to the values it ends with. */
    private static float[] replay(SensorLog.Recording rec) {
        float[] v = rec.values().clone();
        rec.changes().forEach(c -> v[c.field()] = c.value());
        return v;
    }

    @Test
    void everyChangePlaysBackExactlyWhenItHappened(@TempDir Path dir) throws Exception {
        Recorder r = recorder(dir);
        hear(r, 0, "binary_sensor/ld2450_presence/state", "ON");
        hear(r, 100, "sensor/ld2450_target-1_x/state", "-788");
        hear(r, 100, "sensor/ld2450_target-1_y/state", "1620");
        hear(r, 35, "sensor/ld2412_g03_move_energy/state", "42");
        // The same value again changes nothing, so nothing is written for it.
        hear(r, 35, "sensor/ld2412_g03_move_energy/state", "42");
        hear(r, 200_000, "sensor/co2/state", "612");
        float[] expected = SensorLog.flatten(sensor.reading());
        r.stop();

        List<Path> files = files(dir);
        assertThat(files).hasSize(1);
        assertThat(files.get(0).toString()).endsWith("2026-10-26/" + ONE_PM.toEpochMilli() + ".rec.gz");
        SensorLog.Recording rec = SensorLog.read(files.get(0));
        assertThat(rec.start()).isEqualTo(ONE_PM.toEpochMilli());
        // The person appears once both x and y are known, standing still (speed 0) until told otherwise.
        assertThat(rec.changes()).extracting(SensorLog.Change::field).containsExactly(
                SensorLog.TARGETS, SensorLog.TARGETS + 1, SensorLog.TARGETS + 2, SensorLog.MOVE_GATES + 3, SensorLog.CO2);
        long t0 = ONE_PM.toEpochMilli();
        assertThat(rec.changes()).extracting(SensorLog.Change::at).containsExactly(
                t0 + 200, t0 + 200, t0 + 200, t0 + 235, t0 + 200_270);
        assertThat(rec.changes().get(0).value()).isEqualTo(0.788f);
        assertThat(replay(rec)).containsExactly(expected);
    }

    @Test
    void eachHourGetsItsOwnFileAndAFinishedHourIsCompressed(@TempDir Path dir) throws Exception {
        Recorder r = recorder(dir);
        hear(r, 0, "sensor/co2/state", "600");
        hear(r, Duration.ofMinutes(59).toMillis(), "sensor/co2/state", "610");
        hear(r, Duration.ofMinutes(2).toMillis(), "sensor/co2/state", "620");
        r.flush();

        List<Path> files = files(dir);
        assertThat(files).extracting(p -> p.getFileName().toString())
                .containsExactly(ONE_PM.toEpochMilli() + ".rec.gz", ONE_PM.plusSeconds(61 * 60).toEpochMilli() + ".rec");
        // The hour still being written is readable as it goes.
        assertThat(replay(SensorLog.read(files.get(1)))[SensorLog.CO2]).isEqualTo(620f);
        assertThat(replay(SensorLog.read(files.get(0)))[SensorLog.CO2]).isEqualTo(610f);
    }

    @Test
    void aWeekLaterTheOldHoursAreDeleted(@TempDir Path dir) throws Exception {
        Recorder r = recorder(dir);
        hear(r, 0, "sensor/co2/state", "600");
        hear(r, Duration.ofHours(1).toMillis(), "sensor/co2/state", "610");
        r.stop();
        assertThat(files(dir)).hasSize(2);

        // Seven days after the first hour ended, it goes; the second hour is a day short of that.
        now.set(ONE_PM.plus(Duration.ofDays(7)).plus(Duration.ofHours(1)));
        r.prune();
        assertThat(files(dir)).extracting(p -> p.getFileName().toString())
                .containsExactly(ONE_PM.plusSeconds(3600).toEpochMilli() + ".rec.gz");

        now.set(ONE_PM.plus(Duration.ofDays(8)));
        r.prune();
        assertThat(files(dir)).isEmpty();
        // The emptied day folder goes too.
        try (Stream<Path> left = Files.list(dir)) {
            assertThat(left).isEmpty();
        }
    }

    @Test
    void aFileCutShortStillPlaysBackUpToTheCut(@TempDir Path dir) throws Exception {
        Recorder r = recorder(dir);
        hear(r, 0, "sensor/co2/state", "600");
        hear(r, 10, "sensor/co2/state", "610");
        hear(r, 10, "sensor/co2/state", "620");
        r.flush();
        Path f = files(dir).get(0);
        byte[] all = Files.readAllBytes(f);
        Files.write(f, java.util.Arrays.copyOf(all, all.length - 2));

        SensorLog.Recording rec = SensorLog.read(f);
        assertThat(rec.changes()).hasSize(1);
        assertThat(replay(rec)[SensorLog.CO2]).isEqualTo(610f);
    }

    @Test
    void withNoFolderNothingIsRecorded(@TempDir Path dir) throws Exception {
        Recorder r = new Recorder(sensor::reading, null, Duration.ofDays(7), now::get);
        hear(r, 0, "sensor/co2/state", "600");
        r.flush();
        r.prune();
        r.stop();
        assertThat(files(dir)).isEmpty();
    }

    /**
     * What one message changed has one moment in the file and the next message's a later one, also when both were
     * heard in the same millisecond: playing back, the rules look once per message, as they did live.
     */
    @Test
    void whatOneMessageChangedIsToldFromTheNext(@TempDir Path dir) throws Exception {
        Recorder r = recorder(dir);
        hear(r, 0, "status", "online");
        hear(r, 50, "sensor/ld2450_frame/state", "{\"ms\":5000,\"p\":1,\"t\":[[-788,1620,-150,360],null,null]}");
        hear(r, 0, "sensor/ld2450_frame/state", "{\"ms\":5100,\"p\":1,\"t\":[[-800,1640,-150,360],null,null]}");
        hear(r, 0, "sensor/co2/state", "612");
        hear(r, 100, "sensor/ld2450_frame/state", "{\"ms\":5200,\"p\":1,\"t\":[[-810,1660,-150,360],null,null]}");
        r.stop();

        SensorLog.Recording rec = SensorLog.read(files(dir).get(0));
        assertThat(rec.whole()).isTrue();
        long t0 = ONE_PM.toEpochMilli();
        java.util.Map<Long, List<Integer>> messages = new java.util.TreeMap<>();
        rec.changes().forEach(c -> messages.computeIfAbsent(c.at() - t0, k -> new java.util.ArrayList<>()).add(c.field()));
        assertThat(messages.keySet()).containsExactly(50L, 51L, 52L, 150L);
        // The whole first reading: the flag, where the person is, how fast, how sure, and that it was on time.
        assertThat(messages.get(50L)).containsExactlyInAnyOrder(SensorLog.TRACKER_PRESENCE, SensorLog.TARGETS, SensorLog.TARGETS + 1,
                SensorLog.TARGETS + 2, SensorLog.TARGETS + 3, SensorLog.LATE);
        assertThat(messages.get(51L)).containsExactlyInAnyOrder(SensorLog.TARGETS, SensorLog.TARGETS + 1);
        assertThat(messages.get(52L)).containsExactly(SensorLog.CO2);
        assertThat(SensorLog.unflatten(replay(rec), ONE_PM).late()).isZero();
    }

    /**
     * A reading that was held up on the way plays back as old as it was: the file keeps when it was heard and by how
     * much it was late, to the hundredth of a second, so after a restart the people are followed through the same
     * moments as before it.
     */
    @Test
    void aHeldUpReadingPlaysBackAsOldAsItWas(@TempDir Path dir) throws Exception {
        Recorder r = recorder(dir);
        hear(r, 0, "status", "online");
        hear(r, 50, "sensor/ld2450_frame/state", "{\"ms\":5000,\"p\":1,\"t\":[[-788,1620,-150,360],null,null]}");
        hear(r, 100, "sensor/ld2450_frame/state", "{\"ms\":5100,\"p\":1,\"t\":[[-800,1640,-150,360],null,null]}");
        hear(r, 400, "sensor/ld2450_frame/state", "{\"ms\":5200,\"p\":1,\"t\":[[-810,1660,-150,360],null,null]}");
        assertThat(sensor.reading().measuredAt()).isEqualTo(ONE_PM.plusMillis(250));
        r.stop();

        Reading back = SensorLog.unflatten(replay(SensorLog.read(files(dir).get(0))), ONE_PM.plusMillis(550));
        assertThat(back.late()).isEqualTo(300.0);
        assertThat(back.measuredAt()).isEqualTo(ONE_PM.plusMillis(250));
    }

    /** The hours recorded before whole readings hold one value fewer: they play back as they always did. */
    @Test
    void aFileFromBeforeWholeReadingsStillPlaysBack(@TempDir Path dir) throws Exception {
        say(sensor, "status", "online");
        float[] old = java.util.Arrays.copyOf(SensorLog.flatten(sensor.reading()), SensorLog.LATE);
        Path f = dir.resolve("1.rec");
        try (SensorLog.Writer w = new SensorLog.Writer(Files.newOutputStream(f), 1000, old)) {
            w.change(1100, SensorLog.CO2, 612);
            // A value this file's header does not have: skipped, not mistaken for another.
            w.change(1100, SensorLog.LATE, 30);
        }
        SensorLog.Recording rec = SensorLog.read(f);
        assertThat(rec.whole()).isFalse();
        assertThat(rec.changes()).extracting(SensorLog.Change::field).containsExactly(SensorLog.CO2);
        Reading r = SensorLog.unflatten(replay(rec), ONE_PM);
        assertThat(r.air().co2()).isEqualTo(612.0);
        assertThat(r.late()).isNull();
        // With no clock of the sensor's to go by, a reading counts for when it was heard.
        assertThat(r.measuredAt()).isEqualTo(ONE_PM);
    }
}
