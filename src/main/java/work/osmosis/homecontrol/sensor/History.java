package work.osmosis.homecontrol.sensor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * The week the {@link Recorder} keeps, played back: what the sensor said at any moment of it, and an outline of
 * when anyone was there, minute by minute, for a slider to show.
 *
 * <p>Only reads the files. An hour that is finished never changes, so its outline is worked out once; the hour
 * being written is read again each time. One hour is kept in memory in full, since a slider tends to stay in one.
 */
@Service
public class History {

    private static final Logger log = LoggerFactory.getLogger(History.class);
    static final long MINUTE = 60_000;
    private static final long HOUR = 3_600_000;
    /** Five readings a second, as the live stream sends them. */
    static final long FRAME_MS = 200;
    public static final int MAX_SECONDS = 30;
    /** A finished hour that went quiet for longer than this had stopped early (the app was down): nothing to show. */
    private static final long QUIET_MS = 60_000;

    /** Per minute: nothing recorded or the sensor away, nobody, someone the tracker can't place, or 1-3 people. */
    static final char NO_DATA = '.', NOBODY = '0', UNPLACED = 's';

    /** When the outline starts, how long each letter covers, and one letter per minute ({@code .0s123}). */
    public record Outline(long from, long step, String minutes) {
    }

    /** One moment played back; {@code reading} is null where nothing was recorded. */
    public record Frame(long at, Reading reading) {
    }

    private final Path dir;
    private final Duration keep;
    private final Supplier<Instant> clock;
    private final Map<Path, Minutes> finished = new HashMap<>();
    private Hour hour;

    @Autowired
    public History(@Value("${home.sensor.record-dir:}") String dir, @Value("${home.sensor.keep-days:7}") int keepDays) {
        this(dir.isBlank() ? null : Path.of(dir), Duration.ofDays(keepDays), Instant::now);
    }

    History(Path dir, Duration keep, Supplier<Instant> clock) {
        this.dir = dir;
        this.keep = keep;
        this.clock = clock;
    }

    /** Every minute of the days kept, oldest first, up to the current one. */
    public synchronized Outline outline() {
        long now = clock.get().toEpochMilli();
        long from = (now - keep.toMillis()) / MINUTE * MINUTE;
        char[] out = new char[(int) ((now - from) / MINUTE) + 1];
        Arrays.fill(out, NO_DATA);
        TreeMap<Long, Path> files = files();
        finished.keySet().retainAll(files.values());
        for (Path f : files.values()) {
            Long start = Recorder.startOf(f);
            if (start / HOUR * HOUR + HOUR <= from) {
                continue;
            }
            Minutes m = finished.get(f);
            if (m == null) {
                try {
                    m = minutes(f);
                } catch (IOException e) {
                    log.debug("Skipping the sensor recording {}: {}", f.getFileName(), e.getMessage());
                    continue;
                }
                if (f.toString().endsWith(".gz")) {
                    finished.put(f, m);
                }
            }
            // The hour being written runs up to now, even through a quiet spell: things stand as last said.
            int upTo = f.toString().endsWith(".gz") ? m.levels().length : (int) (now / MINUTE - m.first() + 1);
            for (int i = 0; i < upTo; i++) {
                long at = (m.first() + i) * MINUTE;
                int k = (int) ((at - from) / MINUTE);
                char c = i < m.levels().length ? m.levels()[i] : m.held();
                if (at >= from && k < out.length && rank(c) > rank(out[k])) {
                    out[k] = c;
                }
            }
        }
        return new Outline(from, MINUTE, new String(out));
    }

    /**
     * The sensor at {@code at}, then five times a second for the given seconds: a single moment with none, a stretch
     * to play with more. Nothing at all while no recording is kept.
     */
    public synchronized List<Frame> frames(long at, int seconds) {
        List<Frame> out = new ArrayList<>();
        if (dir == null) {
            return out;
        }
        long now = clock.get().toEpochMilli();
        int count = 1 + (int) (Math.max(0, Math.min(seconds, MAX_SECONDS)) * 1000L / FRAME_MS);
        TreeMap<Long, Path> files = null;
        Hour h = null;
        int next = 0;
        float[] v = null;
        long heard = 0;
        for (int i = 0; i < count; i++) {
            long t = at + i * FRAME_MS;
            if (t > now) {
                break;
            }
            if (h == null || !h.covers(t)) {
                if (files == null) {
                    files = files();
                }
                h = load(files, t);
                if (h == null) {
                    out.add(new Frame(t, null));
                    continue;
                }
                v = h.values.clone();
                heard = h.start;
                next = 0;
            }
            while (next < h.count && h.at[next] <= t) {
                v[h.field[next]] = h.value[next];
                heard = h.at[next];
                next++;
            }
            // Past the end of a finished hour's changes, the app had stopped early; the hour being written just
            // hasn't heard anything new, and things still stand as last said.
            boolean quiet = h.finished && next >= h.count && t - heard > QUIET_MS;
            out.add(new Frame(t, quiet ? null : SensorLog.unflatten(v, Instant.ofEpochMilli(heard))));
        }
        return out;
    }

    /** The hour holding {@code t}, from memory if it's the one read last and hasn't grown since. */
    private Hour load(TreeMap<Long, Path> files, long t) {
        Map.Entry<Long, Path> e = files.floorEntry(t);
        if (e == null || e.getKey() / HOUR != t / HOUR) {
            return null;
        }
        Path f = e.getValue();
        try {
            long size = Files.size(f);
            if (hour == null || !hour.file.equals(f) || hour.size != size) {
                hour = Hour.read(f, size);
            }
            return hour;
        } catch (NoSuchFileException gone) {
            // compressed or deleted since the folder was listed: fine, the next look finds it
            return null;
        } catch (IOException ex) {
            log.debug("Could not read the sensor recording {}: {}", f.getFileName(), ex.getMessage());
            return null;
        }
    }

    /** The recordings by when they start; while an hour is being compressed, the compressed copy wins. */
    private TreeMap<Long, Path> files() {
        TreeMap<Long, Path> files = new TreeMap<>();
        if (dir == null || !Files.isDirectory(dir)) {
            return files;
        }
        try (Stream<Path> all = Files.walk(dir, 2)) {
            all.filter(p -> {
                String n = p.getFileName().toString();
                return n.endsWith(".rec") || n.endsWith(".rec.gz");
            }).forEach(p -> {
                Long start = Recorder.startOf(p);
                if (start != null) {
                    files.merge(start, p, (a, b) -> a.toString().endsWith(".gz") ? a : b);
                }
            });
        } catch (IOException | java.io.UncheckedIOException e) {
            log.debug("Could not list the sensor recordings in {}: {}", dir, e.getMessage());
        }
        return files;
    }

    /** One file's minutes: the busiest moment of each, from its first minute to its last change, and how it ended. */
    record Minutes(long first, char[] levels, char held) {
    }

    static Minutes minutes(Path f) throws IOException {
        final class Outliner implements SensorLog.Changes {
            final StringBuilder levels = new StringBuilder();
            float[] v;
            long first;
            long minute;
            char best;

            @Override
            public void start(long at, float[] values) {
                v = values.clone();
                first = minute = at / MINUTE;
                best = level(v);
            }

            @Override
            public void change(long at, int field, float value) {
                long m = at / MINUTE;
                if (m != minute) {
                    // Close the minute just gone, and any quiet ones after it, which kept how things stood.
                    levels.append(best);
                    char held = level(v);
                    for (long k = minute + 1; k < m; k++) {
                        levels.append(held);
                    }
                    minute = m;
                    best = held;
                }
                v[field] = value;
                best = busier(best, level(v));
            }
        }
        Outliner o = new Outliner();
        SensorLog.read(f, o);
        o.levels.append(o.best);
        return new Minutes(o.first, o.levels.toString().toCharArray(), level(o.v));
    }

    /** What a row of values says about the room, as one letter. */
    static char level(float[] v) {
        if (v[SensorLog.ONLINE] != 1) {
            return NO_DATA;
        }
        int people = 0;
        for (int n = 0; n < LivingSensor.TARGETS; n++) {
            if (!Float.isNaN(v[SensorLog.TARGETS + n * 4])) {
                people++;
            }
        }
        if (people > 0) {
            return (char) ('0' + people);
        }
        return v[SensorLog.TRACKER_PRESENCE] == 1 || v[SensorLog.RANGE_PRESENCE] == 1 ? UNPLACED : NOBODY;
    }

    private static int rank(char c) {
        return switch (c) {
            case NO_DATA -> 0;
            case NOBODY -> 1;
            case UNPLACED -> 2;
            default -> 2 + c - '0';
        };
    }

    private static char busier(char a, char b) {
        return rank(b) > rank(a) ? b : a;
    }

    /** One file read in full, as columns, so an hour of thirty changes a second stays a few megabytes. */
    private static final class Hour implements SensorLog.Changes {
        final Path file;
        final long size;
        final boolean finished;
        long start;
        float[] values;
        long[] at = new long[1024];
        byte[] field = new byte[1024];
        float[] value = new float[1024];
        int count;

        private Hour(Path file, long size) {
            this.file = file;
            this.size = size;
            this.finished = file.toString().endsWith(".gz");
        }

        @Override
        public void start(long at, float[] values) {
            this.start = at;
            this.values = values;
        }

        static Hour read(Path f, long size) throws IOException {
            Hour h = new Hour(f, size);
            SensorLog.read(f, h);
            return h;
        }

        @Override
        public void change(long t, int f, float v) {
            if (count == at.length) {
                at = Arrays.copyOf(at, count * 2);
                field = Arrays.copyOf(field, count * 2);
                value = Arrays.copyOf(value, count * 2);
            }
            at[count] = t;
            field[count] = (byte) f;
            value[count] = v;
            count++;
        }

        boolean covers(long t) {
            return t >= start && t / HOUR == start / HOUR;
        }
    }
}
