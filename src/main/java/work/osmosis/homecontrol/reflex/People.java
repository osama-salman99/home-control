package work.osmosis.homecontrol.reflex;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Reading;

/**
 * Everyone the home's sensors see, on the home's own floor, each counted once. Each sensor's tracker gives up to three
 * targets as seen from where it hangs; its place ({@link Placements}, set by the calibration walk) turns each into a
 * spot on the floor. The radars see through inner walls, so one person is often held by every sensor at once, up to two
 * metres apart; and a tracker also shows people who are not there. So the targets are followed from reading to reading:
 *
 * <ul>
 * <li><b>One person, several sensors.</b> A target belongs to a person when it is as close as the sensors can be wrong
 * ({@link #JOIN}): little for a sensor close by, more sideways and further out. It stays theirs until it is further off
 * than that ({@link #SPLIT}) for {@link #LASTS} while both still move.
 * <li><b>Two people.</b> Two targets of one sensor are two people, unless one is a ghost. Someone more than were counted
 * has to last {@link #LASTS} first, and one who turned up right beside someone be {@link #APART} from everybody too; someone lost for less than {@link #KEPT} is still there.
 * <li><b>Ghosts.</b> Someone the closest sensor should see and misses for {@link #MISSED} is a ghost of another's, unless it
 * has seen them beside someone else before ({@link #KNOWN}) or its range radar feels them. One who parted from someone and
 * then stands dead still for {@link #LEFT} while others move is one too, until it moves again. A target that stands dead still where someone was, while
 * they are seen walking on, was left behind and stays theirs. One from beyond a tracker's reach never makes one person more.
 * <li><b>Someone who goes still.</b> The trackers lose them, but they stay where they were while the range radar there
 * still feels them ({@link Resting}).
 * </ul>
 *
 * A ghost still counts when it is all there is, so a lone person is never lost to these rules. A sensor that is not
 * answering, or that has no place yet, adds nobody. The only clock is the time of the readings: now is when the last one
 * was heard, and a target moved when its tracker measured it ({@link Reading#measuredAt}), so one sensor's readings held up
 * on the way are as old as they are beside another's that came at once.
 */
@Service
public class People {

    /** How far off (m) a sensor puts someone along its line of sight: not knowing whether they stand, sit or lie. */
    static final double ALONG = 0.4;
    /** How far off a sensor's direction is, in radians (8 degrees), so in metres it grows with the distance. */
    static final double ASIDE = 0.14;
    /** How many times those errors two sensors' targets may differ and be taken for one person. */
    static final double JOIN = 2.2;
    /** How many times those errors two targets of one person must differ to be taken apart again. */
    static final double SPLIT = 3.0;
    /** How long (ms) someone more must be seen before they count, and two targets be apart before they are two people. */
    static final long LASTS = 1500;
    /** The same (ms) for someone their closest sensor sees move this far (m) from everybody else: no two sensors are that far out. */
    static final long LASTS_AFAR = 400;
    static final double AFAR = 3.0;
    /** Over how long (ms) a speed is measured. */
    static final long PACED = 300;
    /** How long (ms) someone no sensor holds any more still counts. */
    static final long KEPT = 1500;
    /** A target that has not moved a millimetre for this long (ms) may be left behind: a tracked body never stands so still while it walks. */
    static final long STILL = 1000;
    /** How far (m) someone may have got from a target left behind when they are next seen. */
    static final double STRIDE = 2.0;
    /** How fast (m/s) they walk meanwhile. */
    static final double PACE = 1.5;
    /** A target that jumps this far (m) between two readings is another one in the same slot. */
    static final double JUMP = 1.5;
    /** Two targets of one sensor this close (m) are one body. */
    static final double TWIN = 0.3;
    /** Over how long (ms), and how far (m), someone has to have walked to be moving. */
    static final long WINDOW = 1500;
    static final double WALKED = 0.7;
    /** How far (m) someone may shift, or be put by another sensor, and still be in one spot. */
    static final double SPOT = 0.8;
    /** How long (ms) the closest sensor may miss someone before they are taken for a ghost of another's. */
    static final long MISSED = 3000;
    /** How long (ms) the closest sensor must have seen someone beside another before they are known, and never taken for a ghost. */
    static final long KNOWN = 5000;
    /**
     * How long (ms) a target that parted from someone may stand dead still while others move before it is taken for one left
     * behind. It parted from someone when it was first seen this close (m) to them, or last moved this close to them.
     */
    static final long LEFT = 1500;
    static final double NEARBY = 2.0, CLOSE = 0.8;
    /** How far (m) one who parted from someone must be from everybody else to count: any closer a tracker reads one body twice. */
    static final double APART = 1.2;
    /**
     * How long (ms) after a tracker's target jumped away or went the next one it shows is looked at as the same body going on,
     * and how far (m) from where that was it may then be, besides what it walks meanwhile. A tracker renumbers its targets:
     * the one it had someone in jumps to an echo metres away, and they turn up in another a moment later.
     */
    static final long CARRIED = 1000;
    static final double HOP = 0.5;
    /**
     * How far (m) from where it was first seen, and for how long (ms), a tracker's second target has to have gone before it
     * is another person, unless another sensor has it too, within {@link #AGREED} (m) for {@link #LASTS}. One person is read
     * twice by one tracker for half a minute on end, off a wall: such an echo moves a step and then stands (measured: 0.9 m
     * in 1.4 s at most), and two trackers' echoes are never in one spot.
     */
    static final double EARN = 1.5;
    static final long EARNED = 3000;
    static final double AGREED = 1.0;
    /** How long (ms) the sensor closest to someone, or two, must see them move for them to be real: a target a tracker makes up lasts 1.3 s. */
    static final long REAL = 3000;
    /** The tracker's rated reach (m), and how far to either side it sees (degrees). */
    static final double REACH = 6;
    static final double SIDE = 60;
    /** After this long (ms) without a word from any sensor nobody is taken to have gone meanwhile, and after this long nothing is known. */
    static final long SILENT = 5000, FORGOTTEN = 600_000;
    /** How many targets it can hold. */
    static final int SLOTS = 3;

    /**
     * One person: where on the floor (m), the area that is in, and the sensors that see them, lowest first.
     *
     * @param moving whether they walked in the last moment
     * @param sure   whether the sensor closest to them sees or feels them, or two see them
     * @param id     theirs for as long as they are followed, resting or not, and nobody else's
     * @param vx     how fast (m/s) they go to the right, and {@code vz} away from the window wall; 0 while they stand still
     * @param posture how they are, from where they are and for how long ({@link Pose}); null when that cannot be told
     * @param held   whether no tracker sees them any more: they went still, and {@code sensors} are those that feel them there, or did last
     * @param stillFor for how long (seconds) they have been in this one spot
     * @param up     whether they have been seen clearly off every bed for a moment, walking or not ({@link Pose#up})
     */
    public record Person(double x, double z, FloorPlan.Room room, List<Integer> sensors, boolean moving, boolean sure,
                         boolean held, long stillFor, int id, double vx, double vz, Posture posture, boolean up) {
    }

    /** What someone is doing with their body, as far as can be told. */
    public enum Posture { STANDING, SITTING, LYING }

    private record At(long t, double x, double z) {
    }

    /** One target followed through one sensor's slot. */
    private static final class Track {
        final int sensor, slot;
        final Placement place;
        final long born;
        final Deque<At> trail = new ArrayDeque<>();
        double tx, ty, x, z;
        long changed;
        Body body;
        boolean far;

        Track(int sensor, int slot, Placement place, long t) {
            this.sensor = sensor;
            this.slot = slot;
            this.place = place;
            this.born = t;
            this.changed = t;
        }

        double range() {
            return Math.hypot(tx, ty);
        }

        boolean live(long t) {
            return t - changed < STILL;
        }

        /** How this one's error spreads over the floor, as {xx, xz, zz}. */
        double[] spread() {
            double dx = x - place.x(), dz = z - place.z(), r = Math.hypot(dx, dz);
            double ux = r == 0 ? 1 : dx / r, uz = r == 0 ? 0 : dz / r;
            double a = ALONG * ALONG, s = Math.max(0.15, ASIDE * r);
            s *= s;
            return new double[] {a * ux * ux + s * uz * uz, (a - s) * ux * uz, a * uz * uz + s * ux * ux};
        }

        /** Where it is as of {@code t}, measured at {@code seen}. */
        void to(long t, long seen, double tx, double ty, double[] floor) {
            if (trail.isEmpty() || tx != this.tx || ty != this.ty) {
                this.tx = tx;
                this.ty = ty;
                x = floor[0];
                z = floor[1];
                changed = seen;
                trail.addLast(new At(seen, x, z));
            }
            // One from before the window stays, so the way walked in it can always be told.
            while (trail.size() > 2) {
                At first = trail.pollFirst();
                if (trail.peekFirst().t() > t - WINDOW) {
                    trail.addFirst(first);
                    break;
                }
            }
        }

        /** How fast it goes (m/s), as {vx, vz}. */
        double[] pace(long t) {
            At from = null, last = trail.peekLast();
            for (At a : trail) {
                if (from == null || a.t() <= t - PACED) {
                    from = a;
                }
            }
            double s = (t - from.t()) / 1000.0;
            return s <= 0 ? new double[2] : new double[] {(last.x() - from.x()) / s, (last.z() - from.z()) / s};
        }

        /** Whether it went {@link #WALKED} over the last {@link #WINDOW}. */
        boolean walks(long t) {
            At from = trail.peekFirst();
            return Math.hypot(x - from.x(), z - from.z()) >= WALKED;
        }
    }

    /** Someone: the targets taken to be them, and where they last were. */
    private static final class Body {
        final List<Track> tracks = new ArrayList<>();
        long since, seen, born, apart = -1, near = -1, missed = -1, beside = -1;
        boolean counted, ghost, known;
        /** Whether they were first seen beside someone else, whether they last moved right beside someone, and whether that is a target left behind. */
        boolean offshoot, close, left;
        /** Whether one tracker alone has them, as one more target beside somebody it has already, and whether they have shown to be a person of their own. */
        boolean second, proven;
        /** Where they were first seen, and since when two sensors have had them in one spot. */
        double bornX = Double.NaN, bornZ;
        long agreed = -1;
        /** Since when the sensor closest to them, or two, have seen them move, and whether that was for {@link #REAL} once: no target a tracker made up. */
        long vouched = -1;
        boolean real;
        /** Whether a target within its tracker's reach has placed them, and where it last did. */
        boolean placed;
        double nearX, nearZ;
        /** Whoever was right beside them when they last moved without counting yet: them walking on, if this one then stands dead still. */
        Body passer;
        /** Where and when each sensor's tracker last let go of them: {x, z, t} by sensor. */
        final Map<Integer, double[]> gone = new HashMap<>();
        double x, z;
        double[] spread;
        Pose pose = new Pose();
        /** Who they are to {@link Resting}, since when they are shown, and whether they were and walked when last seen. */
        int id;
        Set<Integer> by = Set.of();
        long shown = -1;
        boolean walked;
        /** The area they are in. */
        FloorPlan.Room room;
        /** The spot they are in, and since when. */
        double spotX = Double.NaN, spotZ;
        long still;
        /** When they last moved at all. */
        long stirred;

        Body(long t) {
            since = t;
            born = t;
            seen = t;
        }

        void add(Track k) {
            tracks.add(k);
            k.body = this;
        }

        boolean live(long t) {
            return tracks.stream().anyMatch(k -> k.live(t) && !k.far);
        }

        /** When any of their targets last moved. */
        long moved() {
            return tracks.stream().filter(k -> !k.far).mapToLong(k -> k.changed).max().orElse(seen);
        }

        boolean doubtful() {
            return ghost || left || !tracks.isEmpty() && tracks.stream().allMatch(k -> k.far);
        }

        /** Whether they are a tracker's second target that has not shown to be a person yet. */
        boolean unproven() {
            return second && !proven;
        }

        /** Whether a sensor's tracker holds them, or did until a moment ago. */
        boolean heldBy(int sensor, long t) {
            double[] g = gone.get(sensor);
            return tracks.stream().anyMatch(k -> k.sensor == sensor) || g != null && t - g[2] <= CARRIED;
        }

        /**
         * Half way between their targets. The last one to move is where they are for certain; one that stands still
         * counts too while it is close to that and they do not walk, else it was left behind. One from beyond its
         * tracker's reach counts only where there is nothing better.
         */
        void place(long t) {
            Track last = tracks.stream().max(Comparator.comparing((Track k) -> !k.far).thenComparingLong(k -> k.changed)).orElse(null);
            if (last == null) {
                return;
            }
            if (last.far && placed && Math.hypot(last.x - nearX, last.z - nearZ) > SPOT) {
                // Only targets from beyond their trackers' reach are left, away from where a better one had them: they are where that was.
                by = tracks.stream().map(k -> k.sensor).collect(Collectors.toSet());
                return;
            }
            boolean walks = last.walks(t);
            List<Track> of = tracks.stream().filter(k -> k == last || k.far == last.far && (k.live(t) || !walks && off(k, last) <= JOIN)).toList();
            x = of.stream().mapToDouble(k -> k.x).average().orElse(0);
            z = of.stream().mapToDouble(k -> k.z).average().orElse(0);
            if (!last.far) {
                placed = true;
                nearX = x;
                nearZ = z;
            }
            spread = new double[3];
            for (Track k : of) {
                double[] s = k.spread();
                for (int i = 0; i < 3; i++) {
                    spread[i] += s[i] / of.size();
                }
            }
            walked = walks;
            stirred = last.changed;
            by = tracks.stream().map(k -> k.sensor).collect(Collectors.toSet());
            if (!(Math.hypot(x - spotX, z - spotZ) <= SPOT)) {
                spotX = x;
                spotZ = z;
                still = t;
            }
            if (Double.isNaN(bornX)) {
                bornX = x;
                bornZ = z;
            }
        }
    }

    private final Supplier<List<Integer>> numbers;
    private final IntFunction<Reading> readings;
    private final IntFunction<Placement> places;
    private final Map<Integer, Track> tracks = new HashMap<>();
    private final List<Body> bodies = new ArrayList<>();
    private Resting resting = new Resting();
    /** What keeps each sensor's targets from creeping away from whoever they are. */
    private final Map<Integer, Creep> creeps = new ConcurrentHashMap<>();
    private long time = Long.MIN_VALUE;
    /** When each sensor's tracker measured what was last taken in (ms). */
    private Map<Integer, Long> measured = Map.of();
    /** What the last look took in and gave, so asking again before anything new was heard changes nothing. */
    private List<Target> heard;
    private Map<Integer, Placement> hung;
    private List<Person> known = List.of();

    @Autowired
    public People(MoreSensors sensors, Placements placements) {
        this(sensors::numbers, sensors::reading,
                n -> n == sensors.followed() ? placements.current() : placements.others().get(n));
        sensors.watch(this::look);
    }

    People(Supplier<List<Integer>> numbers, IntFunction<Reading> readings, IntFunction<Placement> places) {
        this.numbers = numbers;
        this.readings = readings;
        this.places = places;
    }

    private record Target(int sensor, int slot, double x, double y, Placement place) {
    }

    /** Takes in what every sensor says now. Called on every reading; asking {@link #now} does it too. */
    void look() {
        now();
    }

    /**
     * Everyone in one moment's readings, such as a recorded one: each sensor's reading and place, by its number. One
     * person several sensors hold is one here too, but the rest takes time to tell: everyone counts at once, and of the
     * ghosts only a target from beyond a tracker's reach is known for one. So it may show one too many where the live home
     * does not; a real person is missed by the closest sensor for a moment too often to go by that.
     */
    public static List<Person> seen(Map<Integer, Reading> readings, Map<Integer, Placement> places) {
        return new People(() -> readings.keySet().stream().sorted().toList(), readings::get, places::get).now();
    }

    /** Goes on from what another one of these knows, that went through the last while's recordings: who rests cannot be seen. */
    synchronized void goOnFrom(People other) {
        if (other.time == Long.MIN_VALUE || time != Long.MIN_VALUE && other.time < time - FORGOTTEN) {
            return;
        }
        tracks.clear();
        tracks.putAll(other.tracks);
        bodies.clear();
        bodies.addAll(other.bodies);
        creeps.clear();
        creeps.putAll(other.creeps);
        measured = other.measured;
        other.resting.after(resting);
        resting = other.resting;
        time = other.time;
        heard = null;
    }

    /** Everyone seen now, in a steady order: by area, then from the window wall inwards. */
    public List<Person> now() {
        List<Target> targets = new ArrayList<>();
        Map<Integer, Placement> on = new HashMap<>();
        Map<Integer, Reading.Range> ranges = new HashMap<>();
        Map<Integer, Long> seen = new HashMap<>();
        long t = Long.MIN_VALUE;
        for (int n : numbers.get()) {
            Reading r = readings.apply(n);
            Placement p = places.apply(n);
            if (r != null && r.heardAt() != null) {
                t = Math.max(t, r.heardAt().toEpochMilli());
            }
            if (r == null || !r.online() || r.tracker() == null || p == null) {
                continue;
            }
            on.put(n, p);
            if (r.range() != null) {
                ranges.put(n, r.range());
            }
            Reading put = r;
            if (r.measuredAt() != null) {
                seen.put(n, r.measuredAt().toEpochMilli());
                put = creeps.computeIfAbsent(n, s -> new Creep()).of(r, r.measuredAt().toEpochMilli());
            }
            put.tracker().targets().forEach(g -> targets.add(new Target(n, g.n(), g.x(), g.y(), p)));
        }
        synchronized (this) {
            if (on.isEmpty()) {
                // Nobody to hear, as while the app connects: nobody is known now, and what was is kept for when there is.
                heard = null;
                known = List.of();
                return known;
            }
            if (time != Long.MIN_VALUE && t - time > SILENT) {
                // Nobody left meanwhile that anyone could have told: whoever was there gets their time to be seen or felt again.
                long gap = t - time;
                bodies.forEach(b -> b.seen += gap);
                resting.missed(gap);
            }
            if (time == Long.MIN_VALUE || t < time - WINDOW || t - time > FORGOTTEN) {
                // The start, or the server's clock was set back, or too long ago: nothing known before still holds.
                tracks.clear();
                bodies.clear();
                resting.clear();
                heard = null;
                time = t;
            }
            // Two readings may come in at once: the one gathered first can be the last to get here, and is then old news.
            if (t < time || t == time && targets.equals(heard) && on.equals(hung)) {
                return known;
            }
            time = t;
            heard = targets;
            hung = on;
            // Never after now, and never before what the same tracker measured before.
            Map<Integer, Long> before = measured;
            long until = t;
            seen.replaceAll((n, at) -> Math.min(until, Math.max(at, before.getOrDefault(n, Long.MIN_VALUE))));
            measured = seen;
            resting.hear(ranges, t);
            follow(targets, seen, t);
            reach(on);
            part(t);
            join(t);
            miss(on, t);
            count(on, t);
            known = List.copyOf(people(on, t));
            return known;
        }
    }

    /** The area each person is in, by its name and in a steady order, one entry a person. */
    public List<String> areas() {
        return now().stream().map(p -> p.room().name()).sorted().toList();
    }

    /** Which target is which since the last reading: the same slot, unless it jumped or its sensor hangs elsewhere now. */
    private void follow(List<Target> targets, Map<Integer, Long> seen, long t) {
        Map<Integer, Track> now = new HashMap<>();
        for (Target g : targets) {
            int key = g.sensor() * 10 + g.slot();
            double[] f = g.place().floor(g.x(), g.y());
            long at = seen.getOrDefault(g.sensor(), t);
            Track k = tracks.get(key);
            if (k == null || !k.place.equals(g.place()) || Math.hypot(f[0] - k.x, f[1] - k.z) > JUMP) {
                k = new Track(g.sensor(), g.slot(), g.place(), at);
            }
            k.to(t, at, g.x(), g.y(), f);
            now.put(key, k);
        }
        tracks.values().removeIf(k -> now.get(k.sensor * 10 + k.slot) != k);
        for (Body b : bodies) {
            for (Track k : b.tracks) {
                if (tracks.get(k.sensor * 10 + k.slot) != k) {
                    b.gone.put(k.sensor, new double[] {k.x, k.z, seen.getOrDefault(k.sensor, t)});
                }
            }
            b.tracks.removeIf(k -> tracks.get(k.sensor * 10 + k.slot) != k);
        }
        tracks.putAll(now);
    }

    /** Marks the targets beyond their tracker's reach where another sensor should see better, or that are in no room at all. */
    private void reach(Map<Integer, Placement> on) {
        for (Track k : tracks.values()) {
            k.far = k.range() > REACH && (FloorPlan.room(new double[] {k.x, k.z}) == FloorPlan.Room.NONE
                    || on.entrySet().stream().anyMatch(e -> e.getKey() != k.sensor && covers(e.getValue(), k.x, k.z)));
        }
    }

    /** Whether a spot is well within what a sensor hanging there sees. */
    private static boolean covers(Placement p, double x, double z) {
        double[] s = p.sees(x, z);
        return s[1] > 0 && Math.hypot(s[0], s[1]) < REACH && Math.toDegrees(Math.atan2(Math.abs(s[0]), s[1])) < SIDE;
    }

    /** Takes targets off someone when they turn out to be someone else. */
    private void part(long t) {
        for (Body b : List.copyOf(bodies)) {
            List<Track> live = b.tracks.stream().filter(k -> k.live(t) && !k.far).toList();
            Track out = null;
            boolean twice = false;
            double worst = SPLIT;
            for (Track k : live) {
                for (Track o : live) {
                    if (o == k) {
                        continue;
                    }
                    boolean two = k.sensor == o.sensor && Math.hypot(k.x - o.x, k.z - o.z) > TWIN;
                    double d = two ? 100 + k.born - o.born : off(k, o);
                    if (d > worst || d == worst && out != null && k.range() > out.range()) {
                        worst = d;
                        out = k;
                        twice = two;
                    }
                }
            }
            if (out == null) {
                b.apart = -1;
                continue;
            }
            if (b.apart < 0) {
                b.apart = t;
            }
            if (twice || t - b.apart >= LASTS) {
                Body c = new Body(twice ? t : b.apart);
                c.offshoot = true;
                b.tracks.remove(out);
                c.add(out);
                c.place(t);
                bodies.add(c);
                b.apart = -1;
            }
        }
        for (Body b : bodies) {
            b.place(t);
        }
    }

    /** Gives every target that is nobody's yet to someone, and takes two people who turn out to be one together. */
    private void join(long t) {
        List<Track> loose = new ArrayList<>(tracks.values().stream().filter(k -> k.body == null).toList());
        while (!loose.isEmpty()) {
            Track best = null;
            Body to = null;
            double least = Double.MAX_VALUE;
            for (Track k : loose) {
                for (Body b : bodies) {
                    double d = fits(k, b, t);
                    if (d < least) {
                        least = d;
                        best = k;
                        to = b;
                    }
                }
            }
            if (best != null) {
                to.add(best);
                to.place(t);
                loose.remove(best);
                continue;
            }
            // Nobody it could be: every target of the sensor that has the most is someone, before other sensors' are given to them.
            int sensor = loose.stream().max(Comparator.comparingLong((Track k) -> loose.stream().filter(o -> o.sensor == k.sensor).count())
                    .thenComparingDouble(k -> -k.range())).get().sensor;
            for (Track k : List.copyOf(loose)) {
                if (k.sensor == sensor) {
                    Body b = new Body(t);
                    b.add(k);
                    b.place(t);
                    b.offshoot = bodies.stream().anyMatch(o -> o.counted && Math.hypot(o.x - b.x, o.z - b.z) <= NEARBY);
                    bodies.add(b);
                    loose.remove(k);
                }
            }
        }
        for (int i = 0; i < bodies.size(); i++) {
            for (int j = bodies.size() - 1; j > i; j--) {
                Body a = bodies.get(i), b = bodies.get(j);
                if (a.tracks.isEmpty() || b.tracks.isEmpty() || clash(a, b, t, !a.counted || !b.counted)
                        || off(a.x - b.x, a.z - b.z, a.spread, b.spread) > JOIN) {
                    b.near = -1;
                    continue;
                }
                if (b.near < 0) {
                    b.near = t;
                }
                if (!a.counted || !b.counted || t - b.near >= LASTS) {
                    Body keep = a.counted || !b.counted ? a : b, gone = keep == a ? b : a;
                    List.copyOf(gone.tracks).forEach(keep::add);
                    keep.since = Math.min(keep.since, gone.since);
                    keep.born = Math.min(keep.born, gone.born);
                    keep.offshoot &= gone.offshoot;
                    keep.proven |= gone.proven;
                    keep.real |= gone.real;
                    keep.place(t);
                    bodies.remove(gone);
                    if (gone == a) {
                        i--;
                        break;
                    }
                }
            }
        }
    }

    /** How well a target that is nobody's yet fits someone: how many times the errors off, or infinite when it cannot be them. */
    private static double fits(Track k, Body b, long t) {
        if (b.spread == null) {
            return Double.MAX_VALUE;
        }
        double far = Math.hypot(k.x - b.x, k.z - b.z);
        double[] g = b.gone.get(k.sensor);
        if (g != null && t - g[2] <= CARRIED && b.tracks.stream().noneMatch(o -> o.sensor == k.sensor)) {
            // Its own tracker let go of them a moment ago: its next target is them where they were, or it is not them.
            return Math.hypot(k.x - g[0], k.z - g[1]) <= HOP + PACE * (t - g[2]) / 1000 ? 0 : Double.MAX_VALUE;
        }
        for (Track o : b.tracks) {
            if (o.sensor == k.sensor) {
                double d = Math.hypot(k.x - o.x, k.z - o.z);
                if (d <= TWIN) {
                    return 0;
                }
                if (o.live(t) && !(o.far && k.far)) {
                    return Double.MAX_VALUE;
                }
            }
        }
        double d = off(k.x - b.x, k.z - b.z, k.spread(), b.spread);
        return d <= JOIN || !b.live(t) && far <= STRIDE + PACE * (t - b.moved()) / 1000 ? d : Double.MAX_VALUE;
    }

    /**
     * Whether one sensor sees both of them at once; for someone new, whether it does so now, not in a target left behind. And
     * whether one is what a tracker's target jumped to as it let go of the other: an echo, never them.
     */
    private static boolean clash(Body a, Body b, long t, boolean fresh) {
        return jumped(a, b, t) || jumped(b, a, t) || a.tracks.stream().anyMatch(k -> b.tracks.stream().anyMatch(o -> o.sensor == k.sensor && !(k.far && o.far)
                && (!fresh || k.live(t) && o.live(t)) && Math.hypot(k.x - o.x, k.z - o.z) > TWIN));
    }

    /** Whether a tracker that held {@code a} until a moment ago now holds {@code b} somewhere they cannot have got to. */
    private static boolean jumped(Body a, Body b, long t) {
        return b.tracks.stream().anyMatch(k -> {
            double[] g = a.gone.get(k.sensor);
            return g != null && t - g[2] <= CARRIED && a.tracks.stream().noneMatch(o -> o.sensor == k.sensor)
                    && Math.hypot(k.x - g[0], k.z - g[1]) > HOP + PACE * (t - g[2]) / 1000;
        });
    }

    /**
     * Doubts whoever the closest sensor to them has not seen for {@link #MISSED}, though it should, nor feels with its range
     * radar. Someone real can be hidden from it too, behind another person: so not once it has seen them beside someone else.
     * And doubts who parted from someone and stopped dead: a tracker often reads one person twice, and one half stays behind.
     */
    private void miss(Map<Integer, Placement> on, long t) {
        boolean some = bodies.stream().filter(b -> b.counted && !b.doubtful() && !b.tracks.isEmpty()).count() > 1;
        for (Body b : bodies) {
            if (b.tracks.isEmpty()) {
                continue;
            }
            Integer n = closest(on, b);
            if (!some || !b.counted || n == null || b.tracks.stream().noneMatch(k -> k.sensor == n && k.live(t))) {
                b.beside = -1;
            } else if (b.beside < 0) {
                b.beside = t;
            }
            b.known |= b.beside >= 0 && t - b.beside >= KNOWN;
            if (b.known || n == null || b.tracks.stream().anyMatch(k -> k.sensor == n) || felt(n, on.get(n), b)
                    || tracks.values().stream().filter(k -> k.sensor == n).count() == SLOTS) {
                b.missed = -1;
            } else if (b.missed < 0) {
                b.missed = t;
            }
            b.ghost = b.missed >= 0 && t - b.missed >= MISSED;
        }
        for (Body b : bodies) {
            if (!b.tracks.isEmpty() && b.moved() == t) {
                // Judged as it last moves, not after: by then whoever left it there is a step further.
                b.close = bodies.stream().anyMatch(o -> o != b && o.counted && !o.tracks.isEmpty() && Math.hypot(o.x - b.x, o.z - b.z) <= CLOSE);
                b.passer = !b.counted ? null : bodies.stream().filter(o -> o != b && !o.counted && o.live(t)
                        && Math.hypot(o.x - b.x, o.z - b.z) <= CLOSE).findFirst().orElse(null);
            }
            if (b.passer != null && !bodies.contains(b.passer)) {
                b.passer = null;
            }
            // Left by somebody who counts, or by a target that did not count yet and now walks on: that one is them.
            b.left = (b.close || b.offshoot || b.passer != null) && !b.known && !b.tracks.isEmpty() && !b.live(t) && (b.left || t - b.moved() >= LEFT
                    && bodies.stream().anyMatch(o -> !o.doubtful() && o.live(t)
                            && (o.counted ? b.close || o.born < b.born || o == b.passer : o == b.passer && o.walked)));
        }
    }

    /** Whether a sensor's range radar feels someone as far away as they are, and nobody else seen is about as far from it. */
    private boolean felt(int n, Placement place, Body b) {
        return resting.feels(n, place, b.x, b.z) && bodies.stream().noneMatch(o -> o != b && o.counted && !o.tracks.isEmpty()
                && Resting.within(place, b.x, b.z, o.x, o.z));
    }

    /** The closest sensor that covers where someone is, or null. */
    private static Integer closest(Map<Integer, Placement> on, Body b) {
        return on.entrySet().stream().filter(e -> covers(e.getValue(), b.x, b.z)).min(Comparator.comparingDouble((Map.Entry<Integer, Placement> e) ->
                Math.hypot(e.getValue().x() - b.x, e.getValue().z() - b.z))).map(Map.Entry::getKey).orElse(null);
    }

    /** Lets go of who has gone, and counts who has lasted. */
    private void count(Map<Integer, Placement> on, long t) {
        for (Body b : bodies) {
            if (!b.tracks.isEmpty()) {
                b.seen = t;
            }
            boolean sure = vouched(b, on, t);
            b.vouched = !sure ? -1 : b.vouched < 0 ? t : b.vouched;
            b.real |= sure && t - b.vouched >= REAL;
            b.second = !b.counted && extra(b, t);
            if (b.second && !b.proven && !b.tracks.isEmpty()) {
                boolean agree = b.tracks.stream().anyMatch(k -> k.live(t) && b.tracks.stream()
                        .anyMatch(o -> o.sensor != k.sensor && o.live(t) && Math.hypot(k.x - o.x, k.z - o.z) <= AGREED));
                b.agreed = !agree ? -1 : b.agreed < 0 ? t : b.agreed;
                b.proven = agree && t - b.agreed >= LASTS || t - b.born >= EARNED && Math.hypot(b.x - b.bornX, b.z - b.bornZ) >= EARN;
            }
            if (b.doubtful() || !b.counted && (b.unproven() || b.offshoot && bodies.stream()
                    .anyMatch(o -> o.counted && !o.doubtful() && Math.hypot(o.x - b.x, o.z - b.z) < APART))) {
                b.since = t;
            }
            // Someone new is seen moving: a target that stands dead still from the start was left there by a tracker.
            if (!b.counted && !b.live(t) && bodies.stream().anyMatch(o -> o != b && o.counted && !o.doubtful())) {
                b.since = t;
            }
        }
        // Nobody that counted is seen any more, and someone else is: them, further on. No need to wait.
        List<Body> tracked = bodies.stream().filter(b -> !b.tracks.isEmpty() && !b.doubtful() && !(b.unproven() && !b.counted)).toList();
        boolean moved = !tracked.isEmpty() && tracked.stream().noneMatch(b -> b.counted);
        for (Body b : List.copyOf(bodies)) {
            if (b.tracks.isEmpty() && (moved || !b.counted || t - b.seen >= Math.min(KEPT, b.seen - b.since))) {
                bodies.remove(b);
                if (b.shown >= 0 && !b.walked) {
                    resting.lost(seen(b), b.real, b.by, b.pose, b.still, b.stirred, b.seen, bodies.stream().filter(o -> o.shown >= 0)
                            .map(People::seen).toList());
                }
            }
        }
        // Whoever turns up as someone else is lost is them: the number only grows for someone who lasts.
        List<Body> some = bodies.stream().filter(b -> b.counted && !b.doubtful()).toList();
        boolean first = some.isEmpty() && bodies.stream().noneMatch(o -> o.counted && o.tracks.isEmpty());
        for (Body b : bodies) {
            // While somebody rests, one the closest sensor does not see is taken for them getting up only once it has lasted.
            long lasts = resting.any() && b.vouched < 0 ? MISSED : first ? 0 : afar(b, some, on, t) ? LASTS_AFAR : LASTS;
            if (!b.counted && !b.doubtful() && (first || !b.unproven()) && t - b.since >= lasts) {
                b.counted = true;
            }
        }
    }

    /** Whether the sensor closest to someone sees them move now, or two do, or none should see them better. */
    private static boolean vouched(Body b, Map<Integer, Placement> on, long t) {
        List<Integer> by = b.tracks.stream().filter(k -> k.live(t) && !k.far).map(k -> k.sensor).distinct().toList();
        Integer n = closest(on, b);
        return by.size() > 1 || !by.isEmpty() && (n == null || by.contains(n));
    }

    /** Whether one tracker alone has someone, beside somebody who counts that it has, or had until a moment ago, as well. */
    private boolean extra(Body b, long t) {
        List<Integer> by = b.tracks.stream().filter(k -> !k.far).map(k -> k.sensor).distinct().toList();
        return by.size() == 1 && bodies.stream().anyMatch(o -> o != b && o.counted && !o.doubtful() && o.heldBy(by.getFirst(), t));
    }

    /** Whether someone new is nobody that was there: well away from all of them, and seen by the sensor closest to them. */
    private static boolean afar(Body b, List<Body> some, Map<Integer, Placement> on, long t) {
        Integer n = closest(on, b);
        return n != null && b.tracks.stream().anyMatch(k -> k.sensor == n && k.live(t))
                && some.stream().allMatch(o -> o.live(t) && Math.hypot(o.x - b.x, o.z - b.z) >= AFAR);
    }

    private List<Person> people(Map<Integer, Placement> on, long t) {
        List<Body> some = bodies.stream().filter(b -> b.counted && !b.doubtful()).toList();
        // Only ghosts: something made them, so one of them stands for someone, unless that is someone who went to rest since.
        Body ghost = !some.isEmpty() ? null
                : bodies.stream().max(Comparator.comparing((Body b) -> b.counted).thenComparingLong(b -> -b.since)).orElse(null);
        // Not at once while somebody rests and the sensor closest to it does not see it: it may be a target a tracker made up for a moment.
        if (ghost != null && (ghost.live(t) || ghost.moved() >= resting.lost()) && !(resting.any() && ghost.vouched < 0 && t - ghost.born < MISSED)) {
            some = List.of(ghost);
        }
        List<Resting.Rest> rests = rests(on, some, t);
        if (ghost != null && rests.isEmpty()) {
            some = List.of(ghost);
        }
        List<Person> out = new ArrayList<>();
        for (Resting.Rest r : rests) {
            Posture posture = r.pose.at(t, r.x, r.z, false, false);
            double[] spot = r.pose.spot(r.x, r.z);
            out.add(new Person(round(spot[0]), round(spot[1]), FloorPlan.room(spot), r.by, false,
                    r.now, true, (t - r.still) / 1000, r.id, 0, 0, posture, false));
        }
        for (Body b : bodies) {
            if (!some.contains(b)) {
                b.shown = b.tracks.isEmpty() ? b.shown : -1;
            } else if (b.shown < 0) {
                b.shown = t;
            }
        }
        for (Body b : some) {
            List<Track> by = b.tracks.stream().filter(k -> k.live(t)).toList();
            if (by.isEmpty()) {
                by = b.tracks;
            }
            List<Integer> sensors = by.stream().map(k -> k.sensor).distinct().sorted().toList();
            double[] at = {b.x, b.z};
            Integer closest = closest(on, b);
            double[] v = b.tracks.stream().max(Comparator.comparingLong(k -> k.changed)).map(k -> k.pace(t)).orElse(new double[2]);
            boolean moving = by.stream().anyMatch(k -> k.live(t) && k.walks(t));
            FloorPlan.Room room = FloorPlan.room(at);
            if (moving || b.room == null || b.room == FloorPlan.Room.NONE || room == FloorPlan.Room.NONE || FloorPlan.clearlyIn(at) != FloorPlan.Room.NONE) {
                b.room = room;
            }
            // Else someone standing at a line, whose position wanders over it: they are in the area they walked into.
            boolean clearly = by.stream().filter(k -> k.live(t) && !k.far).map(k -> k.sensor).distinct().count() > 1
                    && by.stream().anyMatch(k -> k.live(t) && !k.far && closest != null && k.sensor == closest);
            Posture posture = b.pose.at(t, b.x, b.z, moving, clearly);
            double[] spot = b.pose.spot(b.x, b.z);
            out.add(new Person(round(spot[0]), round(spot[1]), b.room, sensors, moving, sensors.size() > 1 || sensors.contains(closest),
                    false, (t - b.still) / 1000, b.id, round(v[0]), round(v[1]), posture, b.pose.up()));
        }
        out.sort(Comparator.comparing((Person p) -> p.room().ordinal()).thenComparingDouble(Person::z).thenComparingDouble(Person::x));
        return out;
    }

    /** Who rests, beside those seen now. Someone seen again where they rested takes up being them. */
    private List<Resting.Rest> rests(Map<Integer, Placement> on, List<Body> some, long t) {
        Map<Integer, Body> by = new HashMap<>();
        for (Body b : some) {
            if (b.id == 0) {
                b.id = resting.next();
            }
            by.put(b.id, b);
        }
        return resting.now(on, some.stream().map(People::seen).toList(), t, (s, r) -> {
            Body b = by.get(s.id());
            b.id = r.id;
            b.real |= r.real;
            if (Math.hypot(b.x - r.x, b.z - r.z) <= SPOT) {
                b.still = Math.min(b.still, r.still);
                b.pose = r.pose;
            }
        });
    }

    private static Resting.Seen seen(Body b) {
        return new Resting.Seen(b.id, b.x, b.z, b.shown);
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private static double off(Track a, Track b) {
        return off(a.x - b.x, a.z - b.z, a.spread(), b.spread());
    }

    /** How many times their errors together two spots are apart. */
    private static double off(double dx, double dz, double[] s, double[] r) {
        double a = s[0] + r[0], b = s[1] + r[1], c = s[2] + r[2], det = a * c - b * b;
        return Math.sqrt(Math.max(0, (c * dx * dx - 2 * b * dx * dz + a * dz * dz) / det));
    }
}
