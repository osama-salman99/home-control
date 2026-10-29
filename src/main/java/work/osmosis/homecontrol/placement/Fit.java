package work.osmosis.homecontrol.placement;

import work.osmosis.homecontrol.reflex.FloorPlan;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds where the sensor stands from the spots people stay at. Over a few days the same few spots come back again
 * and again (where people sleep, work or sit), and once the sensor is placed they are known on the floor: those
 * are the anchors. After the sensor moves, the tracker sees the same spots from somewhere else. Matching two of the
 * new spots to two anchors at the same distance apart gives a placement; the one that lines up the most time spent
 * with anchors wins. The tracker gives no height, so every height from half a metre to three is tried; heights trade
 * against the distance to the sensor and change floor positions by a decimetre or so, so ties go to the height
 * closest to the last one.
 *
 * <p>Walking alone cannot do this: the radar sees people through the thin inner walls and as reflections off the
 * windows, and nobody walks everywhere. Spots people stay at are few but come back. Checked on four recorded
 * days: anchors from the first two days placed the sensor from the last two to within
 * 5 cm and 4 degrees, with no starting guess.
 */
public final class Fit {

    /** A spot someone stayed at: on the floor for an anchor, as the tracker saw it (x, y) for a new spot. */
    public record Spot(double a, double b, double seconds) {
    }

    /** A placement found, or why none could be: {@code placement} is null when it isn't sure. */
    public record Result(Placement placement, int spots, double error, double spread, String problem) {
        public boolean sure() {
            return placement != null;
        }
    }

    /** How far a new spot may land from its anchor and still count as the same spot, in metres. */
    static final double NEAR = 0.4;
    /** At least this many new spots must line up with anchors, and lie this far apart (metres), to be sure. */
    public static final int SPOTS = 3;
    static final double SPREAD = 1.5;
    /**
     * The most a placement may be off, on average, at the spots that line up (metres). People never stay on quite
     * the same spot: on real recordings the right placement was 0.17-0.29 m off.
     */
    static final double ERROR = 0.35;
    /** Where it stood last is kept when it lines up at least this share of the time the best placement does. */
    static final double KEEP = 0.9;
    /** A placement that puts people elsewhere (on average this far, metres) must line up this much less time. */
    static final double OTHER = 0.5, MARGIN = 0.67;
    /** Two new spots closer than this give too short a line to turn the sensor by. */
    private static final double SHORT = 0.8;
    /** Only the busiest spots are matched, which keeps the search to a second or so. */
    static final int MOST = 12;
    private static final double LOW = 0.5, HIGH = 3.0, STEP = 0.05;
    /** How much a metre of height away from the last one counts against a placement, in metres of error. */
    private static final double HEIGHT_COST = 0.1;

    private record Try(Placement p, double seconds, int spots, double error, double spread, double cost) {
    }

    private Fit() {
    }

    /**
     * Places the sensor from {@code seen} (as the tracker saw them) against {@code anchors} (on the floor). Where it
     * stood last wins when it fits about as well, so a false alarm never nudges it.
     */
    public static Result fit(List<Spot> anchors, List<Spot> seen, Placement last) {
        double lastHeight = last.height();
        List<Spot> an = busiest(anchors), ob = busiest(seen);
        if (an.size() < SPOTS) {
            return new Result(null, 0, 0, 0, "it doesn't know enough spots yet from before");
        }
        if (ob.size() < SPOTS) {
            return new Result(null, ob.size(), 0, 0, "it needs you to stay a little while at " + SPOTS + " or more spots");
        }
        // Most matches settle on the same few placements; one of each is kept.
        Map<String, Try> found = new HashMap<>();
        for (double h = LOW; h <= HIGH + 1e-9; h += STEP) {
            Placement at = new Placement(0, 0, h, 0);
            double[][] lo = new double[ob.size()][];
            for (int i = 0; i < lo.length; i++) {
                double r = Math.hypot(ob.get(i).a(), ob.get(i).b());
                double k = r > 0 ? at.across(ob.get(i).a(), ob.get(i).b()) / r : 0;
                lo[i] = new double[] {ob.get(i).b() * k, ob.get(i).a() * k};
            }
            for (int i = 0; i < lo.length; i++) {
                for (int j = 0; j < lo.length; j++) {
                    double dl = Math.hypot(lo[j][0] - lo[i][0], lo[j][1] - lo[i][1]);
                    if (i == j || dl < SHORT) {
                        continue;
                    }
                    for (Spot p : an) {
                        for (Spot q : an) {
                            if (p == q || Math.abs(Math.hypot(q.a() - p.a(), q.b() - p.b()) - dl) > NEAR) {
                                continue;
                            }
                            double f = Math.atan2(q.b() - p.b(), q.a() - p.a()) - Math.atan2(lo[j][1] - lo[i][1], lo[j][0] - lo[i][0]);
                            double[] w = turn(lo[i], f);
                            Try t = refine(lo, ob, an, p.a() - w[0], p.b() - w[1], f, h, lastHeight);
                            if (t != null) {
                                found.putIfAbsent(t.p().toString(), t);
                            }
                        }
                    }
                }
            }
        }
        Collection<Try> tries = found.values();
        if (tries.isEmpty()) {
            return new Result(null, 0, 0, 0, "the spots it sees don't match the ones it knows");
        }
        double most = tries.stream().mapToDouble(Try::seconds).max().orElse(0);
        Try best = tries.stream().filter(t -> t.seconds() >= most * 0.98).min(Comparator.comparingDouble(Try::cost)).orElseThrow();
        Try still = score(last, ob, an, 0);
        if (still != null && still.seconds() >= best.seconds() * KEEP && still.error() <= ERROR) {
            best = still;
        }
        if (best.spots() < SPOTS) {
            return new Result(null, best.spots(), best.error(), best.spread(), "only " + best.spots() + " of the spots it sees match ones it knows");
        }
        if (best.spread() < SPREAD) {
            return new Result(null, best.spots(), best.error(), best.spread(), "the spots that match are too close together");
        }
        if (best.error() > ERROR) {
            return new Result(null, best.spots(), best.error(), best.spread(), "the spots match too loosely");
        }
        for (Try t : tries) {
            if (t.seconds() > best.seconds() * MARGIN && apart(t.p(), best.p(), ob) > OTHER) {
                return new Result(null, best.spots(), best.error(), best.spread(), "two different places fit about as well");
            }
        }
        return new Result(best.p(), best.spots(), best.error(), best.spread(), null);
    }

    /** Lines each new spot up with its nearest anchor and moves the placement to fit those best, three times over. */
    private static Try refine(double[][] lo, List<Spot> ob, List<Spot> an, double sx, double sz, double f, double h, double lastHeight) {
        for (int round = 0; round < 3; round++) {
            double sum = 0, lx = 0, lz = 0, wx = 0, wz = 0;
            List<double[]> pairs = new ArrayList<>();
            for (int k = 0; k < lo.length; k++) {
                Spot a = nearest(an, at(lo[k], sx, sz, f));
                if (a != null) {
                    double w = ob.get(k).seconds();
                    pairs.add(new double[] {lo[k][0], lo[k][1], a.a(), a.b(), w});
                    sum += w;
                    lx += w * lo[k][0];
                    lz += w * lo[k][1];
                    wx += w * a.a();
                    wz += w * a.b();
                }
            }
            if (pairs.size() < 2) {
                return null;
            }
            lx /= sum;
            lz /= sum;
            wx /= sum;
            wz /= sum;
            double dot = 0, cross = 0;
            for (double[] e : pairs) {
                double px = e[0] - lx, pz = e[1] - lz, qx = e[2] - wx, qz = e[3] - wz;
                dot += e[4] * (px * qx + pz * qz);
                cross += e[4] * (px * qz - pz * qx);
            }
            f = Math.atan2(cross, dot);
            double[] c = turn(new double[] {lx, lz}, f);
            sx = wx - c[0];
            sz = wz - c[1];
        }
        double facing = Math.toDegrees(Math.IEEEremainder(f, 2 * Math.PI));
        return score(new Placement(round(sx), round(sz), round(h), Math.round(facing * 10) / 10.0), ob, an, h - lastHeight);
    }

    /**
     * How well a placement lines the new spots up with the anchors: the time spent at spots that match. Null for a
     * placement outside the flat itself.
     */
    private static Try score(Placement p, List<Spot> ob, List<Spot> an, double heightChange) {
        if (!inFlat(p.x(), p.z(), 0)) {
            return null;
        }
        double seconds = 0, square = 0;
        List<double[]> hits = new ArrayList<>();
        for (Spot s : ob) {
            double[] w = p.floor(s.a(), s.b());
            Spot a = nearest(an, w);
            if (a != null) {
                seconds += s.seconds();
                square += Math.pow(Math.hypot(a.a() - w[0], a.b() - w[1]), 2);
                hits.add(w);
            }
        }
        if (hits.isEmpty()) {
            return null;
        }
        double spread = 0;
        for (double[] u : hits) {
            for (double[] v : hits) {
                spread = Math.max(spread, Math.hypot(u[0] - v[0], u[1] - v[1]));
            }
        }
        double error = Math.sqrt(square / hits.size());
        return new Try(p, seconds, hits.size(), error, spread, error + HEIGHT_COST * Math.abs(heightChange));
    }

    /** Inside the home's outer walls (the floor plan's), give or take {@code slack} metres; anywhere with no plan. */
    static boolean inFlat(double x, double z, double slack) {
        double[] in = FloorPlan.inner();
        return in == null || x > in[0] - slack && x < in[2] + slack && z > in[1] - slack && z < in[3] + slack;
    }

    /** On average how far apart two placements put the new spots on the floor. */
    private static double apart(Placement p, Placement q, List<Spot> ob) {
        double sum = 0;
        for (Spot s : ob) {
            double[] a = p.floor(s.a(), s.b()), b = q.floor(s.a(), s.b());
            sum += Math.hypot(a[0] - b[0], a[1] - b[1]);
        }
        return sum / ob.size();
    }

    private static Spot nearest(List<Spot> an, double[] w) {
        Spot best = null;
        double d = NEAR;
        for (Spot a : an) {
            double e = Math.hypot(a.a() - w[0], a.b() - w[1]);
            if (e < d) {
                d = e;
                best = a;
            }
        }
        return best;
    }

    private static double[] at(double[] local, double sx, double sz, double f) {
        double[] w = turn(local, f);
        return new double[] {sx + w[0], sz + w[1]};
    }

    /** A point {ahead, right} of the sensor, turned to face {@code f} radians from the x axis towards the z axis. */
    private static double[] turn(double[] local, double f) {
        double c = Math.cos(f), s = Math.sin(f);
        return new double[] {local[0] * c - local[1] * s, local[0] * s + local[1] * c};
    }

    private static List<Spot> busiest(List<Spot> spots) {
        return spots.stream().sorted(Comparator.comparingDouble(Spot::seconds).reversed()).limit(MOST).toList();
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
