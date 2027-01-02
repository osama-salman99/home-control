package work.osmosis.homecontrol.reflex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.IntStream;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.Reading;

/**
 * Whoever went still. A tracker lets go of a target that has not moved for half a minute, so someone asleep or on the
 * couch would be nobody. The range radar beside it has no angle but does feel a body that only breathes, and how far off
 * it is. So whoever the trackers lose while not walking stays where they were for as long as the range radar of the closest sensor, or
 * of one that saw them last (it may have done so through a wall, and better), feels someone that far away ({@link #felt}), averaged over a few seconds: a sleeper is at times felt so
 * faintly that no single reading tells, and an empty room gives a stray strong one.
 *
 * <p>Where nobody gets away unseen they stay unfelt too ({@link #stays}): standing at the kitchen counter both radars
 * lose a person for minutes. Someone seen again at the spot is them getting up. Someone new seen elsewhere may be them too, having walked there
 * unseen: then they do not count until the spot has been felt for {@link #SURE} longer, with nobody else about at the same
 * distance from that radar. Whoever is seen getting up there and is followed to somewhere else has left it, whatever the radar goes on feeling:
 * a bed was felt for minutes after the only one at home got out of it. Of two spots with nobody seen at either only the one they were last seen at counts. Not so with company: once two were clearly there at once, somebody seen elsewhere is the other
 * one, and it is better to count a chair for a moment than to lose a guest who sleeps.
 */
final class Resting {

    /** How strong (0-100) the averaged still energy of someone resting is at least. An empty room averages 4 to 5. */
    static final double FELT = 8.5;
    /** Over how long (ms) it is averaged. */
    static final double OVER = 7000;
    /** What one reading counts for at most, so a spot someone strongly felt has left falls silent in some 6 s. */
    static final double MOST = 20;
    /** How much nearer and further (m) than where the tracker had them the radar may feel them. */
    static final double NEARER = 1.2, FURTHER = 0.8;
    /** The first distance steps always read something of the wall or ceiling it hangs on: never used. */
    static final int FIRST = 2;
    /** How long (ms) someone may go unfelt: a sound sleeper was for 28 s at most. */
    static final long QUIET = 45_000;
    /** The same while somebody seen is as far from that radar, so nobody can tell which of them it feels. */
    static final long EITHER = 180_000;
    /** The same while someone new is about, who may be them. */
    static final long GONE = 3000;
    /**
     * How long (ms) the spot must be felt beside someone new for them to be two people: a chair somebody got up from is
     * taken for a body for a good while.
     */
    static final long SURE = 120_000;
    /** How long (ms) two or more must be seen at once for there to be company: one person was two for 37 s at most. */
    static final long COMPANY = 45_000;
    /** More than this many are not told apart. */
    static final int CROWD = 6;
    /** How long (ms) after the last time there were two there still is company, unless the home was empty since. */
    static final long LINGERS = 3_600_000;
    /** The same once somebody was seen there and went on while there is company, and with nobody else about. */
    static final long SURE_TWO = 12_000;
    /** How long (ms) one that may be made up is seen after another was lost, to be where that one is. */
    static final long OUTLIVES = 10_000;
    /** How long (ms) two must have been seen together to be known as two. */
    static final long TOGETHER = 20_000;
    /** How close (m) to the spot someone is seen again. */
    static final double BACK = 2.0;
    /** How close (m) even somebody else is taken for them: two trackers' targets this close are one body as a rule. */
    static final double SAME = 0.6;

    /**
     * How long (ms) someone stays where they rest while no radar that could feel them is heard: after a restart the sensors are
     * heard one after another, and one that is yet to be heard does not say nobody is there.
     */
    static final long AWAY = People.SILENT;

    /** Someone the trackers see now: who they are, where, and since when they were seen beside others. */
    record Seen(int id, double x, double z, long since) {
    }

    /** Someone at rest: who, where, and since when they have been still. */
    static final class Rest {
        int id;
        final double x, z;
        final long still;
        final Pose pose;
        final Set<Integer> others = new HashSet<>();
        /** The sensors that saw them last, those that felt them last, and whether they do now. */
        final Set<Integer> saw;
        List<Integer> by = List.of();
        boolean now;
        /** When the trackers lost them. */
        final long lost;
        long felt, doubt = -1;
        /** Since when no radar that could feel them is heard, or -1. */
        long away = -1;
        /** Since when someone else has been seen who may be them, or -1: a spot nobody feels is theirs until that one has lasted. */
        long strange = -1;
        /** Whether the sensor closest to them, or two, saw them for longer than a target a tracker makes up lasts. */
        final boolean real;
        /** Whether it is open if they are still there: just lost, seen up again, or perhaps someone seen elsewhere. */
        boolean open = true, shown = true;
        /** Whether somebody was seen there since. */
        boolean met;
        /** Who was seen there last. */
        int up;

        Rest(int id, double x, double z, Set<Integer> saw, Pose pose, long still, long t, boolean real) {
            this.real = real;
            this.id = id;
            this.x = x;
            this.z = z;
            this.saw = saw;
            this.pose = pose;
            this.still = still;
            this.lost = t;
            this.felt = t;
        }
    }

    private static final long NEVER = Long.MIN_VALUE / 2;

    private final List<Rest> rests = new ArrayList<>();
    private final Map<Integer, double[]> levels = new HashMap<>();
    private final Map<Integer, Reading.Range> last = new HashMap<>();
    /** When each sensor's range radar was last heard. */
    private final Map<Integer, Long> spoke = new HashMap<>();
    /** Where each sensor hangs, or hung when it was last heard. */
    private final Map<Integer, Placement> places = new HashMap<>();
    private long time;
    /** When fewer than this many were last seen at once, and when there last was company of that many. */
    private final long[] fewer = new long[CROWD + 1], company = new long[CROWD + 1];
    private int ids;

    Resting() {
        clear();
    }

    /** A number for someone not known before. */
    int next() {
        if (ids == 0) {
            // Not from 1 again after a restart: a number is nobody else's for a long while.
            ids = (int) (time / 1000 % 1_000_000_000);
        }
        return ++ids;
    }

    void clear() {
        rests.clear();
        Arrays.fill(fewer, Long.MAX_VALUE);
        Arrays.fill(company, NEVER);
        levels.clear();
        last.clear();
        spoke.clear();
        places.clear();
    }

    /** Nothing was heard for this long (ms): that nobody was felt meanwhile says nothing. */
    void missed(long gap) {
        rests.forEach(r -> r.felt += gap);
        spoke.replaceAll((n, at) -> at + gap);
    }

    /** Goes on with the numbers after another's. */
    void after(Resting other) {
        ids = Math.max(ids, other.ids);
    }

    /** When the trackers last lost anyone who may still rest. */
    long lost() {
        return rests.stream().mapToLong(r -> r.lost).max().orElse(NEVER);
    }

    /** Takes in what the range radars say. */
    void hear(Map<Integer, Reading.Range> ranges, long t) {
        double part = 1 - Math.exp(-Math.max(0, t - time) / OVER);
        time = t;
        ranges.keySet().forEach(n -> spoke.put(n, t));
        spoke.values().removeIf(at -> t - at >= AWAY);
        levels.keySet().retainAll(spoke.keySet());
        last.keySet().retainAll(spoke.keySet());
        ranges.forEach((n, r) -> {
            Reading.Range before = last.put(n, r);
            double[] level = levels.get(n);
            if (level == null) {
                levels.put(n, level = new double[LivingSensor.GATES]);
                before = r;
                for (int g = 0; g < level.length; g++) {
                    level[g] = energy(r, g);
                }
            }
            for (int g = 0; g < level.length; g++) {
                level[g] += (energy(before, g) - level[g]) * part;
            }
        });
    }

    private static double energy(Reading.Range r, int gate) {
        Integer e = gate < r.stillGates().size() ? r.stillGates().get(gate) : null;
        return e == null ? 0 : Math.min(MOST, e);
    }

    /**
     * For how long (ms) someone who went still at a spot is there with no radar feeling them: nobody leaves without walking,
     * and a tracker sees whoever walks. So they were really seen, and the spot is away from every way out of the sensors'
     * sight: in the bedroom its door, elsewhere the doors the plan names. The room's own rule holds it as long ({@link Presence}).
     */
    private static long stays(Rest r) {
        double[] spot = {r.x, r.z};
        if (!r.real) {
            return 0;
        }
        if (FloorPlan.room(spot) == FloorPlan.Room.BEDROOM) {
            return FloorPlan.toDoor(spot) > Presence.DOOR_LEFT ? Presence.STILL_ALONE_MAX * 1000L : 0;
        }
        return FloorPlan.keptIn(spot) ? Presence.STAYS_MAX * 1000L : 0;
    }

    /** Whether anyone rests. */
    boolean any() {
        return !rests.isEmpty();
    }

    /** Whoever the trackers lost: whether they were really seen, since when they were still, when they last moved and were last seen, and who else was about then. */
    void lost(Seen who, boolean real, Set<Integer> saw, Pose pose, long still, long stirred, long seen, List<Seen> about) {
        int id = who.id();
        double x = who.x(), z = who.z();
        Rest r = new Rest(id, x, z, saw, pose, still, seen, real);
        about.stream().filter(s -> s.id() != id && stirred - Math.max(s.since(), who.since()) >= TOGETHER).forEach(s -> r.others.add(s.id()));
        // One that did not count any more was them before they were seen here again.
        rests.removeIf(o -> o.id == id || !r.others.contains(o.id) && Math.hypot(o.x - x, o.z - z) <= BACK);
        // Two spots only felt do not vouch for each other: that takes company.
        for (Rest o : rests) {
            if (o.shown && company(time) > 1) {
                o.others.add(id);
                r.others.add(o.id);
            }
        }
        rests.add(r);
    }

    /** Who is resting now. {@code same} is told when someone seen turns out to be someone who rested: {seen, rest}. */
    List<Rest> now(Map<Integer, Placement> on, List<Seen> seen, long t, BiConsumer<Seen, Rest> same) {
        Map<Seen, Rest> back = new HashMap<>();
        for (Seen s : seen) {
            rests.stream().filter(r -> Math.hypot(r.x - s.x(), r.z - s.z()) <= (r.others.contains(s.id()) ? SAME : BACK))
                    .min(Comparator.comparingDouble(r -> Math.hypot(r.x - s.x(), r.z - s.z()))).ifPresent(r -> back.put(s, r));
        }
        for (int k = 2; k <= CROWD; k++) {
            fewer[k] = seen.size() < k ? t : Math.min(fewer[k], t);
            if (seen.isEmpty() && rests.isEmpty()) {
                company[k] = NEVER;
            } else if (t - fewer[k] >= COMPANY) {
                company[k] = t;
            }
        }
        boolean two = company(t) > 1;
        places.putAll(on);
        for (Rest r : List.copyOf(rests)) {
            List<Integer> could = speak(r), able = could.stream().filter(on::containsKey).toList();
            if (able.isEmpty()) {
                // No range radar to tell, or none that is heard just now.
                r.away = r.away < 0 ? t : r.away;
                if (could.isEmpty() || t - r.away >= AWAY) {
                    rests.remove(r);
                }
                continue;
            }
            if (r.away >= 0) {
                // That nobody was felt meanwhile says nothing.
                r.felt += t - r.away;
                r.away = -1;
            }
            List<Integer> by = able.stream().filter(n -> felt(n, on.get(n), r)).toList();
            boolean felt = !by.isEmpty();
            r.now = felt;
            if (felt || r.by.isEmpty()) {
                r.by = felt ? by : able;
            }
            // Nobody can tell which of two that are as far from a radar it feels.
            boolean theirs = (felt ? by : able).stream().allMatch(n -> seen.stream().anyMatch(s -> within(on.get(n), r, s)));
            if (felt && !(two && theirs)) {
                r.felt = t;
            }
            Seen up = back.entrySet().stream().filter(e -> e.getValue() == r).map(Map.Entry::getKey).findFirst().orElse(null);
            List<Seen> strangers = seen.stream().filter(s -> !r.others.contains(s.id())).toList();
            if (up != null || strangers.isEmpty()) {
                r.strange = -1;
            }
            if (up != null) {
                if (r.up != up.id()) {
                    same.accept(up, r);
                    r.up = r.id;
                }
                r.open = true;
                r.met = true;
                r.shown = false;
                r.doubt = -1;
            } else if (!two && r.others.isEmpty() && seen.stream().anyMatch(s -> s.id() == r.id)) {
                // They got up from here themselves and have been followed since: what is still felt here is the bed or chair.
                r.shown = false;
                if (r.strange < 0) {
                    r.strange = t;
                }
                if (t - r.strange >= GONE) {
                    rests.remove(r);
                }
            } else if (!strangers.isEmpty() && (!two || r.met)) {
                r.open = true;
                r.shown = false;
                if (r.strange < 0) {
                    r.strange = t;
                }
                // Felt through a wall only, and not by the sensor closest to the spot, it may be whoever is seen on the other side.
                if (r.doubt < 0 || !two && (theirs || !by.contains(closest(on, r)))) {
                    r.doubt = t;
                }
                if (t - Math.max(r.felt, r.strange) >= (two && theirs ? EITHER : GONE)) {
                    rests.remove(r);
                } else if (t - r.doubt >= (two ? SURE_TWO : SURE)) {
                    // They are still there and so is whoever is seen: two people.
                    strangers.forEach(s -> r.others.add(s.id()));
                    if (r.others.contains(r.id)) {
                        r.id = next();
                    }
                    r.up = 0;
                    r.open = false;
                    r.met = false;
                    r.shown = true;
                    r.doubt = -1;
                }
            } else {
                if (r.doubt < 0 || !felt) {
                    r.doubt = t;
                }
                r.open &= t - r.doubt < SURE_TWO;
                // Unfelt, they are there all the same where nobody gets away unseen; not with company, when it may be the other one who left.
                boolean stays = !two && t - r.felt < stays(r);
                r.shown = (!r.open || felt || stays) && (two || !outlived(r));
                if (!stays && t - r.felt >= (two && theirs ? EITHER : r.open ? GONE : QUIET)) {
                    rests.remove(r);
                }
            }
        }
        // With company no more than were seen at once; whoever has been resting longest is the least likely to be a chair.
        return rests.stream().filter(r -> r.shown).sorted(Comparator.comparingLong(r -> r.still))
                .limit(two ? Math.max(0, company(t) - seen.size()) : rests.size()).toList();
    }

    /**
     * Whether someone was still seen elsewhere after this one was lost, and rests there now, with nothing to say they are two.
     * One person in a bed against a wall is read on both sides of it, and lies where the trackers had them last.
     */
    private boolean outlived(Rest r) {
        return rests.stream().anyMatch(o -> o != r && o.lost > r.lost && (o.real || !r.real || o.lost - r.lost >= OUTLIVES)
                && !r.others.contains(o.id) && !o.others.contains(r.id));
    }

    private Integer closest(Map<Integer, Placement> on, Rest r) {
        return levels.keySet().stream().filter(on::containsKey)
                .min(Comparator.comparingDouble(n -> Math.hypot(on.get(n).x() - r.x, on.get(n).z() - r.z))).orElse(null);
    }

    /** How many have been in company lately, or 1. */
    private int company(long t) {
        return IntStream.rangeClosed(2, CROWD).filter(k -> t - company[k] < LINGERS).max().orElse(1);
    }

    /** The sensors whose range radars speak for a spot: the closest, and those that saw them there. */
    private List<Integer> speak(Rest r) {
        // The closest is still the closest while it is not heard for a moment: one further off does not speak for it.
        List<Integer> able = levels.keySet().stream().filter(places::containsKey)
                .sorted(Comparator.comparingDouble(n -> Math.hypot(places.get(n).x() - r.x, places.get(n).z() - r.z))).toList();
        return able.stream().filter(n -> n.equals(able.getFirst()) || r.saw.contains(n)).sorted().toList();
    }

    private boolean felt(int n, Placement p, Rest r) {
        return feels(n, p, r.x, r.z);
    }

    /** Whether a sensor's range radar feels someone as far away as a spot. */
    boolean feels(int n, Placement p, double x, double z) {
        if (!levels.containsKey(n)) {
            return false;
        }
        double gate = last.get(n).gate(), far = away(p, x, z);
        double[] level = levels.get(n);
        int to = Math.clamp((int) ((far + FURTHER) / gate), FIRST, level.length - 1);
        for (int g = Math.clamp((int) ((far - NEARER) / gate), FIRST, to); g <= to; g++) {
            if (level[g] >= FELT) {
                return true;
            }
        }
        return false;
    }

    /** Whether someone seen is at such a distance from the sensor that what it feels may be them. */
    private static boolean within(Placement p, Rest r, Seen s) {
        return within(p, r.x, r.z, s.x(), s.z());
    }

    static boolean within(Placement p, double x, double z, double ox, double oz) {
        double d = away(p, ox, oz) - away(p, x, z);
        return d >= -NEARER - NEARER && d <= FURTHER + NEARER;
    }

    /** How far (m) someone at a spot is from the sensor, up where it hangs. */
    private static double away(Placement p, double x, double z) {
        return Math.hypot(Math.hypot(x - p.x(), z - p.z()), p.drop());
    }
}
