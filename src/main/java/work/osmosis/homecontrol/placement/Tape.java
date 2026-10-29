package work.osmosis.homecontrol.placement;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.SensorLog;

/**
 * What one hour of the sensor's recording says about where it stands: the spots people stayed at, as the tracker saw
 * them; the times it went away for a while (unplugged to be moved, or the network dropping); and how the
 * empty room echoed to the range radar, and what was right in front of it, every five minutes. A sensor that is moved
 * without being unplugged echoes differently from then on: the empty room's echo holds steady for days, a
 * strong still echo at the nearest band and almost nothing beyond, and the nearest bands drop to about 0 after a move.
 */
record Tape(List<Stay> stays, List<Away> aways, Echo echo, List<Near> near) {

    /** Someone stayed within {@link #STAY_NEAR} metres for {@code seconds}, around this tracker position. */
    record Stay(long at, double x, double y, double seconds) {
    }

    /** The sensor went away at {@code from} and was back at {@code to}. */
    record Away(long from, long to) {
    }

    /** The still echo of each band while nobody had been tracked for a minute, averaged over {@code seconds}. */
    record Echo(long hour, int seconds, double[] still) {
    }

    /**
     * The still echo of the bands within {@link #NEAR} metres, summed, over the {@link #WINDOW} from {@code at}: the
     * middle of its {@code seconds} with nobody tracked that close, since someone standing there echoes too.
     */
    record Near(long at, int seconds, double still) {
    }

    /** Readings are looked at twice a second. */
    static final long TICK = 500;
    /** A stay: this long within this far of where it started, with no break in sight longer than {@link #BREAK}. */
    static final double STAY_SECONDS = 15, STAY_NEAR = 0.5;
    static final long BREAK = 3000;
    /** Gone at least this long counts as away: long enough to unplug and plug back in. */
    static final long AWAY = 20_000;
    /** The room counts as empty this long after the tracker last saw anyone. */
    static final long EMPTY = 60_000;
    /** What's right in front of it: the two nearest bands, 0.75 m each, read in stretches of five minutes. */
    static final double NEAR = 1.5;
    static final int NEAR_GATES = 2, NEAR_SECONDS = 60;
    static final long WINDOW = 300_000;
    private static final int SLOTS = 3;

    static Tape read(Path file) throws IOException {
        Reader r = new Reader();
        SensorLog.read(file, r);
        return r.finish();
    }

    static Tape read(SensorLog.Recording recording) {
        Reader r = new Reader();
        r.start(recording.start(), recording.values());
        for (SensorLog.Change c : recording.changes()) {
            r.change(c.at(), c.field(), c.value());
        }
        return r.finish();
    }

    private static final class Reader implements SensorLog.Changes {
        final List<Stay> stays = new ArrayList<>();
        final List<Away> aways = new ArrayList<>();
        final double[] still = new double[LivingSensor.GATES];
        final Run[] runs = new Run[SLOTS];
        final List<Near> near = new ArrayList<>();
        final double[] stretch = new double[(int) (WINDOW / 1000) + 1];
        int heard;
        float[] v;
        long next, seen, start, last, window;
        Long gone;
        int quiet;

        @Override
        public void start(long at, float[] values) {
            v = values.clone();
            if (v.length < SensorLog.FIELDS) {
                v = java.util.Arrays.copyOf(v, SensorLog.FIELDS);
            }
            start = at;
            next = at;
            seen = at;
            last = at;
        }

        @Override
        public void change(long at, int field, float value) {
            while (next <= at) {
                look(next);
                next += TICK;
            }
            if (field < v.length) {
                v[field] = value;
            }
            last = at;
        }

        void look(long t) {
            if (v[SensorLog.ONLINE] != 1) {
                if (gone == null) {
                    gone = t;
                }
                for (int s = 0; s < SLOTS; s++) {
                    end(s);
                }
                return;
            }
            if (gone != null) {
                if (t - gone >= AWAY) {
                    aways.add(new Away(gone, t));
                }
                gone = null;
            }
            boolean close = false;
            for (int s = 0; s < SLOTS; s++) {
                float x = v[SensorLog.TARGETS + s * 4], y = v[SensorLog.TARGETS + s * 4 + 1];
                if (Float.isNaN(x) || Float.isNaN(y)) {
                    if (runs[s] != null && t - runs[s].last > BREAK) {
                        end(s);
                    }
                    continue;
                }
                seen = t;
                close |= Math.hypot(x, y) < NEAR;
                Run r = runs[s];
                if (r != null && t - r.last <= BREAK && Math.hypot(x - r.x(), y - r.y()) < STAY_NEAR) {
                    r.add(t, x, y);
                } else {
                    end(s);
                    runs[s] = new Run(t, x, y);
                }
            }
            if ((t - start) % 1000 == 0 && !close) {
                double e = 0;
                for (int g = 0; g < NEAR_GATES; g++) {
                    e += v[SensorLog.STILL_GATES + g];
                }
                if (!Double.isNaN(e)) {
                    hear(t, e);
                }
            }
            if ((t - start) % 1000 == 0 && t - seen >= EMPTY) {
                for (int g = 0; g < still.length; g++) {
                    if (Float.isNaN(v[SensorLog.STILL_GATES + g])) {
                        return;
                    }
                }
                for (int g = 0; g < still.length; g++) {
                    still[g] += v[SensorLog.STILL_GATES + g];
                }
                quiet++;
            }
        }

        /** Adds a second's echo right in front of it to its stretch, closing the one before. */
        void hear(long t, double e) {
            long w = t / WINDOW * WINDOW;
            if (w != window) {
                close();
                window = w;
            }
            if (heard < stretch.length) {
                stretch[heard++] = e;
            }
        }

        void close() {
            if (heard >= NEAR_SECONDS) {
                double[] e = java.util.Arrays.copyOf(stretch, heard);
                java.util.Arrays.sort(e);
                near.add(new Near(window, heard, e[heard / 2]));
            }
            heard = 0;
        }

        void end(int s) {
            Run r = runs[s];
            runs[s] = null;
            if (r != null && (r.last - r.first) / 1000.0 >= STAY_SECONDS) {
                stays.add(new Stay(r.first, r.x(), r.y(), (r.last - r.first) / 1000.0));
            }
        }

        Tape finish() {
            while (next <= last) {
                look(next);
                next += TICK;
            }
            for (int s = 0; s < SLOTS; s++) {
                end(s);
            }
            close();
            double[] mean = still.clone();
            for (int g = 0; g < mean.length; g++) {
                mean[g] = quiet > 0 ? mean[g] / quiet : 0;
            }
            return new Tape(List.copyOf(stays), List.copyOf(aways), new Echo(start, quiet, mean), List.copyOf(near));
        }
    }

    /** One slot's run of positions close together. */
    private static final class Run {
        final long first;
        long last;
        double sx, sy;
        int n;

        Run(long t, double x, double y) {
            first = t;
            add(t, x, y);
        }

        void add(long t, double x, double y) {
            last = t;
            sx += x;
            sy += y;
            n++;
        }

        double x() {
            return sx / n;
        }

        double y() {
            return sy / n;
        }
    }
}
