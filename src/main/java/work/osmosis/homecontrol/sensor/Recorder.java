package work.osmosis.homecontrol.sensor;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;

/**
 * Keeps everything the sensor says for a year ({@code home.sensor.record-keep-days}), at full rate, so it can be
 * played back, studied and learnt from (about 1 GB a year): where people
 * walked, what the echo looked like while they did, and the empty room in between.
 *
 * <p>Every change is written as it is heard ({@link SensorLog}), into one file per hour under a folder per day
 * (UTC): {@code <yyyy-MM-dd>/<start in ms>.rec}, named by when it starts. A finished hour is compressed. Anything
 * older than the days kept is deleted, checked every hour. The files stay on the server; nothing here sends them
 * anywhere. With no folder set, nothing is recorded.
 */
@Service
public class Recorder implements Handover {

    private static final Logger log = LoggerFactory.getLogger(Recorder.class);
    private static final long HOUR = Duration.ofHours(1).toMillis();
    /** Below this much free disk, recording pauses rather than fill the server. */
    static final long MIN_FREE = 2L << 30;

    private final Supplier<Reading> source;
    private final Path dir;
    private final Duration keep;
    private final Supplier<Instant> clock;
    private SensorLog.Writer writer;
    private Path file;
    private long hour = -1;
    private float[] last;
    /** The moment of the last change written, so the next message's changes get a later one. */
    private long written;
    private boolean failing;
    private Standby standby = Standby.alone();

    @Autowired
    public Recorder(SensorGateway gateway, @Value("${home.sensor.record-dir:}") String dir,
                    @Value("${home.sensor.record-keep-days:365}") int keepDays, Standby standby) {
        this(gateway::sensor, dir.isBlank() ? null : Path.of(dir), Duration.ofDays(keepDays), Instant::now);
        this.standby = standby;
        if (this.dir != null) {
            if (standby.active()) {
                // A waiting copy leaves this to the take-over: the other copy's hour is still being written.
                compressLeftovers();
                prune();
            }
            gateway.watch(this::capture);
        }
    }

    Recorder(Supplier<Reading> source, Path dir, Duration keep, Supplier<Instant> clock) {
        this.source = source;
        this.dir = dir;
        this.keep = keep;
        this.clock = clock;
    }

    /** One further sensor's recorder ({@link MoreSensors}, which runs its timers and tells it what was heard). */
    Recorder(Supplier<Reading> source, Path dir, Duration keep, Supplier<Instant> clock, Standby standby) {
        this(source, dir, keep, clock);
        this.standby = standby;
    }

    /** Writes whatever changed since the last call. Called on every message the sensor sends. */
    synchronized void capture() {
        if (dir == null || !standby.active()) {
            return;
        }
        Reading r = source.get();
        if (r == null) {
            return;
        }
        float[] now = SensorLog.flatten(r);
        long at = clock.get().toEpochMilli();
        try {
            if (writer == null || at / HOUR != hour) {
                start(at, now);
                written = at;
            } else {
                // A moment of its own for what each message changed, so playing back tells one message from the
                // next: two heard in the same millisecond are a millisecond apart in the file.
                long when = Math.max(at, written + 1);
                for (int i = 0; i < now.length; i++) {
                    if (SensorLog.differ(now[i], last[i])) {
                        writer.change(when, i, now[i]);
                        written = when;
                    }
                }
            }
            last = now;
            failing = false;
        } catch (IOException e) {
            if (!failing) {
                log.warn("Could not record the sensor in {}: {}", dir, e.getMessage());
            }
            failing = true;
            finish();
        }
    }

    private void start(long at, float[] now) throws IOException {
        finish();
        Files.createDirectories(dir);
        if (Files.getFileStore(dir).getUsableSpace() < MIN_FREE) {
            throw new IOException("less than " + (MIN_FREE >> 30) + " GB free on the disk, paused");
        }
        Path day = dir.resolve(Instant.ofEpochMilli(at).atZone(ZoneOffset.UTC).toLocalDate().toString());
        Files.createDirectories(day);
        file = day.resolve(at + ".rec");
        writer = new SensorLog.Writer(Files.newOutputStream(file), at, now);
        hour = at / HOUR;
    }

    /** Closes the current hour's file and compresses it. */
    private void finish() {
        if (writer == null) {
            return;
        }
        try {
            writer.close();
            compress(file);
        } catch (IOException e) {
            log.warn("Could not close the sensor recording {}: {}", file.getFileName(), e.getMessage());
        }
        writer = null;
        file = null;
    }

    /** Puts what has been heard on the disk: at most a second is lost if the app stops without warning. */
    @Scheduled(fixedRate = 1000)
    synchronized void flush() {
        if (writer == null) {
            return;
        }
        try {
            writer.flush();
        } catch (IOException e) {
            log.warn("Could not write the sensor recording {}: {}", file.getFileName(), e.getMessage());
            finish();
        }
    }

    /** Deletes the hours older than the days kept, and any day folder left empty. */
    @Scheduled(fixedRate = 3_600_000, initialDelay = 3_600_000)
    synchronized void prune() {
        if (dir == null || !standby.active()) {
            return;
        }
        clearOld(dir, clock.get().toEpochMilli() - keep.toMillis(), file);
    }

    /**
     * Deletes the hours recorded in {@code dir} that ended before {@code cutoff}, and any day folder left empty;
     * never {@code open}, the file being written.
     */
    static void clearOld(Path dir, long cutoff, Path open) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (DirectoryStream<Path> days = Files.newDirectoryStream(dir, Files::isDirectory)) {
            for (Path day : days) {
                try (Stream<Path> files = Files.list(day)) {
                    for (Path f : files.toList()) {
                        Long start = startOf(f);
                        // A file holds at most the hour it starts in.
                        if (start != null && start / HOUR * HOUR + HOUR <= cutoff && !f.equals(open)) {
                            Files.deleteIfExists(f);
                        }
                    }
                }
                try (Stream<Path> left = Files.list(day)) {
                    if (left.findAny().isEmpty()) {
                        Files.deleteIfExists(day);
                    }
                }
            }
        } catch (IOException e) {
            log.warn("Could not clear out old sensor recordings in {}: {}", dir, e.getMessage());
        }
    }

    /** A file left uncompressed when the app last stopped without warning: still readable, just bigger. */
    private void compressLeftovers() {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> all = Files.walk(dir, 2)) {
            for (Path f : all.filter(p -> p.toString().endsWith(".rec")).toList()) {
                compress(f);
            }
        } catch (IOException e) {
            log.warn("Could not compress old sensor recordings in {}: {}", dir, e.getMessage());
        }
    }

    private static void compress(Path f) throws IOException {
        Path gz = f.resolveSibling(f.getFileName() + ".gz");
        Path tmp = f.resolveSibling(f.getFileName() + ".gz.tmp");
        try (InputStream in = Files.newInputStream(f); OutputStream out = new GZIPOutputStream(Files.newOutputStream(tmp))) {
            in.transferTo(out);
        }
        Files.move(tmp, gz, StandardCopyOption.REPLACE_EXISTING);
        Files.delete(f);
    }

    /** When a recording starts, from its name; null for anything else in the folder. */
    static Long startOf(Path f) {
        String name = f.getFileName().toString();
        int dot = name.indexOf('.');
        try {
            return dot > 0 && name.startsWith(".rec", dot) ? Long.parseLong(name.substring(0, dot)) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @PreDestroy
    synchronized void stop() {
        finish();
    }

    /** Closes and compresses the hour so far; the other copy starts a new file with what it hears next. */
    @Override
    public synchronized void release() {
        finish();
    }

    @Override
    public synchronized void take() {
        if (dir != null) {
            compressLeftovers();
            prune();
        }
    }
}
