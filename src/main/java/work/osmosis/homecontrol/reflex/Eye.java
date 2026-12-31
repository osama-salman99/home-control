package work.osmosis.homecontrol.reflex;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import work.osmosis.homecontrol.home.Home;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.Reading;

/**
 * What one sensor has said lately, as {@link Presence} reads it: whom its tracker holds, where on the home's floor and
 * whether they move, and when its range radar last felt someone still. It keeps one for each sensor and tells it
 * every reading.
 *
 * <p>Where someone is changes when the tracker measured it ({@link Reading#measuredAt}), not when that got here: a
 * reading held up on the way is as old as it is, and readings that come in a bunch are as far apart as they were
 * taken, so how fast someone walks is told from the way they really went in that time.
 */
final class Eye {

    /**
     * Seconds a position counts as moving after it last changed. A tracker repeats the very same position for someone
     * at rest, but also for an echo left behind where someone walked away; only a walker's position keeps changing.
     */
    static final double MOVING_FOR = 1.0;
    /** Someone is walking who came this far (m) in the last {@link #STEP_WITHIN} ms: not a position wandering about. */
    static final double STEP = 0.25;
    static final long STEP_WITHIN = 700;
    /**
     * One half of a position (x or y) that jumps this far (m) by itself has most likely lost its other half on the
     * way: the two come as separate messages, 20 ms apart at most. It waits for the other half, or {@link #HALF_WAIT} ms.
     */
    static final double HALF_JUMP = 0.5;
    static final long HALF_WAIT = 30;
    /** A slot whose position jumps this far (m) from one reading to the next now holds something else. */
    static final double OTHER = 1.0;
    /** How far (m) the tracker is rated to see: a position further off that never changes is an echo, not someone resting. */
    static final double RATED = 6.0;
    /** Someone first seen well inside a room, not walking in, is believed once they have come this far (m): echoes hardly move. */
    static final double COME = 0.5;

    /** One of the tracker's slots, and whom it holds. */
    static final class Slot {
        final int n;
        boolean held;
        double x, y;
        /** The spot on the home's floor, as {x, z}. */
        double[] spot;
        /** Where on the floor it first saw whom it holds. */
        double[] from;
        /** When the position last changed, as the tracker measured it, and whether it has since the slot was taken. */
        Instant movedAt;
        boolean moved;
        /**
         * The last spot it had them with a speed of their own. What a tracker keeps after someone went out of its sight has none,
         * though it may slide a metre on before it stands: out of the front door, it ended up at the table each time.
         */
        double[] lively;
        /** Since when a jump of one half of the position waits for the other; null while none does. */
        private Instant half;
        /** The spots of the last {@link #STEP_WITHIN} ms: when they were measured, x and z. */
        private final List<double[]> path = new ArrayList<>();

        Slot(int n) {
            this.n = n;
        }

        /** Whether its position is changing, so it is no echo left behind and no one at rest. */
        boolean moving(Instant now) {
            return held && moved && Duration.between(movedAt, now).toMillis() < MOVING_FOR * 1000;
        }

        /** Whether it is an echo from beyond the tracker's reach: too far, and not changing. */
        boolean stray(Instant now) {
            return Math.hypot(x, y) > RATED && !moving(now);
        }

        /** How far (m) it has come from where it was first seen. */
        double come() {
            return Math.hypot(spot[0] - from[0], spot[1] - from[1]);
        }

        /** Whether it is on its way somewhere, rather than a position wandering a little. */
        boolean walking(Instant now) {
            if (!moving(now) || path.isEmpty()) {
                return false;
            }
            double[] then = path.getFirst();
            return Math.hypot(spot[0] - then[1], spot[1] - then[2]) >= STEP;
        }

        /** How fast it goes over the last {@link #STEP_WITHIN} ms, in metres a second along x and z. */
        double[] pace() {
            double[] then = path.getFirst(), last = path.getLast();
            double s = Math.max(0.1, (last[0] - then[0]) / 1000);
            return new double[] {(last[1] - then[1]) / s, (last[2] - then[2]) / s};
        }

        /** {@code seen} is when the tracker measured this, {@code now} when it is looked at. */
        private void take(Reading.Target t, Placement place, Instant seen, Instant now) {
            if (t == null) {
                held = false;
                half = null;
                path.clear();
                return;
            }
            if (t.x() == 0 || t.y() == 0) {
                // Half a position: the other half is on its way (or both are being cleared).
                return;
            }
            boolean news = !held || t.x() != x || t.y() != y;
            if (held && news) {
                boolean both = t.x() != x && t.y() != y;
                if (!both && Math.abs(t.x() - x) + Math.abs(t.y() - y) > HALF_JUMP) {
                    half = half == null ? now : half;
                    if (Duration.between(half, now).toMillis() < HALF_WAIT) {
                        return;
                    }
                }
            }
            half = null;
            boolean same = held && Math.hypot(t.x() - x, t.y() - y) < OTHER;
            if (news) {
                moved = same;
                movedAt = seen;
            }
            held = true;
            x = t.x();
            y = t.y();
            // Placed at every reading: the calibration can move the sensor on the plan at any moment.
            spot = place.floor(x, y);
            if (!same) {
                lively = null;
            }
            if (t.speed() != 0) {
                lively = spot;
            }
            if (!same) {
                from = spot;
                path.clear();
            }
            if (news) {
                path.removeIf(p -> seen.toEpochMilli() - p[0] > STEP_WITHIN);
                path.add(new double[] {seen.toEpochMilli(), spot[0], spot[1]});
            }
        }
    }

    final int number;
    final Slot[] slots = new Slot[LivingSensor.TARGETS];
    /** Whether the sensor answers, and whether it has a place on the plan too, so it can say where anyone is. */
    boolean online, usable;
    /** Whether either radar says someone is there, wherever that is. */
    boolean someone;
    /** When its tracker last held anyone. */
    Instant trackedAt;
    /** When it last showed a sign of a person ({@link Presence#body}), not just of something that creeps. */
    Instant bodyAt;
    /** When its range radar last felt someone still, faintly (a {@link Presence#STILL_FAINT}) and for certain. */
    Instant faintAt, stillAt;
    /** When its range radar itself last said someone is there, moving or still: in an empty home it never does (measured over five hours). */
    Instant rangeAt;

    /** When its range radar last felt anything at all past its nearest gates ({@link Presence#STIRRED}), or gave no gates to tell by. */
    Instant stirredAt;

    /** The rooms it has any view of from where it hangs, worked out once for each place. */
    private Placement viewedFrom;
    private final Set<FloorPlan.Room> views = EnumSet.noneOf(FloorPlan.Room.class);
    private Placement place;
    private final Creep creep = new Creep();
    /** When its tracker measured the last reading taken. */
    private Instant seen;

    Eye(int number) {
        this.number = number;
        for (int i = 0; i < slots.length; i++) {
            slots[i] = new Slot(i + 1);
        }
    }

    /** Takes a reading; {@code room} is the room it hangs in, whose floor its still echoes are read from. */
    void take(Reading said, Placement place, FloorPlan.Room room, Instant now) {
        Instant seen = measured(said, now);
        Reading r = creep.of(said, seen.toEpochMilli());
        online = r.online();
        usable = online && place != null;
        this.place = place;
        List<Reading.Target> targets = r.tracker().targets();
        someone = r.tracker().presence() || r.range().presence();
        for (Slot s : slots) {
            s.take(usable ? find(targets, s.n) : null, place, seen, now);
        }
        if (!usable) {
            return;
        }
        if (held() > 0) {
            trackedAt = now;
        }
        if (Presence.body(r)) {
            bodyAt = now;
        }
        if (r.range().presence()) {
            rangeAt = now;
        }
        if (stirred(r.range().moveGates()) || stirred(r.range().stillGates())) {
            stirredAt = now;
        }
        List<Integer> gates = r.range().stillGates();
        int last = lastGate(place, room, r.range().gate());
        if (strong(gates, last, Presence.STILL_FAINT) >= 1) {
            faintAt = now;
        }
        if (strong(gates, last, Presence.STILL_ENERGY) >= Presence.STILL_GATES) {
            stillAt = now;
        }
    }

    /** When the tracker measured this reading: never after now, and never before the one it measured before. */
    private Instant measured(Reading said, Instant now) {
        Instant at = said.measuredAt() == null || said.measuredAt().isAfter(now) ? now : said.measuredAt();
        seen = seen != null && at.isBefore(seen) && !seen.isAfter(now) ? seen : at;
        return seen;
    }

    /** Whether any part of a room's floor is within its reach, through a wall or not. */
    boolean views(FloorPlan.Room room) {
        if (!place.equals(viewedFrom)) {
            viewedFrom = place;
            views.clear();
            double[] home = Home.get().plan() == null ? null : Home.get().plan().inner();
            for (double x = home == null ? 0 : home[0]; home != null && x < home[2]; x += 0.5) {
                for (double z = home[1]; z < home[3]; z += 0.5) {
                    double[] s = place.sees(x, z);
                    if (s[1] > 0 && Math.hypot(s[0], s[1]) < RATED && Math.toDegrees(Math.atan2(Math.abs(s[0]), s[1])) < Presence.SIDE) {
                        views.add(FloorPlan.room(x, z, 0));
                    }
                }
            }
        }
        return views.contains(room);
    }

    /** How many people its tracker holds. */
    int held() {
        int n = 0;
        for (Slot s : slots) {
            n += s.held ? 1 : 0;
        }
        return n;
    }

    /** Every slot taken: it may have no slot left for someone else. */
    boolean full() {
        return held() >= slots.length;
    }

    private static boolean stirred(List<Integer> gates) {
        return gates == null || gates.stream().allMatch(Objects::isNull)
                || gates.stream().skip(Presence.FIRST_GATE).anyMatch(e -> e != null && e >= Presence.STIRRED);
    }

    /** Whether its range radar felt anything at all within the last {@link Presence#STIRRED_FOR} ms. */
    boolean stirred(Instant now) {
        return stirredAt != null && Duration.between(stirredAt, now).toMillis() < Presence.STIRRED_FOR;
    }

    /** Whether it showed a sign of a person within the last {@link Presence#BODY_FOR} seconds. */
    boolean body(Instant now) {
        return bodyAt != null && Duration.between(bodyAt, now).toSeconds() < Presence.BODY_FOR;
    }

    /** The furthest gate that still lies in the room, up to {@link Presence#LAST_GATE}: beyond it is another room. */
    static int lastGate(Placement place, FloorPlan.Room room, double gate) {
        double reach = FloorPlan.reach(room, place.x(), place.z());
        return reach <= 0 || gate <= 0 ? Presence.LAST_GATE : Math.min(Presence.LAST_GATE, (int) (reach / gate));
    }

    /** How many gates from the first one read ({@link Presence#FIRST_GATE}) to {@code last} show {@code energy} or more. */
    static int strong(List<Integer> gates, int last, int energy) {
        int n = 0;
        for (int i = Presence.FIRST_GATE; gates != null && i <= last && i < gates.size(); i++) {
            n += Objects.requireNonNullElse(gates.get(i), 0) >= energy ? 1 : 0;
        }
        return n;
    }

    private static Reading.Target find(List<Reading.Target> targets, int n) {
        for (Reading.Target t : targets) {
            if (t.n() == n) {
                return t;
            }
        }
        return null;
    }
}
