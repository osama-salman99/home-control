package work.osmosis.homecontrol.sensor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongPredicate;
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
 *
 * <p>The air is charted too: each hour's CO2 level summed into short slots once, so a week's chart adds up a few
 * thousand slots rather than reading every change again.
 */
@Service
public class History {

    private static final Logger log = LoggerFactory.getLogger(History.class);
    static final long MINUTE = 60_000;
    private static final long HOUR = 3_600_000;
    /** Five readings a second, as the live stream sends them. */
    public static final long FRAME_MS = 200;
    public static final int MAX_SECONDS = 30;
    /** A finished hour that went quiet for longer than this had stopped early (the app was down): nothing to show. */
    private static final long QUIET_MS = 60_000;

    /** Per minute: nothing recorded or the sensor away, nobody, someone the tracker can't place, or 1-3 people. */
    static final char NO_DATA = '.', NOBODY = '0', UNPLACED = 's';

    /** The air is summed in slots this long; a chart's step is a whole number of them. */
    static final long SLOT = 15_000;
    private static final int SLOTS = (int) (HOUR / SLOT);
    /** Just after the sensor comes back its first readings are off (the light can read hundreds of lux in the dark for a few seconds). */
    static final long SETTLE_MS = 15_000;

    /** What a chart can show. */
    public enum Air {
        CO2(SensorLog.CO2),
        LIGHT(SensorLog.LIGHT);

        final int field;

        Air(int field) {
            this.field = field;
        }
    }

    /** How far back a chart reaches, and how long each of its points covers. */
    public enum Span {
        HOUR(Duration.ofHours(1), Duration.ofSeconds(15)),
        DAY(Duration.ofDays(1), Duration.ofMinutes(5)),
        WEEK(Duration.ofDays(7), Duration.ofMinutes(30));

        final long span, step;

        Span(Duration span, Duration step) {
            this.span = span.toMillis();
            this.step = step.toMillis();
        }
    }

    /**
     * A chart's line: when its first point starts, how long each covers, and the average, lowest and highest value
     * in each; null where nothing was heard. The last point is the one holding now.
     */
    public record Series(long from, long step, Float[] mean, Float[] low, Float[] high) {
    }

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
    private final Map<Path, Slots> summed = new HashMap<>();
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
        return sampled(at, 1 + (int) (Math.max(0, Math.min(seconds, MAX_SECONDS)) * 1000L / FRAME_MS), FRAME_MS);
    }

    /**
     * The sensor at {@code at} and then every {@code step} ms, {@code count} times in all: for going through hours of
     * a recording, where five looks a second would be far too many.
     */
    public synchronized List<Frame> sampled(long at, int count, long step) {
        List<Frame> out = new ArrayList<>();
        if (dir == null) {
            return out;
        }
        long now = clock.get().toEpochMilli();
        TreeMap<Long, Path> files = null;
        Hour h = null;
        long until = 0;
        int next = 0;
        float[] v = null;
        long heard = 0;
        for (int i = 0; i < count; i++) {
            long t = at + i * step;
            if (t > now) {
                break;
            }
            if (h == null || t >= until || !h.covers(t)) {
                if (files == null) {
                    // Any moment of the year kept, not only the days shown: what the shadow model learns from.
                    files = files(Instant.ofEpochMilli(at).minus(Duration.ofDays(1)));
                }
                h = load(files, t);
                // Every restart of the app begins a new file, also within the hour.
                Long after = files.higherKey(t);
                until = after == null ? Long.MAX_VALUE : after;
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

    /** The air over the given span, as it stood moment by moment, summed into the span's steps. */
    public synchronized Series series(Air what, Span span) {
        long now = clock.get().toEpochMilli();
        int count = (int) (span.span / span.step);
        long from = (now / span.step + 1) * span.step - count * span.step;
        double[] sum = new double[count];
        long[] ms = new long[count];
        float[] low = new float[count], high = new float[count];
        Arrays.fill(low, Float.NaN);
        Arrays.fill(high, Float.NaN);
        for (Slots s : hours(from, now)) {
            int k = what.ordinal();
            for (int i = 0; i < SLOTS; i++) {
                int d = s.ms[k][i];
                long at = s.hour + i * SLOT;
                if (d == 0 || at < from) {
                    continue;
                }
                int b = (int) ((at - from) / span.step);
                if (b >= count) {
                    break;
                }
                sum[b] += (double) s.mean[k][i] * d;
                ms[b] += d;
                low[b] = Float.isNaN(low[b]) ? s.low[k][i] : Math.min(low[b], s.low[k][i]);
                high[b] = Float.isNaN(high[b]) ? s.high[k][i] : Math.max(high[b], s.high[k][i]);
            }
        }
        Float[] mean = new Float[count], lo = new Float[count], hi = new Float[count];
        for (int b = 0; b < count; b++) {
            if (ms[b] > 0) {
                mean[b] = (float) (sum[b] / ms[b]);
                lo[b] = low[b];
                hi[b] = high[b];
            }
        }
        return new Series(from, span.step, mean, lo, hi);
    }

    /**
     * The most it held for a whole minute in the days kept: over every four slots in a row that were all heard
     * throughout, the lowest it fell to; then the highest of those. A passing flash or a lamp switched on for a few
     * seconds doesn't count. Empty when no minute was heard whole.
     */
    public Float heldMax(Air what) {
        return heldMax(what, at -> true);
    }

    /** As {@link #heldMax(Air)}, over only the slots whose start {@code when} takes (all daytime, say). */
    public synchronized Float heldMax(Air what, LongPredicate when) {
        long now = clock.get().toEpochMilli();
        int k = what.ordinal();
        TreeMap<Long, Float> lows = new TreeMap<>();
        for (Slots s : hours(0, now)) {
            for (int i = 0; i < SLOTS; i++) {
                if (s.ms[k][i] >= SLOT && when.test(s.hour + i * SLOT)) {
                    lows.merge(s.hour + i * SLOT, s.low[k][i], Math::min);
                }
            }
        }
        int run = (int) (MINUTE / SLOT);
        Float best = null;
        ArrayDeque<Map.Entry<Long, Float>> window = new ArrayDeque<>();
        for (Map.Entry<Long, Float> e : lows.entrySet()) {
            if (!window.isEmpty() && e.getKey() - window.peekLast().getKey() != SLOT) {
                window.clear();
            }
            window.addLast(e);
            if (window.size() > run) {
                window.removeFirst();
            }
            if (window.size() == run) {
                float held = window.stream().map(Map.Entry::getValue).min(Float::compare).orElseThrow();
                best = best == null ? held : Math.max(best, held);
            }
        }
        return best;
    }

    /** Every recorded hour that reaches past {@code from}, summed; finished ones are kept, the one being written is read again. */
    private List<Slots> hours(long from, long now) {
        TreeMap<Long, Path> files = files();
        summed.keySet().retainAll(files.values());
        Path latest = files.isEmpty() ? null : files.lastEntry().getValue();
        List<Slots> out = new ArrayList<>();
        for (Path f : files.values()) {
            Long start = Recorder.startOf(f);
            if (start / HOUR * HOUR + HOUR <= from) {
                continue;
            }
            boolean done = f.toString().endsWith(".gz");
            Slots s = summed.get(f);
            if (s == null) {
                try {
                    s = slots(f, f.equals(latest) && !done ? now : Long.MAX_VALUE);
                } catch (IOException e) {
                    log.debug("Skipping the sensor recording {}: {}", f.getFileName(), e.getMessage());
                    continue;
                }
                if (done) {
                    summed.put(f, s);
                }
            }
            out.add(s);
        }
        return out;
    }

    /** One file's air: for each slot of its hour, how long anything was heard, and the average, lowest and highest. */
    record Slots(long hour, int[][] ms, float[][] mean, float[][] low, float[][] high) {
    }

    /**
     * Sums one file. A finished one counts up to its last change and a little beyond, as {@link #frames} plays it;
     * the one being written counts up to {@code now}.
     */
    static Slots slots(Path f, long now) throws IOException {
        final Air[] air = Air.values();
        final class Summer implements SensorLog.Changes {
            long hour;
            float[] v;
            long since;
            long heard;
            long settled;
            final double[][] sum = new double[air.length][SLOTS];
            final int[][] ms = new int[air.length][SLOTS];
            final float[][] low = new float[air.length][SLOTS], high = new float[air.length][SLOTS];

            @Override
            public void start(long at, float[] values) {
                hour = at / HOUR * HOUR;
                v = values.clone();
                since = heard = settled = at;
                for (int k = 0; k < air.length; k++) {
                    Arrays.fill(low[k], Float.NaN);
                    Arrays.fill(high[k], Float.NaN);
                }
            }

            @Override
            public void change(long at, int field, float value) {
                heard = at;
                if (field != SensorLog.ONLINE && Arrays.stream(air).noneMatch(a -> a.field == field)) {
                    return;
                }
                add(since, at);
                since = at;
                if (field == SensorLog.ONLINE && value == 1 && v[field] != 1) {
                    settled = at + SETTLE_MS;
                }
                v[field] = value;
            }

            /** The values as they stood from one moment to the next, while the sensor was there and had settled. */
            void add(long from, long to) {
                if (v[SensorLog.ONLINE] != 1) {
                    return;
                }
                for (int k = 0; k < air.length; k++) {
                    float x = v[air[k].field];
                    if (Float.isNaN(x)) {
                        continue;
                    }
                    for (long t = Math.max(from, settled); t < to; ) {
                        int i = (int) ((t - hour) / SLOT);
                        if (i >= SLOTS) {
                            break;
                        }
                        long end = Math.min(to, hour + (i + 1) * SLOT);
                        int d = (int) (end - t);
                        sum[k][i] += (double) x * d;
                        ms[k][i] += d;
                        low[k][i] = Float.isNaN(low[k][i]) ? x : Math.min(low[k][i], x);
                        high[k][i] = Float.isNaN(high[k][i]) ? x : Math.max(high[k][i], x);
                        t = end;
                    }
                }
            }
        }
        Summer s = new Summer();
        SensorLog.read(f, s);
        if (s.v == null) {
            throw new IOException("empty");
        }
        s.add(s.since, Math.min(s.hour + HOUR, now == Long.MAX_VALUE ? s.heard + QUIET_MS : now));
        float[][] mean = new float[air.length][SLOTS];
        for (int k = 0; k < air.length; k++) {
            for (int i = 0; i < SLOTS; i++) {
                mean[k][i] = s.ms[k][i] == 0 ? Float.NaN : (float) (s.sum[k][i] / s.ms[k][i]);
            }
        }
        return new Slots(s.hour, s.ms, mean, s.low, s.high);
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
        return files(clock.get().minus(keep).minus(Duration.ofDays(1)));
    }

    /**
     * When the sensor was last heard live, looking back up to a month: the sensor itself only knows since the app
     * last started, which after a deploy would make a week-old silence look a minute old. Null when no recording
     * holds a live moment.
     */
    public synchronized Instant lastLive() {
        TreeMap<Long, Path> files = files(clock.get().minus(Duration.ofDays(31)));
        for (Path f : files.descendingMap().values()) {
            final long[] last = {-1};
            try {
                SensorLog.read(f, new SensorLog.Changes() {
                    boolean on;

                    @Override
                    public void start(long at, float[] values) {
                        on = values[SensorLog.ONLINE] == 1;
                        if (on) {
                            last[0] = at;
                        }
                    }

                    @Override
                    public void change(long at, int field, float value) {
                        if (on) {
                            last[0] = at;
                        }
                        if (field == SensorLog.ONLINE) {
                            on = value == 1;
                        }
                    }
                });
            } catch (IOException e) {
                log.debug("Skipping the sensor recording {}: {}", f.getFileName(), e.getMessage());
                continue;
            }
            if (last[0] >= 0) {
                return Instant.ofEpochMilli(last[0]);
            }
        }
        return null;
    }

    /** The recordings from the day {@code from} falls on. */
    private TreeMap<Long, Path> files(Instant from) {
        TreeMap<Long, Path> files = new TreeMap<>();
        if (dir == null || !Files.isDirectory(dir)) {
            return files;
        }
        // The recording reaches back a year; only the day folders the days shown reach into are read, a day
        // either side for the hours that straddle midnight, so a year of files is not listed on every look.
        String first = from.atZone(java.time.ZoneOffset.UTC).toLocalDate().toString();
        try (Stream<Path> top = Files.list(dir)) {
            for (Path p : top.toList()) {
                if (!Files.isDirectory(p)) {
                    add(files, p);
                } else if (p.getFileName().toString().compareTo(first) >= 0) {
                    try (Stream<Path> day = Files.list(p)) {
                        day.forEach(f -> add(files, f));
                    }
                }
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            log.debug("Could not list the sensor recordings in {}: {}", dir, e.getMessage());
        }
        return files;
    }

    private static void add(TreeMap<Long, Path> files, Path p) {
        String n = p.getFileName().toString();
        Long start = n.endsWith(".rec") || n.endsWith(".rec.gz") ? Recorder.startOf(p) : null;
        if (start != null) {
            files.merge(start, p, (a, b) -> a.toString().endsWith(".gz") ? a : b);
        }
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
