package work.osmosis.homecontrol.sensor;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * The sensor's readings as a file: every change, at the moment it was heard, so they can be played back later.
 *
 * <p>A file starts with a header (a tag, the format's version, when it starts, and every value as it stood then),
 * followed by one record per change: milliseconds since the previous record, which value changed, and its new
 * value. That is six or seven bytes a change, so a day of the sensor's thirty-odd messages a second fits in
 * about 17 MB, and much less once compressed. The values are the ones {@link #flatten} lays out; a missing one is
 * NaN.
 *
 * <p>Files that start with more than {@link #LATE} values (since the tracker's readings come whole, 2026-12-31) also
 * tell one message from the next: everything a message changed has one moment, and the next message a later one
 * ({@link Recording#whole()}). In the files before, two messages heard in the same millisecond look like one.
 * {@link #LATE} is how much later than usual the tracker's reading was heard, so playing back, it counts for the
 * moment it was measured ({@link Reading#measuredAt}), as it did live.
 */
public final class SensorLog {

    private static final int TAG = 0x48435352; // "HCSR"
    private static final int VERSION = 1;

    /** Where each value sits. Targets take four each (x, y, speed, resolution), slot 1 first. */
    public static final int ONLINE = 0, TRACKER_PRESENCE = 1, TRACKER_MOVING = 2, TRACKER_STILL = 3, TARGETS = 4,
            RANGE_PRESENCE = 16, RANGE_MOVING = 17, RANGE_STILL = 18, MOVING_DISTANCE = 19, STILL_DISTANCE = 20,
            MOVE_ENERGY = 21, STILL_ENERGY = 22, GATE = 23, MOVE_GATES = 24, STILL_GATES = MOVE_GATES + LivingSensor.GATES,
            CO2 = STILL_GATES + LivingSensor.GATES, TEMPERATURE = CO2 + 1, HUMIDITY = CO2 + 2,
            // CO2 + 3 was how light it was, until 2027: it stays empty, so older files read as they always did.
            LATE = CO2 + 4;
    public static final int FIELDS = LATE + 1;

    private SensorLog() {
    }

    /** A reading as the fixed row of values the file keeps. */
    public static float[] flatten(Reading r) {
        float[] v = new float[FIELDS];
        Arrays.fill(v, Float.NaN);
        v[ONLINE] = flag(r.online());
        Reading.Tracker t = r.tracker();
        v[TRACKER_PRESENCE] = flag(t.presence());
        v[TRACKER_MOVING] = flag(t.moving());
        v[TRACKER_STILL] = flag(t.still());
        for (Reading.Target p : t.targets()) {
            int at = TARGETS + (p.n() - 1) * 4;
            v[at] = (float) p.x();
            v[at + 1] = (float) p.y();
            v[at + 2] = (float) p.speed();
            v[at + 3] = number(p.resolution());
        }
        Reading.Range g = r.range();
        v[RANGE_PRESENCE] = flag(g.presence());
        v[RANGE_MOVING] = flag(g.moving());
        v[RANGE_STILL] = flag(g.still());
        v[MOVING_DISTANCE] = number(g.movingDistance());
        v[STILL_DISTANCE] = number(g.stillDistance());
        v[MOVE_ENERGY] = number(g.moveEnergy());
        v[STILL_ENERGY] = number(g.stillEnergy());
        v[GATE] = (float) g.gate();
        for (int i = 0; i < LivingSensor.GATES; i++) {
            v[MOVE_GATES + i] = number(g.moveGates().get(i));
            v[STILL_GATES + i] = number(g.stillGates().get(i));
        }
        Reading.Air a = r.air();
        v[CO2] = number(a.co2());
        v[TEMPERATURE] = number(a.temperature());
        v[HUMIDITY] = number(a.humidity());
        v[LATE] = number(r.late());
        return v;
    }

    /** A row of values back as a reading, as it stood when last heard at {@code heardAt}. */
    public static Reading unflatten(float[] v, Instant heardAt) {
        List<Reading.Target> targets = new ArrayList<>();
        for (int n = 1; n <= LivingSensor.TARGETS; n++) {
            int at = TARGETS + (n - 1) * 4;
            if (!Float.isNaN(v[at]) && !Float.isNaN(v[at + 1])) {
                targets.add(new Reading.Target(n, round(v[at]), round(v[at + 1]),
                        Float.isNaN(v[at + 2]) ? 0 : round(v[at + 2]), decimal(v[at + 3])));
            }
        }
        List<Integer> move = new ArrayList<>(), still = new ArrayList<>();
        for (int i = 0; i < LivingSensor.GATES; i++) {
            move.add(whole(v[MOVE_GATES + i]));
            still.add(whole(v[STILL_GATES + i]));
        }
        return new Reading(on(v[ONLINE]), heardAt,
                Reading.Tracker.heard(on(v[TRACKER_PRESENCE]), on(v[TRACKER_MOVING]), on(v[TRACKER_STILL]), targets),
                new Reading.Range(on(v[RANGE_PRESENCE]), on(v[RANGE_MOVING]), on(v[RANGE_STILL]),
                        decimal(v[MOVING_DISTANCE]), decimal(v[STILL_DISTANCE]), whole(v[MOVE_ENERGY]), whole(v[STILL_ENERGY]),
                        Float.isNaN(v[GATE]) ? 0.75 : round(v[GATE]), move, still),
                new Reading.Air(decimal(v[CO2]), decimal(v[TEMPERATURE]), decimal(v[HUMIDITY])),
                // A file from before whole readings has no such value: its readings count for when they were heard.
                v.length > LATE ? decimal(v[LATE]) : null);
    }

    private static boolean on(float f) {
        return f == 1;
    }

    /** To the millimetre: a float kept as a double would otherwise come back as 0.7879999876. */
    private static double round(float f) {
        return Math.round(f * 1000d) / 1000d;
    }

    private static Double decimal(float f) {
        return Float.isNaN(f) ? null : round(f);
    }

    private static Integer whole(float f) {
        return Float.isNaN(f) ? null : Math.round(f);
    }

    /** True if the two values differ, counting NaN as equal to itself. */
    static boolean differ(float a, float b) {
        return Float.floatToIntBits(a) != Float.floatToIntBits(b);
    }

    private static float flag(boolean on) {
        return on ? 1 : 0;
    }

    private static float number(Number n) {
        return n == null ? Float.NaN : n.floatValue();
    }

    /** Writes one file. Nothing reaches the disk until {@link #flush()} or {@link #close()}. */
    public static final class Writer implements Closeable {

        private final DataOutputStream out;
        private long last;

        Writer(OutputStream target, long start, float[] values) throws IOException {
            out = new DataOutputStream(new BufferedOutputStream(target, 1 << 16));
            out.writeInt(TAG);
            out.writeByte(VERSION);
            out.writeLong(start);
            out.writeByte(values.length);
            for (float v : values) {
                out.writeFloat(v);
            }
            last = start;
        }

        void change(long at, int field, float value) throws IOException {
            long gap = Math.max(0, at - last);
            while (gap >= 0x80) {
                out.writeByte((int) (gap & 0x7f) | 0x80);
                gap >>>= 7;
            }
            out.writeByte((int) gap);
            out.writeByte(field);
            out.writeFloat(value);
            last = Math.max(last, at);
        }

        void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() throws IOException {
            out.close();
        }
    }

    /** One change as read back: when (milliseconds since 1970), which value, and what it became. */
    public record Change(long at, int field, float value) {
    }

    /** A whole file read back: when it starts, every value as it stood then, and each change after. */
    public record Recording(long start, float[] values, List<Change> changes) {

        /** Whether changes with one moment are one message's, and the next message's have a later one. */
        public boolean whole() {
            return values.length > LATE;
        }
    }

    /** Told the values a file starts with, then each change in turn, as it is read. */
    @FunctionalInterface
    public interface Changes {
        default void start(long at, float[] values) {
        }

        void change(long at, int field, float value);
    }

    /**
     * Reads a file, plain or compressed. A file cut short (the app stopped mid-write) gives everything before the
     * cut.
     */
    public static Recording read(Path file) throws IOException {
        List<Change> changes = new ArrayList<>();
        Header h = read(file, (at, field, value) -> changes.add(new Change(at, field, value)));
        return new Recording(h.start(), h.values(), changes);
    }

    /** When a file starts and every value as it stood then. */
    public record Header(long start, float[] values) {
    }

    /** Reads a file change by change, without holding them all, for the hours that are only summed up. */
    public static Header read(Path file, Changes each) throws IOException {
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(file), 1 << 16);
             DataInputStream in = new DataInputStream(file.toString().endsWith(".gz") ? new GZIPInputStream(raw) : raw)) {
            if (in.readInt() != TAG || in.readUnsignedByte() != VERSION) {
                throw new IOException("Not a sensor recording: " + file.getFileName());
            }
            long start = in.readLong();
            float[] values = new float[in.readUnsignedByte()];
            for (int i = 0; i < values.length; i++) {
                values[i] = in.readFloat();
            }
            each.start(start, values);
            long at = start;
            try {
                while (true) {
                    long gap = 0;
                    int shift = 0, b;
                    do {
                        b = in.readUnsignedByte();
                        gap |= (long) (b & 0x7f) << shift;
                        shift += 7;
                    } while ((b & 0x80) != 0);
                    int field = in.readUnsignedByte();
                    float value = in.readFloat();
                    at += gap;
                    // A field this version doesn't know (a newer file) is skipped, not mistaken for another.
                    if (field < values.length) {
                        each.change(at, field, value);
                    }
                }
            } catch (EOFException end) {
                // the end of the file, or a record cut short by a stop
            }
            return new Header(start, values);
        }
    }
}
