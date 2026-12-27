package work.osmosis.homecontrol.placement;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Works out where the sensors hang and which way they face from a walk past known spots. All of them are fitted
 * together: each must put the person on the dot they stood on, and wherever two of them saw the same person on the way
 * between dots they must agree, so a sensor that saw few dots is held in place by the others.
 *
 * <p>Nobody stands exactly on a dot and a tracker reads a body some decimetres off, so the spot stood on is itself
 * fitted, near its dot, and a reading far from everything else counts for little. Where a sensor hung before is a hint,
 * not a rule: its spot and height are measured by hand to a few decimetres, its facing hardly at all.
 */
final class WalkFit {

    /** What one sensor said while someone stood on a dot: each of the tracker's slots, as {x, y}. */
    record Sight(int dot, int sensor, List<double[]> seen) {
    }

    /** Where someone was asked to stand, and how far from it they may have stood (m). */
    record Dot(double x, double z, double within) {
        /** Standing on it, and standing as near as they could get. */
        static final double ON = 0.15, NEAR = 0.6;
    }

    /** One person seen by two sensors at the same moment, as each one's {x, y}. */
    record Pair(int a, double[] atA, int b, double[] atB) {
    }

    /**
     * The way of fitting, one higher each time it improves: the last walk is then fitted again by itself ({@link Walk}).
     * 2: what a sensor reads from beyond its {@link #REACH} is left out.
     */
    static final int VERSION = 2;
    /**
     * How far a tracker is rated to see (m, from the sensor itself). What it reads from further away is not to be
     * trusted: on a real walk one held a frozen ghost nearly 7 m off for half a minute while the person stood on two
     * other dots, and another read a dot the better part of a metre nearer than it was. Both pulled the fit over.
     */
    static final double REACH = 6.0;

    /** How far off a tracker reads, standing on a dot and walking (m). */
    private static final double READ = 0.25, WALKING = 0.5;
    /** How far a sensor may be from where it was said to hang (m), its height (m), its facing and its lean (degrees). */
    private static final double PLACE = 0.3, HEIGHT = 0.25, FACING = 40, LEAN = 8;
    /** The same for one that has clearly been moved. */
    private static final double PLACE_MOVED = 3;
    /** Off by more than this on average (m) from where it was said to hang, whichever way it faces, it was moved. */
    private static final double LOST = 0.8;
    /** All the shared moments together count for at most this many, so a long walk does not outweigh the dots. */
    private static final double PAIRS = 24;
    private static final int ROUNDS = 60;
    /**
     * The same hints for a nightly correction ({@link #nudge}), which has no dots to go by: a sensor stays within a
     * hand's width of where the walk put it, and a day's shared moments count for this many.
     */
    private static final double NUDGE_PLACE = 0.1, NUDGE_HEIGHT = 0.05, NUDGE_FACING = 4, NUDGE_LEAN = 2, NUDGE_PAIRS = 200;

    private final List<Dot> dots;
    private final List<Sight> sights;
    private final List<Pair> pairs;
    private final Map<Integer, Placement> first;
    private final double[] inner;
    /** Whether this is a nightly correction: no dots, every sensor free, and each held close to where it is. */
    private final boolean nudging;

    /**
     * @param dots  where the person was asked to stand
     * @param first where each sensor was said to hang, by number
     * @param inner the inside of the outer walls, {x0, z0, x1, z1}: a sensor that was moved hangs somewhere in there
     */
    WalkFit(List<Dot> dots, List<Sight> sights, List<Pair> pairs, Map<Integer, Placement> first, double[] inner) {
        this(dots, sights, pairs, first, inner, false);
    }

    private WalkFit(List<Dot> dots, List<Sight> sights, List<Pair> pairs, Map<Integer, Placement> first, double[] inner,
                    boolean nudging) {
        this.dots = dots;
        this.sights = sights;
        this.pairs = pairs;
        this.first = new TreeMap<>(first);
        this.inner = inner;
        this.nudging = nudging;
    }

    /**
     * A small correction with nobody walking: the places that make the sensors agree best on the moments two of them
     * saw the same person, each held close to where it is now. Shared moments say how the sensors stand to each other,
     * not where the walls are, so this can only keep a calibration from drifting; it cannot make one.
     */
    static Map<Integer, Placement> nudge(List<Pair> pairs, Map<Integer, Placement> at) {
        return new WalkFit(List.of(), List.of(), pairs, at, null, true).fit(Set.of(), -1);
    }

    /** Whether a tracker's reading is of something near enough for it to be trusted. */
    static boolean within(double x, double y) {
        return Math.hypot(x, y) <= REACH;
    }

    /** The place of every sensor; those in {@code kept} stay where they were, and {@code without} is left out (-1 for none). */
    Map<Integer, Placement> fit(Set<Integer> kept, int without) {
        List<Sight> use = sights.stream().filter(s -> s.dot() != without && first.containsKey(s.sensor())).toList();
        Map<Integer, Placement> at = new TreeMap<>(first);
        Map<Integer, Double> loose = new HashMap<>();
        for (int n : first.keySet()) {
            loose.put(n, PLACE);
            List<Sight> own = use.stream().filter(s -> s.sensor() == n).toList();
            if (kept.contains(n) || own.isEmpty()) {
                continue;
            }
            Placement p = first.get(n);
            Placement turned = best(own, List.of(new double[] {p.x(), p.z()}), p);
            // Four dots or more tell where a sensor hangs even when it is not where it was said to be.
            if (own.size() >= 4 && off(turned, own) > LOST && inner != null) {
                Placement moved = best(own, walls(), p);
                if (off(moved, own) < off(turned, own) / 2) {
                    turned = moved;
                    loose.put(n, PLACE_MOVED);
                }
            }
            at.put(n, turned);
        }
        List<Integer> free = at.keySet().stream().filter(n -> !kept.contains(n) && (nudging
                ? pairs.stream().anyMatch(p -> p.a() == n || p.b() == n) : use.stream().anyMatch(s -> s.sensor() == n))).toList();
        if (free.isEmpty()) {
            return at;
        }
        // Which of the tracker's slots is the person is settled by where the sensors are thought to hang, so again after each fit.
        for (int round = 0; round < 3; round++) {
            solve(at, free, use, loose);
        }
        return at;
    }

    /** How far a sensor at {@code p} puts the person from the dots they stood on, on average (m); 0 for no dots. */
    double off(Placement p, Collection<Sight> own) {
        return own.stream().mapToDouble(s -> miss(p, s)).average().orElse(0);
    }

    double miss(Placement p, Sight s) {
        return away(p, nearest(p, s), dots.get(s.dot()));
    }

    private static double away(Placement p, double[] seen, Dot dot) {
        double[] f = p.floor(seen[0], seen[1]);
        return Math.hypot(f[0] - dot.x(), f[1] - dot.z());
    }

    private double[] nearest(Placement p, Sight s) {
        Dot dot = dots.get(s.dot());
        return s.seen().stream().min(Comparator.comparingDouble(t -> away(p, t, dot))).orElseThrow();
    }

    /** The best of a coarse look: every spot given, facing every way, as high as it was said to hang. */
    private Placement best(List<Sight> own, List<double[]> spots, Placement said) {
        Placement best = said;
        double least = Double.MAX_VALUE;
        for (double[] at : spots) {
            for (int turn = 0; turn < 360; turn += 10) {
                Placement p = new Placement(at[0], at[1], said.height(), said.facing() + turn);
                double cost = own.stream().mapToDouble(s -> Math.min(1.5, miss(p, s))).sum()
                        + 0.02 * Math.abs(Math.IEEEremainder(turn, 360)) / FACING;
                if (cost < least) {
                    least = cost;
                    best = p;
                }
            }
        }
        return best;
    }

    private List<double[]> walls() {
        List<double[]> out = new ArrayList<>();
        for (double x = inner[0] + 0.1; x < inner[2]; x += 0.4) {
            for (double z = inner[1] + 0.1; z < inner[3]; z += 0.4) {
                out.add(new double[] {x, z});
            }
        }
        return out;
    }

    /** One least-squares fit (Levenberg-Marquardt) of the free sensors and the spots stood on, from where {@code at} has them. */
    private void solve(Map<Integer, Placement> at, List<Integer> free, List<Sight> use, Map<Integer, Double> loose) {
        List<double[]> picked = use.stream().map(s -> nearest(at.get(s.sensor()), s)).toList();
        int base = free.size() * 5;
        double[] v = new double[base + dots.size() * 2];
        for (int i = 0; i < free.size(); i++) {
            Placement p = at.get(free.get(i));
            // In units of about the same size, so one step suits all: metres, and tenths of a radian.
            v[i * 5] = p.x();
            v[i * 5 + 1] = p.z();
            v[i * 5 + 2] = p.height();
            v[i * 5 + 3] = Math.toRadians(p.facing());
            v[i * 5 + 4] = Math.toRadians(p.lean());
        }
        for (int d = 0; d < dots.size(); d++) {
            v[base + d * 2] = dots.get(d).x();
            v[base + d * 2 + 1] = dots.get(d).z();
        }
        double share = pairs.isEmpty() ? 0 : Math.sqrt(Math.min(1, (nudging ? NUDGE_PAIRS : PAIRS) / pairs.size()));
        double[] r = residuals(v, at, free, use, picked, loose, share);
        double cost = sum(r), damp = 1e-2;
        for (int round = 0; round < ROUNDS; round++) {
            int n = v.length;
            double[][] j = new double[n][];
            for (int k = 0; k < n; k++) {
                double keep = v[k], h = 1e-5;
                v[k] = keep + h;
                double[] up = residuals(v, at, free, use, picked, loose, share);
                v[k] = keep - h;
                double[] down = residuals(v, at, free, use, picked, loose, share);
                v[k] = keep;
                for (int i = 0; i < up.length; i++) {
                    up[i] = (up[i] - down[i]) / (2 * h);
                }
                j[k] = up;
            }
            double[][] a = new double[n][n + 1];
            for (int p = 0; p < n; p++) {
                for (int q = p; q < n; q++) {
                    double s = 0;
                    for (int i = 0; i < r.length; i++) {
                        s += j[p][i] * j[q][i];
                    }
                    a[p][q] = a[q][p] = s;
                }
                double g = 0;
                for (int i = 0; i < r.length; i++) {
                    g += j[p][i] * r[i];
                }
                a[p][n] = -g;
            }
            boolean better = false;
            double gained = 0;
            for (int tries = 0; tries < 8 && !better; tries++) {
                double[] step = gauss(a, damp);
                double[] w = v.clone();
                for (int k = 0; k < n; k++) {
                    w[k] += step[k];
                }
                double[] next = residuals(w, at, free, use, picked, loose, share);
                double c = sum(next);
                if (c < cost) {
                    gained = cost - c;
                    v = w;
                    r = next;
                    cost = c;
                    damp = Math.max(1e-7, damp / 5);
                    better = true;
                } else {
                    damp *= 6;
                }
            }
            if (!better || gained < 1e-9 * (1 + cost)) {
                break;
            }
        }
        for (int i = 0; i < free.size(); i++) {
            at.put(free.get(i), placement(v, i));
        }
    }

    private static Placement placement(double[] v, int i) {
        return new Placement(v[i * 5], v[i * 5 + 1], v[i * 5 + 2], Math.IEEEremainder(Math.toDegrees(v[i * 5 + 3]), 360),
                Math.toDegrees(v[i * 5 + 4]));
    }

    private double[] residuals(double[] v, Map<Integer, Placement> at, List<Integer> free, List<Sight> use, List<double[]> picked,
                               Map<Integer, Double> loose, double share) {
        Map<Integer, Placement> now = new HashMap<>(at);
        for (int i = 0; i < free.size(); i++) {
            now.put(free.get(i), placement(v, i));
        }
        int base = free.size() * 5, k = 0;
        double[] r = new double[use.size() * 2 + dots.size() * 2 + pairs.size() * 2 + base];
        for (int s = 0; s < use.size(); s++) {
            double[] f = now.get(use.get(s).sensor()).floor(picked.get(s)[0], picked.get(s)[1]);
            int d = base + use.get(s).dot() * 2;
            k = robust(r, k, (f[0] - v[d]) / READ, (f[1] - v[d + 1]) / READ, 1);
        }
        for (int d = 0; d < dots.size(); d++) {
            Dot dot = dots.get(d);
            r[k++] = (v[base + d * 2] - dot.x()) / dot.within();
            r[k++] = (v[base + d * 2 + 1] - dot.z()) / dot.within();
        }
        for (Pair p : pairs) {
            Placement a = now.get(p.a()), b = now.get(p.b());
            if (a == null || b == null) {
                k += 2;
                continue;
            }
            double[] fa = a.floor(p.atA()[0], p.atA()[1]), fb = b.floor(p.atB()[0], p.atB()[1]);
            k = robust(r, k, (fa[0] - fb[0]) / WALKING, (fa[1] - fb[1]) / WALKING, share);
        }
        for (int i = 0; i < free.size(); i++) {
            Placement p = now.get(free.get(i)), said = first.get(free.get(i));
            double place = nudging ? NUDGE_PLACE : loose.get(free.get(i));
            r[k++] = (p.x() - said.x()) / place;
            r[k++] = (p.z() - said.z()) / place;
            r[k++] = (p.height() - said.height()) / (nudging ? NUDGE_HEIGHT : HEIGHT);
            r[k++] = place > PLACE ? 0 : Math.IEEEremainder(p.facing() - said.facing(), 360) / (nudging ? NUDGE_FACING : FACING);
            // A walk starts from level; a nightly correction from the lean the walk found.
            r[k++] = nudging ? (p.lean() - said.lean()) / NUDGE_LEAN : p.lean() / LEAN;
        }
        return r;
    }

    /** A miss in both directions, counting less and less the bigger it is: one wild reading must not pull a sensor over. */
    private static int robust(double[] r, int k, double x, double z, double share) {
        double m = Math.hypot(x, z);
        double w = share * (m < 1e-6 ? 1 : Math.sqrt(Math.log1p(m * m / 4) * 4) / m);
        r[k] = x * w;
        r[k + 1] = z * w;
        return k + 2;
    }

    private static double sum(double[] r) {
        double s = 0;
        for (double x : r) {
            s += x * x;
        }
        return s;
    }

    /** Solves the damped normal equations by elimination. */
    private static double[] gauss(double[][] normal, double damp) {
        int n = normal.length;
        double[][] a = new double[n][];
        for (int i = 0; i < n; i++) {
            a[i] = normal[i].clone();
            a[i][i] += damp * (a[i][i] + 1e-6);
        }
        for (int c = 0; c < n; c++) {
            int p = c;
            for (int i = c + 1; i < n; i++) {
                if (Math.abs(a[i][c]) > Math.abs(a[p][c])) {
                    p = i;
                }
            }
            double[] t = a[c];
            a[c] = a[p];
            a[p] = t;
            if (Math.abs(a[c][c]) < 1e-14) {
                continue;
            }
            for (int i = c + 1; i < n; i++) {
                double f = a[i][c] / a[c][c];
                for (int q = c; q <= n && f != 0; q++) {
                    a[i][q] -= f * a[c][q];
                }
            }
        }
        double[] x = new double[n];
        for (int i = n - 1; i >= 0; i--) {
            double s = a[i][n];
            for (int q = i + 1; q < n; q++) {
                s -= a[i][q] * x[q];
            }
            x[i] = Math.abs(a[i][i]) < 1e-14 ? 0 : s / a[i][i];
        }
        return x;
    }
}
