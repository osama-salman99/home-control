package work.osmosis.homecontrol.reflex;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.Sensors;

/**
 * Where people are in the home: the one place between the sensors and whatever acts on people, such as the lights
 * ({@link Reflex}). It takes every reading of every sensor and gives one {@link Snapshot}: the people, and for each room
 * whether someone is in it, nobody is, or nothing can tell. Nothing in it says which sensor saw them, so a sensor can
 * be added, moved or lost without anything past this class knowing.
 *
 * <p>Each sensor's placement turns what its tracker holds into spots on the home's floor ({@link Placement#floor}), and
 * the floor plan says which area a spot is in ({@link FloorPlan}). What each said lately is kept in an {@link Eye}. A new
 * snapshot is made on the very reading that brings the news, from whichever sensor; nothing waits for a next one.
 *
 * <p><b>Coming in.</b> Someone comes into a room ({@link InRoom#came}) as soon as one of these holds, with a sign of a
 * body rather than of something that creeps ({@link #body}):
 * <ul>
 * <li>its own sensor has someone walking on its floor: past the line at all. Someone who only stands there, or appears
 *     out of nothing, must be a step inside ({@link FloorPlan#MARGIN}), as a position wanders a few decimetres;
 * <li>its own sensor and another both have someone in the room, one of them moving;
 * <li>its own sensor is not answering, and another has someone moving a step inside.
 * </ul>
 * A position that has not changed for a second is no arrival: a tracker leaves such echoes behind where someone
 * walked away. Nor is someone only one tracker in the home sees while the range radar beside it feels nothing at all
 * ({@link #STIRRED}): it makes such walkers up now and then. The radars see through inner walls, and one sensor alone puts someone on the wrong side of a line easily,
 * the further away the easier: while a room's own sensor, with the clear view, answers, another's word needs its own too.
 *
 * <p>Whichever sensor knows it will do: all of them taken together, someone who walks onto a room's floor has come in
 * ({@link Zone#walkedInto}), whether or not the room's own tracker has them yet. A tracker only sees what moves, and now and
 * then misses somebody who takes a few steps into its room and stands.
 *
 * <p>The end of the living room the kitchen shares is where everybody passes, the bedroom's door opening on it. Someone there comes
 * into the living room or the kitchen once they head for that room's own floor ({@link Zone#passing}), and into the kitchen as
 * well once they have stopped there ({@link Zone#stopped}).
 *
 * <p><b>On their way.</b> Someone is about to come in ({@link InRoom#next}) when two sensors agree on them, walking, and
 * their path reaches the room's own floor within {@link #AHEAD} ms: over the open line, or through the bedroom's door, never
 * through a wall. The living room's end that the kitchen shares is not enough: people pass it on their way elsewhere.
 *
 * <p><b>Leaving.</b> A room is left when its own sensor holds someone elsewhere and nobody in it, or no longer holds
 * anyone in it while another sensor has them walking in that sensor's own room. Someone the trackers merely lose may only
 * be sitting still: they are taken to be in the room for {@link #LOST_WAIT} seconds, and as long as its own range radar
 * feels someone still ({@link #STILL_HOLD}). That radar tells distance and no direction, and feels people through walls,
 * so it never counts for someone last seen elsewhere, and never brings anyone in. It stops counting once the tracker has
 * seen nobody for {@link #STILL_ALONE_MAX} seconds, so something that echoes like a person is not taken for one for good.
 * Someone lost within {@link #BRIEF} seconds of coming in, whom one tracker alone ever spoke for, is held by that radar
 * only once it says for itself that someone is there: a tracker now and then reports a target that is not.
 *
 * <p>The bedroom has one door, so nobody leaves or comes in but through it. Someone standing in it has not left, whatever
 * one sensor says, until all of them taken together have them past it ({@link Zone#atDoor}). Someone lost well inside is still there,
 * felt or not, until someone is seen walking elsewhere; and someone who turns up in the middle of it, or in bed, did not just come in,
 * unless all the sensors taken together followed somebody in through the door a moment before ({@link #THROUGH_FOR}): the trackers lose
 * a walker in the door, and the room's own first shows them well inside.
 * Someone who lay in it and is then up and walking about, or for a moment clearly beside the bed, has got up ({@link InRoom#rose}): only the
 * one who lay there, at any hour. Turning over, or sitting up in the middle of the bed, is neither.
 *
 * <p>The first readings after a start are the starting point, not an arrival; and as someone sitting still takes a while
 * to show, a room nobody is seen in cannot be told to be empty for the first {@link #STILL_HOLD} seconds.
 *
 * <p>A room whose sensor goes quiet is judged by the others that have a view of it, through a wall included: they can see
 * someone come in, or turn up elsewhere. Only a room no working sensor has any view of cannot be told at all.
 *
 * <p>A room with no sensor of its own (one sensor for the home) goes by what the others see of it: someone a step
 * inside is in it, someone a step inside another area, or nobody seen at all, means it is empty.
 *
 * <p>A person's own word beats the sensors' for the moment it is given ({@link #told}).
 *
 * <p>A tracker follows at most {@link #TRACKER_SLOTS} people, its own choice of which. While a room's sensor holds that
 * many and none of them in the room, there may be a fourth in it, so nothing can tell that it is empty.
 */
@Service
@org.springframework.context.annotation.DependsOn("homeFile")
public class Presence {

    /** What a room is taken to be. */
    public enum Is {
        SOMEONE, NOBODY,
        /** Nothing can tell: no working sensor has a view of it, or none can vouch for it being empty. */
        UNKNOWN
    }

    /** Why nobody seen in a room does not make it empty: someone still is felt, too many people to follow, or no view of it. */
    public enum Why { STILL, CROWDED, BLIND }

    /** Someone in the home, on its floor: metres as in the home file, and the area they are in; {@code held} when resting there, seen by nothing. */
    public record Someone(double x, double z, FloorPlan.Room room, boolean moving, boolean sure, boolean held) {
    }

    /**
     * One room.
     *
     * @param is    whether someone is in it
     * @param seen  whether they are seen; false for someone only taken to be there still
     * @param since since when they are seen, or since when nobody is: the last moment anything said someone was there
     * @param until when nobody is seen: before this it is not taken to be empty, however long that is; null when it is
     * @param why   why it is not taken to be empty, when that is no person seen
     * @param came  how many times someone has come in; someone there from the start never did
     * @param left  whether whoever was in it was seen to go, rather than only lost, and nobody may have been in there with them
     * @param felt  when anything last hinted at someone in it, through a wall or not
     * @param next  who is on their way in, while nobody is seen in it; null for nobody
     * @param rose  how many times someone who lay in it has got up, in the bedroom; {@code lain} is since when the last one had been lying
     * @param abed  since when someone has been lying in the bedroom with nobody up and about in it; null while that is not so
     */
    public record InRoom(Is is, boolean seen, Instant since, Instant until, Why why, int came, boolean left, Instant felt, Coming next,
                         int rose, Instant lain, Instant abed) {
    }

    /** Someone walking towards a room, from which area, and when they will be in it if they keep walking as they do. */
    public record Coming(FloorPlan.Room from, Instant due) {
    }

    /** Where someone last came to or walked on from, and since when they have been there. */
    private record Stop(Instant since, double x, double z) {
    }

    /** Where everyone is at one moment; {@code settled} once the first readings after a start are over. */
    public record Snapshot(Instant at, List<Someone> people, Map<FloorPlan.Room, InRoom> rooms, boolean settled) {
    }

    /** What the page shows of who watches a room: the number of the sensor in it (null for none), and whether what it goes by answers. */
    public record Watch(Integer sensor, boolean sensorOnline) {
    }

    /** The home's sensors: what each says, where each hangs, and which one is in a room. */
    interface Eyes {
        List<Integer> numbers();

        /** The full reading of one, or null while it has never said anything. */
        Reading reading(int number);

        /** Where one hangs, or null while it has no place. */
        Placement placement(int number);

        /** The one in a room, or null for none. */
        Integer in(FloorPlan.Room room);

        /** Told each time one says something, with its number. */
        void watch(IntConsumer onReading);
    }

    private static final Logger log = LoggerFactory.getLogger(Presence.class);
    /**
     * Still energy (0-100), and at how many gates at once, at which a range radar is taken to feel someone still. In an
     * empty home the gates wander up to 8 or 9; someone in the room reads this at least once every 21 s (measured). One
     * gate alone is not enough: after someone leaves, the nearest one goes on echoing for close to a minute.
     */
    static final int STILL_ENERGY = 12, STILL_GATES = 2;
    /**
     * The same for the living room: its sensor hardly wanders (3 at most, nine times in ten), and someone sitting dead
     * still far from it reads no more than a few.
     */
    static final int STILL_FAINT = 4;
    /** The range radar's gates read for it: 1.5 to 6 m, less where the room ends sooner. Gate 1 always sees something fixed. */
    static final int FIRST_GATE = 2, LAST_GATE = 7;
    /**
     * Seconds one still sign counts for. Still signs from someone sitting can be tens of seconds apart: too short
     * finds the room empty under them, too long finds it occupied after they go.
     */
    static final int STILL_HOLD = 30;
    /** For how long (ms) someone must be in front of the bathroom to have come into the kitchen ({@link Zone#inFront}). */
    static final int FRONT_FOR = 400;
    /**
     * For how long (ms) someone must stay within {@link #SPOT} metres at the end of the living room the kitchen shares to have
     * come there ({@link Zone#stopped}), rather than be crossing it on the way through the bedroom's door.
     */
    static final int STOPPED_FOR = 1000;
    static final double SPOT = 0.5;
    /** The same in the bedroom, where people lie still for hours: three times the longest gap measured there (21 s). */
    static final int STILL_HOLD_BED = 60;
    /** Seconds without a hint of anyone in the bedroom after which nobody can be left in it, whoever went in or came out. */
    static final int EMPTY_FOR = 60;
    /**
     * Seconds someone known to be in the bedroom counts for after the last look: held resting ({@link Someone#held}), or seen by
     * another sensor through the wall. Only there: in the other rooms the room's own radar measured better, as someone is held
     * there for up to a minute after they went.
     */
    static final int HELD_FOR = 2;
    /** How near (m) the bedroom's door someone first seen in it must have been to have come in through it. */
    static final double DOOR_STEP = 1.2;
    /**
     * For how long (ms) after somebody was followed in through the bedroom's door whoever turns up inside is them. The tracker
     * that followed them to the door holds them there for a second and then jumps to where they are, and the bedroom's own first
     * shows them well inside: no one target was both outside and in, and the jump gives them a new number (measured: 0.7 s).
     * Long enough to walk the length of the room.
     */
    static final long THROUGH_FOR = 3000;
    /**
     * How near (m) its door someone in the bedroom must last have been seen to have left it. A tracker losing someone who
     * lies down can slide them on through the wall for a second, at the speed they last had.
     */
    static final double DOOR_LEFT = 1.5;
    /** Milliseconds two people must be seen in the bedroom at once before it may hold more than one: a tracker takes one for two now and then. */
    static final long TWO_FOR = 3000;
    /**
     * Seconds a room waits at least for someone its tracker lost without anything saying they left, however short the
     * wait is set: it loses people who stop walking for up to ten seconds before either radar has them again.
     */
    static final int LOST_WAIT = 10;
    /**
     * Seconds from coming in within which someone lost again was hardly seen. A tracker now and then reports a target
     * that is not there, moving fast for about a second (measured: 1.3 s, at night in an empty kitchen). On one
     * tracker's word alone such a stay is not held by a faint still echo, which an empty room gives half the time.
     */
    static final int BRIEF = 3;
    /** Two sightings nearer than this (m) may be one person, seen by two sensors that disagree; further apart they are two. */
    static final double TWO_APART = 2.0;
    /** Two sensors' sightings nearer than this (m) are one person almost for certain: what a placed pair differs by, twice over. */
    static final double ONE_PERSON = 1.0;
    /** Seconds a second person seen elsewhere still explains the one seen there after the room's own is lost. */
    static final int COMPANY = 2;
    /**
     * What a person coming in shows and a small robot moving low across the floor does not: moving energy of 15 or
     * more at a gate past 1.5 m, still energy of 30 or more from 1.5 to 6 m, or a tracker speed of 0.4 m/s or more.
     * A robot vacuum creeps at under 0.4 m/s and echoes weakly; nearly every person walking in shows one of these at
     * once, and the rest within a minute.
     */
    static final int BODY_MOVE = 15, BODY_STILL = 30;
    static final double BODY_SPEED = 0.4;
    /** Seconds such a sign counts for an arrival: someone walking in shows it in the steps before they are placed. */
    static final int BODY_FOR = 8;
    /**
     * What a range radar reads at least, at any gate past the nearest, for up to so long (ms) before, when a person its
     * tracker sees comes in. A target the tracker makes up walks as fast as a person, but this radar feels nothing of it.
     */
    static final int STIRRED = 10;
    static final long STIRRED_FOR = 2000;
    /**
     * Seconds after the sensors are first heard (a start, a deploy's new copy) in which its readings only set
     * where people are, never an arrival: its first readings come in pieces, and a room can look empty and then
     * entered a moment later with someone sitting in it all along.
     */
    static final int SETTLE = 5;
    /** Seconds the still signal alone counts for someone after the tracker last saw anyone. */
    static final int STILL_ALONE_MAX = 7200;
    /**
     * Seconds someone lost where there is no way out of the sensors' sight is taken to be there still, felt or not, while
     * nobody is seen walking anywhere else: nobody leaves without walking, and a tracker sees whoever walks. Someone
     * standing still at the kitchen counter was missed by both radars for three minutes on end, and someone sitting
     * there for 42 (measured); the limit, the bedroom's own, is for the day a tracker does miss someone walking out.
     */
    static final int STAYS_MAX = 7200;
    /** How near (m) where someone was lost a tracker's new sighting is them moving again, not somebody coming in. */
    static final double BACK = 1.5;
    /** Seconds a position near a room, outside its floor, may stand unchanged before it is an echo that speaks for nobody. */
    static final int ECHO_AFTER = 2;
    /** How many people the tracker follows at most. */
    static final int TRACKER_SLOTS = LivingSensor.TARGETS;
    /** How long before (ms) and how near (m) someone walking to a room is said to be on their way in. */
    static final long AHEAD = 800;
    static final double AHEAD_WITHIN = 1.3;
    /** Two sensors' sightings of someone walking that are nearer than this (m) agree on them. */
    static final double AGREE = 1.3;
    /** How far off its middle line (degrees) a sensor still sees. */
    static final double SIDE = 60;

    private final Eyes sources;
    private final People merged;
    private final Clock clock;
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<FloorPlan.Room>> answers = new CopyOnWriteArrayList<>();
    private Instant startedAt;
    /** Whether it is still being worked out where everyone was before a restart: readings are left alone until then. */
    private boolean waiting;
    private volatile boolean known = true;
    /** What was answered on the page meanwhile. */
    private FloorPlan.Room answered;
    /** What each sensor said lately, by number. */
    private final Map<Integer, Eye> eyes = new TreeMap<>();
    /** The followed sensor's number: the living room's. */
    private final int living;
    /** {@link #SETTLE}; the tests that are not about a start set it to 0. */
    int settle = SETTLE;
    private final List<Zone> zones = List.of(new Zone(FloorPlan.Room.LIVING_ROOM, "living room"),
            new Zone(FloorPlan.Room.KITCHEN, "kitchen"), new Zone(FloorPlan.Room.BEDROOM, "bedroom"));
    private volatile Snapshot now;
    /** Everyone, as of the last reading. */
    private List<Someone> people = List.of();
    /** The same people with all that is known of them, for this class only. */
    private List<People.Person> persons = List.of();

    /** Whom a room is taken to hold. */
    private enum Who {
        /** Someone is seen in it. */
        IN,
        /** Whoever was in it is no longer seen, and nothing says they left: they may only be keeping still. */
        LOST,
        /** They left, or nobody has been felt in it for long enough. */
        OUT
    }

    /** What the sensors say of a room at one moment. */
    private enum Seen { HERE, MAYBE, AWAY, NOBODY }

    /** One room: which area of the floor plan it is, and what it is taken to be. */
    private final class Zone {
        final FloorPlan.Room room;
        final String name;
        /** Null until a sensor has said anything of it: the first reading is the starting point. */
        Who who;
        Instant since;
        /** When what the room goes by was first heard since the start; null until it was. */
        Instant heardSince;
        /** When they left, or were lost. */
        Instant leftAt;
        /** How many times someone has come in. */
        int came;
        /** Nobody seen in it does not make it empty before this. */
        Instant sureAt;
        /** Whether, nobody seen in it, that is not yet taken for empty: just after a start, or felt still by a sensor next door. */
        boolean open;
        /** Whether whoever was in it was seen to go. */
        boolean gone;
        /**
         * Whether whoever was seen last was seen in this room rather than in another. True until anyone has been seen
         * since the start: nothing says where they were before, so someone sitting still may be here.
         */
        boolean lastHere = true;
        /**
         * Whether they were last seen in the living room's end the kitchen shares: someone sitting still at the table
         * there keeps the kitchen on by the living room's still signal too.
         */
        boolean lastShared;
        /** When someone was last seen here while someone else was seen elsewhere: that one says nothing of this one leaving. */
        Instant companyAt;
        /** Whether something is in the room that gives no sign of a person: logged once, not at every reading. */
        boolean doubted;
        /** Whether nothing the room goes by was answering at the last look. */
        boolean quiet = true;
        /** Everyone the app knew of when its sensor went quiet. */
        Set<Integer> known = Set.of();
        /**
         * The tracker slots that held something in the room when the person said they were not in it, by sensor and
         * slot: that is not them, so it lights nothing until it leaves or is lost, and a new arrival is needed.
         */
        final Set<Integer> waived = new HashSet<>();
        /** When any sign last hinted at someone in it. */
        Instant felt;
        /** The bedroom: the slots, by sensor and slot, that have had whom they hold outside it. */
        final Set<Integer> outside = new HashSet<>();
        /** The bedroom: who was last seen well outside it, and who has come from there in at its door, by who they are. */
        final Set<Integer> beyond = new HashSet<>(), through = new HashSet<>();
        /** The bedroom: when one of those who came in at its door was last seen beside it. */
        Instant throughAt;
        /** Since when each person followed has been right in front of the bathroom. */
        final Map<Integer, Instant> front = new HashMap<>();
        /** Where each person at the end the kitchen shares was when they last came or walked on, and since when. */
        final Map<Integer, Stop> stops = new HashMap<>();
        /** The spot on this room's floor its own sensor last had someone at. */
        double[] lastSpot;
        /** The last spot in it where they had a speed of their own ({@link Eye.Slot#lively}). */
        double[] lastLively;
        /** Who has been in it, of the people followed. */
        final Set<Integer> mine = new HashSet<>();
        /** Where whoever was in it was lost, once the room gave them up without anyone seen leaving; null once someone is in it or was seen elsewhere. */
        double[] lostSpot;
        /** When whoever is in it was seen coming in; null when they were found in it at the start or said so themselves. */
        Instant cameAt;
        /** Whether they were lost again within {@link #BRIEF} of coming in, and whether anything but one tracker has spoken for them. */
        boolean brief, vouched;
        /** The bedroom: when anyone was last known to be in it, seen or held resting. */
        Instant heldAt;
        /** When anyone was last seen walking in another room. */
        Instant elsewhereAt;
        /** The bedroom: since when each person who lies in it has been lying, by who they are, and everyone listed at the last look. */
        final Map<Integer, Instant> lying = new HashMap<>();
        /** The same for whoever has got up beside it without a step yet: lying down again they never left it, and walking off they get up for good. */
        final Map<Integer, Instant> beside = new HashMap<>();
        Set<Integer> listed = Set.of();
        /** How many times someone who lay in it has got up, and since when the last one had been lying. */
        int rose;
        Instant lain;
        /** The bedroom: who has been up and walking in it and has not lain down since, and since when somebody lies there and nobody is up. */
        final Set<Integer> up = new HashSet<>();
        Instant abed;
        /** The bedroom: whether more than one person may be in it, so that one seen going leaves nobody certain to have. */
        boolean several = true;
        /** The bedroom: since when two are seen in it at once; null while they are not. */
        Instant twoSince;

        Zone(FloorPlan.Room room, String name) {
            this.room = room;
            this.name = name;
        }

        /** Whether its one door is the only way in and out. */
        private boolean closed() {
            return room == FloorPlan.Room.BEDROOM;
        }

        /** Seconds one still sign counts for here. */
        private int hold() {
            return closed() ? STILL_HOLD_BED : STILL_HOLD;
        }

        /** Notes any hint of someone in it, and which of the tracked have been outside the bedroom. */
        private void hint(Eye own, Instant now) {
            if (closed()) {
                for (Eye e : eyes.values()) {
                    for (Eye.Slot s : e.slots) {
                        if (e.usable && s.held && FloorPlan.gone(room, s.spot)) {
                            outside.add(key(e, s));
                        } else if (!s.held || s.spot == s.from) {
                            outside.remove(key(e, s));
                        }
                    }
                }
            }
            boolean hint = felt == null || own == null || !own.usable || who == Who.IN || now.equals(own.stillAt) || seenByAnother(own, now);
            for (int i = 0; !hint && i < own.slots.length; i++) {
                Eye.Slot s = own.slots[i];
                hint = s.held && !s.stray(now) && FloorPlan.near(room, s.spot);
            }
            if (hint) {
                felt = now;
            }
        }

        /** Who is on their way in, by two sensors that agree on them. */
        private Coming coming(Instant now) {
            Coming first = null;
            for (Eye e : eyes.values()) {
                for (Eye o : eyes.values()) {
                    if (e.number >= o.number || !e.usable || !o.usable) {
                        continue;
                    }
                    for (Eye.Slot s : e.slots) {
                        for (Eye.Slot t : o.slots) {
                            if (s.walking(now) && t.walking(now) && Math.hypot(s.spot[0] - t.spot[0], s.spot[1] - t.spot[1]) < AGREE) {
                                double[] v = s.pace(), w = t.pace();
                                Coming c = crossing((s.spot[0] + t.spot[0]) / 2, (s.spot[1] + t.spot[1]) / 2, (v[0] + w[0]) / 2, (v[1] + w[1]) / 2, now);
                                first = first == null || c != null && c.due().isBefore(first.due()) ? c : first;
                            }
                        }
                    }
                }
            }
            return first;
        }

        /** Whether someone at a spot, walking so many metres a second, is about to cross into this room. */
        private Coming crossing(double x, double z, double vx, double vz, Instant now) {
            double[] at = {x, z};
            if (FloorPlan.room(at) == room) {
                return null;
            }
            FloorPlan.Room from = FloorPlan.room(at), last = from;
            for (long ms = 100; ms <= AHEAD; ms += 100) {
                double dx = vx * ms / 1000, dz = vz * ms / 1000;
                if (Math.hypot(dx, dz) > AHEAD_WITHIN) {
                    return null;
                }
                double[] then = {x + dx, z + dz};
                FloorPlan.Room r = FloorPlan.room(then);
                if (r == FloorPlan.Room.BEDROOM != (last == FloorPlan.Room.BEDROOM) && r != FloorPlan.Room.NONE && last != FloorPlan.Room.NONE) {
                    // Straight from the bedroom into another area without its doorway between: through the wall.
                    return null;
                }
                // Its own floor: the living room's end the kitchen shares is on the way to every other room as well.
                if (r == room) {
                    return new Coming(from, now.plusMillis(ms));
                }
                last = r;
            }
            return null;
        }

        /**
         * Whether whoever just came into the bedroom was seen outside it or at its door, on their way in: by the tracker that
         * has them now, or by all of them taken together a moment ago ({@link #THROUGH_FOR}).
         */
        private boolean fromOutside(Eye own, Instant now) {
            if (throughAt != null && Duration.between(throughAt, now).toMillis() < THROUGH_FOR) {
                return true;
            }
            for (Eye e : eyes.values()) {
                for (Eye.Slot s : e.slots) {
                    if (e.usable && s.moving(now) && FloorPlan.near(room, s.spot) && !FloorPlan.atBed(s.spot)
                            && (outside.contains(key(e, s)) || !FloorPlan.clearlyCounts(room, s.from) || FloorPlan.toDoor(s.from) < DOOR_STEP)) {
                        return true;
                    }
                }
            }
            return false;
        }

        /** The sensor in this room; null with none. */
        Eye own() {
            Integer n = sources.in(room);
            return n == null ? null : eyes.get(n);
        }

        /** Whether another sensor holds someone still walking about clearly inside this room. */
        private boolean seenByAnother(Eye own, Instant now) {
            for (Eye e : eyes.values()) {
                if (e != own && e.usable) {
                    for (Eye.Slot s : e.slots) {
                        if (s.moving(now) && FloorPlan.clearlyCounts(room, s.spot)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        /**
         * Whether another sensor has someone moving in its own room, clearly out of this one. Only its own: from further
         * off a sensor puts people on the wrong side of a wall.
         */
        private boolean seenElsewhere(Eye own, Instant now) {
            for (Zone z : zones) {
                Eye e = z == this ? null : z.own();
                if (e != null && e != own && e.usable) {
                    for (Eye.Slot s : e.slots) {
                        if (s.moving(now) && FloorPlan.clearlyIn(s.spot) == z.room && FloorPlan.gone(room, s.spot)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        /** What the sensors say of this room now. */
        private Seen see(Eye own, Instant now) {
            if (own != null && own.usable) {
                boolean near = false, gone = false;
                Eye.Slot in = null;
                for (Eye.Slot s : own.slots) {
                    if (!s.held || s.stray(now)) {
                        continue;
                    }
                    if (FloorPlan.counts(room, s.spot)) {
                        in = s;
                    } else if (FloorPlan.near(room, s.spot)) {
                        // Just off its floor and standing dead still: an echo, such as off a wall, that speaks for nobody.
                        near |= s.movedAt == null || Duration.between(s.movedAt, now).toSeconds() < ECHO_AFTER;
                    } else if (FloorPlan.gone(room, s.spot)) {
                        gone = true;
                    }
                }
                if (in != null) {
                    lastSpot = in.spot;
                    lastLively = in.lively != null ? in.lively : lastLively;
                    lastShared = room == FloorPlan.Room.KITCHEN && FloorPlan.room(in.spot) == FloorPlan.Room.LIVING_ROOM;
                    if (othersAwayFrom(in.spot, now)) {
                        companyAt = now;
                    }
                    return Seen.HERE;
                }
                if (seenByAnother(own, now) || walkedInto(own, now)) {
                    return Seen.HERE;
                }
                // With every slot taken, nobody in this room may be someone the tracker has no slot for.
                if (near || own.full()) {
                    return Seen.MAYBE;
                }
                if (closed() && lastSpot != null && FloorPlan.toDoor(lastSpot) > DOOR_LEFT) {
                    // Nobody leaves the bedroom but by its door: they are lying down, or the tracker lost them.
                    return Seen.NOBODY;
                }
                if (room != FloorPlan.Room.LIVING_ROOM && atDoor()) {
                    return Seen.MAYBE;
                }
                boolean company = companyAt != null && leftAt != null
                        && Duration.between(companyAt, leftAt).toMillis() < COMPANY * 1000L;
                return gone || seenElsewhere(own, now) || followedOut() ? company && who == Who.LOST ? Seen.NOBODY : Seen.AWAY : Seen.NOBODY;
            }
            boolean anyone = false, someone = false, full = false, here = false, away = false;
            for (Eye e : eyes.values()) {
                if (!e.usable) {
                    continue;
                }
                someone |= e.someone;
                full |= e.full();
                for (Eye.Slot s : e.slots) {
                    if (s.held) {
                        anyone = true;
                        if (own == null ? FloorPlan.counts(room, s.spot) : FloorPlan.clearlyCounts(room, s.spot)) {
                            here = true;
                            lastShared = room == FloorPlan.Room.KITCHEN && FloorPlan.room(s.spot) == FloorPlan.Room.LIVING_ROOM;
                        }
                        away |= FloorPlan.clearlyAway(room, s.spot);
                    }
                }
            }
            if (here) {
                return Seen.HERE;
            }
            if (own != null) {
                // Its own sensor is not answering: only seeing them somewhere else says they left.
                return away && seenElsewhere(own, now) ? Seen.AWAY : Seen.MAYBE;
            }
            // Presence without a place (the range radar alone), or a position in no room (a doorway, beyond a wall), says
            // nothing about which room, so it keeps the room as it is.
            return full ? Seen.MAYBE : away ? Seen.AWAY : anyone || someone ? Seen.MAYBE : Seen.NOBODY;
        }

        /**
         * Whether all the sensors taken together have someone walking here, sooner than any two of them agree on it. Not at
         * the living room's end the kitchen shares: where they are heading from there only the room's own sensor tells, as
         * the pace of several sensors' positions averaged jumps about.
         *
         * <p>Into the bedroom only whoever was followed in through its door, and is a step inside: its own tracker now and
         * then misses somebody for half a minute, while two others follow them in, or one does and its own range radar feels them.
         */
        private boolean walkedInto(Eye own, Instant now) {
            if (closed()) {
                return persons.stream().anyMatch(p -> through.contains(p.id()) && p.moving() && (p.sure() || felt(own, now))
                        && FloorPlan.clearlyIn(new double[] {p.x(), p.z()}) == room);
            }
            return persons.stream().anyMatch(p -> p.room() == room && p.moving() && p.sure()
                    && (room == FloorPlan.Room.KITCHEN || !passing(new double[] {p.x(), p.z()}, 0, 0)));
        }

        /**
         * Whether whoever was in it has been followed into another room, and nobody else is known in it: they left, whatever the
         * room's own sensor still feels. Not for the bedroom, which has its door and people lying still to go by.
         */
        private boolean followedOut() {
            return !closed() && persons.stream().anyMatch(p -> mine.contains(p.id()) && p.moving() && p.sure() && FloorPlan.clearlyAway(room, new double[] {p.x(), p.z()}))
                    && persons.stream().noneMatch(p -> FloorPlan.near(room, new double[] {p.x(), p.z()}));
        }

        /**
         * Whether all the sensors taken together have someone in the room or the bedroom's doorway still. One sensor alone puts
         * somebody standing there on either side of the wall, up to a metre and a half off, so its word is no leaving.
         */
        private boolean atDoor() {
            return persons.stream().anyMatch(p -> p.sure() && FloorPlan.near(room, new double[] {p.x(), p.z()}));
        }

        /** Notes who comes into the bedroom through its door: seen well outside it before, and first seen in it beside the door. */
        private void follow(Instant now) {
            for (People.Person p : persons) {
                double[] spot = {p.x(), p.z()};
                if (FloorPlan.gone(room, spot)) {
                    beyond.add(p.id());
                    through.remove(p.id());
                } else if (p.room() == room && beyond.remove(p.id()) && FloorPlan.toDoor(spot) < DOOR_LEFT) {
                    through.add(p.id());
                }
                if (through.contains(p.id()) && FloorPlan.toDoor(spot) < DOOR_LEFT) {
                    throughAt = now;
                }
            }
            Set<Integer> here = persons.stream().map(People.Person::id).collect(Collectors.toSet());
            beyond.retainAll(here);
            through.retainAll(here);
        }

        /** Whether any sensor sees someone else moving, too far from {@code spot} to be the same person and out of this room. */
        private boolean othersAwayFrom(double[] spot, Instant now) {
            for (Eye e : eyes.values()) {
                for (Eye.Slot s : e.slots) {
                    if (e.usable && s.moving(now) && Math.hypot(s.spot[0] - spot[0], s.spot[1] - spot[1]) > TWO_APART
                            && FloorPlan.gone(room, s.spot)) {
                        return true;
                    }
                }
            }
            return false;
        }

        /** Whether someone is coming in, as the class says; without a sign of a body it is only noted. */
        private boolean arriving(Eye own, Instant now) {
            boolean body = false, coming = false, home = false;
            boolean judged = own != null && own.usable;
            Eye.Slot mine = null;
            if (judged) {
                for (Eye.Slot s : own.slots) {
                    if (!s.held || waived.contains(key(own, s)) || !FloorPlan.enters(room, s.spot)) {
                        continue;
                    }
                    if (passing(s, now)) {
                        if (room == FloorPlan.Room.KITCHEN && mine == null) {
                            // Under its lights already: another sensor that has them on its own floor is enough.
                            mine = s;
                        }
                        continue;
                    }
                    if (s.moving(now) && FloorPlan.atFrontDoor(s.from) && FloorPlan.atFrontDoor(s.spot)) {
                        // Just in at the front door. The range radar takes up to two seconds to feel them there, and
                        // the place says it already: only a person is first seen at that door. Asked first, as whoever
                        // left by that door comes back near where they were lost as well.
                        coming = body = home = true;
                    } else if (back(s, now)) {
                        coming = body = true;
                    } else if (comesIn(own, s, now)) {
                        coming = true;
                        body |= own.body(now);
                    }
                    if (mine == null || s.moving(now)) {
                        mine = s;
                    }
                }
            }
            for (Eye e : eyes.values()) {
                if (e == own || !e.usable || judged && mine == null) {
                    continue;
                }
                for (Eye.Slot s : e.slots) {
                    if (!s.held || waived.contains(key(e, s)) || passing(s, now)) {
                        continue;
                    }
                    if (judged ? FloorPlan.enters(room, s.spot) && (s.moving(now) || mine.moving(now))
                            : FloorPlan.clearlyCounts(room, s.spot) && (own == null || s.moving(now))) {
                        coming = true;
                        body |= e.body(now) || judged && own.body(now);
                    }
                }
            }
            if (!coming && (walkedInto(own, now) || inFront(now) || stopped(now))) {
                coming = true;
                body = eyes.values().stream().anyMatch(e -> e.usable && e.body(now));
            }
            body &= home || !madeUp(now) || closed() && felt(own, now) && walkedInto(own, now);
            if (coming && !body) {
                // Something crept in with no sign of a person, such as a robot vacuum. Wait for one.
                if (!doubted) {
                    log.info("Something is in the {} but gives no sign of a person; not switching on", name.toLowerCase());
                }
                doubted = true;
                return false;
            }
            doubted = false;
            return coming;
        }

        /**
         * Whether someone has been in front of the bathroom for a moment ({@link #FRONT_FOR}). Its door opens on the kitchen, and
         * whoever comes out and stops there is neither walking nor a step inside, which is what any other arrival takes.
         */
        private boolean inFront(Instant now) {
            if (room != FloorPlan.Room.KITCHEN) {
                return false;
            }
            Map<Integer, Instant> before = Map.copyOf(front);
            front.clear();
            for (People.Person p : persons) {
                if (p.sure() && !p.held() && FloorPlan.atBathroom(new double[] {p.x(), p.z()})) {
                    front.put(p.id(), before.getOrDefault(p.id(), now));
                }
            }
            return front.values().stream().anyMatch(t -> !now.isBefore(t.plusMillis(FRONT_FOR)));
        }

        /**
         * Whether someone has stopped at the end of the living room the kitchen shares ({@link #STOPPED_FOR}), at the dining
         * table say: under the kitchen's lights, and not on their way elsewhere.
         */
        private boolean stopped(Instant now) {
            if (room != FloorPlan.Room.KITCHEN) {
                return false;
            }
            Map<Integer, Stop> before = Map.copyOf(stops);
            stops.clear();
            for (People.Person p : persons) {
                double[] spot = {p.x(), p.z()};
                if (!p.sure() || p.held() || !FloorPlan.atSharedEnd(spot) || !FloorPlan.enters(room, spot)) {
                    continue;
                }
                Stop was = before.get(p.id());
                if (p.moving() && (was == null || Math.hypot(spot[0] - was.x(), spot[1] - was.z()) >= SPOT)) {
                    was = new Stop(now, spot[0], spot[1]);
                }
                // Never seen to walk there: an echo says no more than that.
                if (was != null) {
                    stops.put(p.id(), was);
                }
            }
            return stops.values().stream().anyMatch(t -> !now.isBefore(t.since().plusMillis(STOPPED_FOR)));
        }

        /** Whether the room's own sensor shows a sign of a person, wherever that is. */
        private boolean felt(Eye own, Instant now) {
            return own != null && own.usable && own.body(now);
        }

        /** Whether only one tracker holds anyone at all, and the range radar beside it feels nothing: it makes them up. */
        private boolean madeUp(Instant now) {
            List<Eye> holding = eyes.values().stream().filter(e -> e.usable && e.held() > 0).toList();
            return holding.size() == 1 && !holding.getFirst().stirred(now);
        }

        /** Whether the room's own sensor alone has someone coming in, in slot {@code s}, seen past the room's line. */
        private boolean comesIn(Eye own, Eye.Slot s, Instant now) {
            if (!s.moving(now) || FloorPlan.clearlyCounts(room, s.from) && s.come() < Eye.COME) {
                return false;
            }
            // A step inside the room itself, only a sighting as near as two sensors ever differ on one person counts
            // against it; nearer the line, or in the end the kitchen shares, one twice as far does.
            boolean clear = FloorPlan.clearlyIn(s.spot) == room;
            return (clear || FloorPlan.clearlyCounts(room, s.spot) || s.walking(now))
                    && !seenOutside(own, s.spot, clear ? ONE_PERSON : TWO_APART, now);
        }

        /** Whether another sensor has someone {@code within} metres of {@code spot}, moving, but out of this room. */
        private boolean seenOutside(Eye own, double[] spot, double within, Instant now) {
            for (Eye e : eyes.values()) {
                for (Eye.Slot s : e.slots) {
                    if (e != own && e.usable && s.moving(now) && !FloorPlan.enters(room, s.spot)
                            && Math.hypot(s.spot[0] - spot[0], s.spot[1] - spot[1]) < within) {
                        return true;
                    }
                }
            }
            return false;
        }

        private int key(Eye e, Eye.Slot s) {
            return e.number * 10 + s.n;
        }

        /** Forgets a waived slot once it is lost or out of the room. */
        private void unwaive() {
            if (waived.isEmpty()) {
                return;
            }
            for (Eye e : eyes.values()) {
                for (Eye.Slot s : e.slots) {
                    if (!s.held || !FloorPlan.enters(room, s.spot)) {
                        waived.remove(key(e, s));
                    }
                }
            }
        }

        /** Whether what this room goes by does not answer: its own sensor, or with none any at all. */
        private boolean deaf(Eye own) {
            return own != null ? !own.usable : !anyUsable();
        }

        /** Whether no working sensor has any view of it, through a wall included. */
        private boolean blind(Eye own) {
            if (!deaf(own)) {
                return false;
            }
            for (Eye e : eyes.values()) {
                if (e.usable && e.views(room)) {
                    return false;
                }
            }
            return true;
        }

        /** Whether the first few seconds since the room's sensor was heard still run: its readings only set where people are. */
        boolean settling(Instant now) {
            return heardSince != null && now.isBefore(heardSince.plusSeconds(settle));
        }

        /** Looks at the room again: after any sensor said something, or as time went by. Lock held. */
        void look(Instant now) {
            Eye own = own();
            boolean was = quiet;
            quiet = deaf(own);
            if (quiet && !was) {
                known = persons.stream().map(People.Person::id).collect(Collectors.toSet());
            }
            if (quiet && (own == null || who == null && heardSince == null && !anyUsable())) {
                return;
            }
            if (heardSince == null) {
                heardSince = now;
            }
            if (seenElsewhere(own, now)) {
                elsewhereAt = now;
            }
            if (closed() && people.stream().anyMatch(p -> p.room() == room)) {
                heldAt = now;
            }
            if (closed()) {
                follow(now);
            }
            Who before = who;
            double[] at = lastSpot;
            step(own, now);
            mine.retainAll(persons.stream().map(People.Person::id).collect(Collectors.toSet()));
            persons.stream().filter(p -> p.sure() && FloorPlan.counts(room, new double[] {p.x(), p.z()})).forEach(p -> mine.add(p.id()));
            if (closed()) {
                // Two seen at once for a while, or one walking in on another who was not seen at that moment. Not two at the
                // door: one person standing in it is often taken for two.
                boolean both = two(persons.stream().filter(p -> p.room() == room).toList(), own != null && own.usable ? sources.in(room) : null)
                        && people.stream().anyMatch(p -> p.room() == room && FloorPlan.toDoor(new double[] {p.x(), p.z()}) > DOOR_LEFT);
                twoSince = !both ? null : twoSince == null ? now : twoSince;
                several |= both && Duration.between(twoSince, now).toMillis() >= TWO_FOR
                        || before == Who.LOST && who == Who.IN && at != null && FloorPlan.toDoor(at) > DOOR_LEFT && lastSpot != at
                                && FloorPlan.toDoor(lastSpot) < DOOR_LEFT && fromOutside(own, now);
                rises(now);
            }
            if (was && !quiet && who != Who.IN) {
                // Heard again after going quiet: someone sitting still in it takes a while to show. Not in a room that was
                // empty, when the other sensors have everyone there was somewhere else.
                open |= who == Who.OUT && !allElsewhere();
                sureAt = now.plusSeconds(hold());
            }
            fade(own, now);
            hint(own, now);
            if (who == Who.OUT && !open && felt != null && !now.isBefore(felt.plusSeconds(EMPTY_FOR))) {
                several = false;
            }
        }

        /** Whether everyone known of when the sensor went quiet is seen this moment, and nobody at all is in this room. */
        private boolean allElsewhere() {
            return !known.isEmpty() && persons.stream().noneMatch(p -> p.held() || p.room() == room)
                    && persons.stream().map(People.Person::id).collect(Collectors.toSet()).containsAll(known);
        }

        /**
         * Notes who lies in the room, and whether one of them got up: they walk, and the sensor that should see them best does, or
         * two of them have had them beside the bed for a moment. Somebody else walking about in it, come in since, did not get up.
         */
        private void rises(Instant now) {
            Set<Integer> here = persons.stream().map(People.Person::id).collect(Collectors.toSet());
            for (People.Person p : persons) {
                if (p.room() != room) {
                    if (p.room() != FloorPlan.Room.NONE && p.moving()) {
                        lying.remove(p.id());
                        beside.remove(p.id());
                    }
                    continue;
                }
                if (!listed.contains(p.id()) && FloorPlan.toDoor(new double[] {p.x(), p.z()}) > DOOR_LEFT) {
                    // Someone new well inside, and someone who lay there is listed no more: that is them, seen again.
                    lying.keySet().stream().filter(id -> !here.contains(id)).min(Comparator.comparing(lying::get))
                            .ifPresent(id -> lying.put(p.id(), lying.remove(id)));
                }
                if (p.posture() == People.Posture.LYING) {
                    Instant before = beside.remove(p.id());
                    lying.putIfAbsent(p.id(), before != null ? before : now);
                } else if (isUp(p) && who == Who.IN && (lying.containsKey(p.id()) || walks(p) && beside.containsKey(p.id()))) {
                    lain = lying.containsKey(p.id()) ? lying.remove(p.id()) : beside.remove(p.id());
                    if (!walks(p)) {
                        beside.put(p.id(), lain);
                    }
                    rose++;
                }
            }
            beside.keySet().retainAll(here);
            listed = here;
            for (People.Person p : persons) {
                if (p.room() != room || lying.containsKey(p.id())) {
                    up.remove(p.id());
                } else if (isUp(p)) {
                    up.add(p.id());
                }
            }
            up.retainAll(here);
            abed = lying.isEmpty() || !up.isEmpty() || who == Who.OUT ? null : abed == null ? now : abed;
        }

        /** Whether someone is on their feet: walking, or clearly out of bed beside it. */
        private boolean isUp(People.Person p) {
            return p.posture() == People.Posture.STANDING && (walks(p) || p.up());
        }

        private boolean walks(People.Person p) {
            return p.moving() && p.sure();
        }

        private void step(Eye own, Instant now) {
            Seen saw = see(own, now);
            if (saw == Seen.AWAY) {
                lastHere = false;
            } else if (saw == Seen.HERE && (who == null || who == Who.IN || settling(now))) {
                lastHere = true;
            }
            if (who == null || settling(now)) {
                // The first readings are the starting point, not news: nobody came in for them.
                Who next = saw == Seen.HERE || saw == Seen.NOBODY && own != null && own.usable && own.someone && own.held() == 0
                        || saw == Seen.MAYBE && own == null && nobodyHeld() ? Who.IN : Who.OUT;
                if (who != next) {
                    who = next;
                    cameAt = null;
                    brief = false;
                    since = leftAt = now;
                    open = who == Who.OUT;
                    sureAt = own != null ? now.plusSeconds(hold()) : now;
                }
                return;
            }
            unwaive();
            switch (who) {
                case IN -> {
                    vouched |= cameAt != null && vouches(own, true);
                    if (saw == Seen.AWAY || saw == Seen.NOBODY) {
                        brief = cameAt != null && Duration.between(cameAt, now).toMillis() < BRIEF * 1000L;
                        // Lost with a sensor of its own watching, they may only be keeping still.
                        who = saw == Seen.NOBODY && own != null ? Who.LOST : Who.OUT;
                        since = leftAt = now;
                        sureAt = saw == Seen.NOBODY ? now.plusSeconds(LOST_WAIT) : now;
                        open = saw == Seen.NOBODY && own == null;
                        gone = saw == Seen.AWAY;
                    }
                }
                case LOST -> {
                    if (saw == Seen.HERE) {
                        who = Who.IN;
                        since = now;
                        brief = false;
                    } else if (saw == Seen.AWAY) {
                        who = Who.OUT;
                        gone = true;
                    }
                }
                default -> {
                    if (arriving(own, now)) {
                        who = Who.IN;
                        lostSpot = null;
                        since = cameAt = now;
                        brief = vouched = false;
                        lastHere = true;
                        open = false;
                        if (!closed() || fromOutside(own, now)) {
                            // It was empty: whoever once lay in it is long gone.
                            lying.clear();
                            beside.clear();
                            came++;
                        }
                    }
                }
            }
        }

        /** Takes the room to be empty once nobody was seen in it for long enough and nobody is felt still in it either. */
        private void fade(Eye own, Instant now) {
            if (who != Who.LOST && !(who == Who.OUT && open) || own != null && !own.usable || full(own)) {
                return;
            }
            if (!now.isBefore(until(now))) {
                if (who == Who.LOST && (shutIn(now) || stayed(now))) {
                    sureAt = now.plusSeconds(hold());
                    return;
                }
                Instant still = stillFelt(now);
                if (still != null && still.isAfter(since)) {
                    since = still;
                }
                gone = who != Who.LOST && !lastHere;
                lostSpot = who == Who.LOST ? lastSpot : null;
                who = Who.OUT;
                open = false;
            }
        }

        /**
         * Whether whoever is lost in the bedroom must still be in it, felt or not: last seen well away from its only door,
         * and nobody has been seen walking about anywhere else since.
         */
        private boolean shutIn(Instant now) {
            return closed() && lastSpot != null && FloorPlan.toDoor(lastSpot) > DOOR_LEFT && (elsewhereAt == null || elsewhereAt.isBefore(leftAt))
                    && Duration.between(leftAt, now).toSeconds() < STILL_ALONE_MAX;
        }

        /**
         * Whether whoever is lost in a room with open sides must still be in it, felt or not: nobody leaves without walking,
         * and a tracker sees whoever walks. So they were seen for longer than a target a tracker makes up lasts, last
         * away from every way out of the sensors' sight, and nobody has been seen walking about anywhere else since.
         */
        private boolean stayed(Instant now) {
            return !closed() && lastSpot != null && !hardlySeen() && FloorPlan.keptIn(lastLively != null ? lastLively : lastSpot) && (elsewhereAt == null || !elsewhereAt.isAfter(leftAt))
                    && Duration.between(leftAt, now).toSeconds() < STAYS_MAX;
        }

        /**
         * Whether whoever was lost here may be a target one tracker made up: lost again within {@link #BRIEF} of coming in,
         * and nothing but that tracker has spoken for them, then or since. Someone two trackers followed in, or the range
         * radar felt, is a person however soon they were lost: standing still at the kitchen counter they are lost at once.
         */
        private boolean hardlySeen() {
            if (!brief) {
                return false;
            }
            vouched |= vouches(own(), false);
            return !vouched;
        }

        /**
         * Whether what the room's own tracker holds in a slot is whoever was lost here, back in its sight: near where they
         * were last seen when the room gave them up, and nobody was seen leaving or walking elsewhere since. No arrival to
         * wait and see about. Moving, that is; where they cannot have left unseen, the first sight of them will do.
         */
        private boolean back(Eye.Slot s, Instant now) {
            if (lostSpot != null && elsewhereAt != null && elsewhereAt.isAfter(leftAt)) {
                lostSpot = null;
            }
            return lostSpot != null && (s.moving(now) || FloorPlan.keptIn(lostSpot))
                    && Math.hypot(s.spot[0] - lostSpot[0], s.spot[1] - lostSpot[1]) <= BACK;
        }

        /**
         * Whether someone at a spot is only passing the living room's end the kitchen shares, which the bedroom's door opens
         * on, rather than going on into this room, the living room or the kitchen: at the pace they have ({@code vx} to the right,
         * {@code vz} away from the window wall, in m/s) they are not on the room's own floor within {@link #AHEAD} either.
         */
        private boolean passing(double[] spot, double vx, double vz) {
            if (closed() || !FloorPlan.planned()) {
                return false;
            }
            // Only from where the kitchen takes whoever comes in there: a step past the line the shared end begins at.
            if (room == FloorPlan.Room.KITCHEN ? FloorPlan.room(spot) == room : spot[1] < FloorPlan.sharedFrom()) {
                return false;
            }
            double[] then = {spot[0] + vx * AHEAD / 1000, spot[1] + vz * AHEAD / 1000};
            return room == FloorPlan.Room.LIVING_ROOM && then[1] >= FloorPlan.sharedFrom() || FloorPlan.room(then) != room;
        }

        private boolean passing(Eye.Slot s, Instant now) {
            double[] v = s.walking(now) ? s.pace() : new double[2];
            return passing(s.spot, v[0], v[1]);
        }

        /** Before when it is not taken to be empty, with nobody seen in it. */
        private Instant until(Instant now) {
            Instant still = stillFelt(now), until = still != null && still.plusSeconds(hold()).isAfter(sureAt) ? still.plusSeconds(hold()) : sureAt;
            return lastHere && heldAt != null && heldAt.plusSeconds(HELD_FOR).isAfter(until) ? heldAt.plusSeconds(HELD_FOR) : until;
        }

        /**
         * When a range radar last felt whoever was last here still; null for never, or when no tracker has seen anyone
         * for too long to believe it.
         */
        private Instant stillFelt(Instant now) {
            Instant at = lastHere ? stillAt() : null;
            if (at == null) {
                return null;
            }
            if (!closed() && hardlySeen()) {
                // A faint echo is not them until something else speaks for them.
                return null;
            }
            Eye own = own() == null ? eyes.get(living) : own();
            Instant tracked = own == null || own.trackedAt == null ? startedAt : own.trackedAt;
            if (Duration.between(tracked, now).toSeconds() >= STILL_ALONE_MAX) {
                if (now.isBefore(at.plusSeconds(1))) {
                    log.debug("The {}'s radar still sees something still, but its tracker has seen nobody for {} s: not trusting it",
                            name, STILL_ALONE_MAX);
                }
                return null;
            }
            return at;
        }

        /** Whether they were felt still within the hold. */
        private boolean felt(Instant now) {
            Instant at = stillFelt(now);
            return at != null && now.isBefore(at.plusSeconds(hold()));
        }

        private boolean nobodyHeld() {
            for (Eye e : eyes.values()) {
                if (e.usable && e.held() > 0) {
                    return false;
                }
            }
            return true;
        }

        /** Whether the tracker this room goes by holds all the people it can. */
        private boolean full(Eye own) {
            if (own != null) {
                return own.usable && own.full();
            }
            for (Eye e : eyes.values()) {
                if (e.usable && e.full()) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Whether anything but one tracker speaks for whoever came in: since then a range radar that reaches them said
         * someone is there, or the room's own felt someone still for certain, or ({@code seen}, while they are in
         * sight) another sensor's tracker has them too.
         */
        private boolean vouches(Eye own, boolean seen) {
            Eye shared = lastShared ? eyes.get(living) : null;
            for (Eye e : eyes.values()) {
                if (!e.usable) {
                    continue;
                }
                if ((e == own || e == shared) && (e.rangeAt != null && !e.rangeAt.isBefore(cameAt)
                        || e == own && e.stillAt != null && !e.stillAt.isBefore(cameAt))) {
                    return true;
                }
                for (Eye.Slot s : e.slots) {
                    if (seen && e != own && lastSpot != null && s.held
                            && Math.hypot(s.spot[0] - lastSpot[0], s.spot[1] - lastSpot[1]) < AGREE) {
                        return true;
                    }
                }
            }
            return false;
        }

        /** When someone still was last felt where this room's people sit; null for never. */
        private Instant stillAt() {
            Eye own = own();
            Instant at = own == null || !own.usable ? null : room == FloorPlan.Room.LIVING_ROOM ? own.faintAt : own.stillAt;
            if (lastShared) {
                // At the living room's end the kitchen shares: the living room's sensor feels them there.
                Eye e = eyes.get(living);
                if (e != null && e.usable && e.faintAt != null && (at == null || e.faintAt.isAfter(at))) {
                    at = e.faintAt;
                }
            }
            return at;
        }

        /** A person says whether they are in this room: taken as read. Lock held. */
        void told(boolean here, boolean shared, Instant now) {
            lastHere = here;
            lastShared = shared;
            companyAt = null;
            cameAt = null;
            brief = false;
            waived.clear();
            beyond.clear();
            through.clear();
            throughAt = null;
            front.clear();
            stops.clear();
            if (!here) {
                for (Eye e : eyes.values()) {
                    for (Eye.Slot s : e.slots) {
                        if (s.held && FloorPlan.enters(room, s.spot)) {
                            waived.add(key(e, s));
                        }
                    }
                }
            }
            if (who == null || who == Who.IN != here) {
                since = now;
            }
            who = here ? Who.IN : Who.OUT;
            open = false;
            gone = !here;
            several &= here;
            twoSince = null;
            leftAt = sureAt = now;
        }

        /** Goes on from what another one knew of this room. */
        void goOnFrom(Zone o) {
            who = o.who;
            since = o.since;
            heardSince = o.heardSince;
            leftAt = o.leftAt;
            came = o.came;
            sureAt = o.sureAt;
            open = o.open;
            gone = o.gone;
            lastHere = o.lastHere;
            lastShared = o.lastShared;
            companyAt = o.companyAt;
            doubted = o.doubted;
            quiet = o.quiet;
            known = o.known;
            replace(waived, o.waived);
            felt = o.felt;
            replace(outside, o.outside);
            replace(beyond, o.beyond);
            replace(through, o.through);
            throughAt = o.throughAt;
            front.clear();
            front.putAll(o.front);
            stops.clear();
            stops.putAll(o.stops);
            lastSpot = o.lastSpot;
            lastLively = o.lastLively;
            replace(mine, o.mine);
            lostSpot = o.lostSpot;
            cameAt = o.cameAt;
            brief = o.brief;
            vouched = o.vouched;
            heldAt = o.heldAt;
            elsewhereAt = o.elsewhereAt;
            lying.clear();
            lying.putAll(o.lying);
            beside.clear();
            beside.putAll(o.beside);
            listed = o.listed;
            rose = o.rose;
            lain = o.lain;
            replace(up, o.up);
            abed = o.abed;
            several = o.several;
            twoSince = o.twoSince;
        }

        private static void replace(Set<Integer> mine, Set<Integer> theirs) {
            mine.clear();
            mine.addAll(theirs);
        }

        /** The room as it is taken to be now. */
        InRoom taken(Instant now) {
            Eye own = own();
            if (who == null) {
                return new InRoom(Is.UNKNOWN, false, null, null, Why.BLIND, came, false, felt, null, rose, lain, abed);
            }
            if (who == Who.IN && !blind(own)) {
                return new InRoom(Is.SOMEONE, true, since, null, null, came, false, felt, null, rose, lain, abed);
            }
            boolean ownDeaf = own != null && !own.usable;
            if (blind(own) || ownDeaf && (who == Who.LOST || lastHere)) {
                return new InRoom(Is.UNKNOWN, who == Who.IN, since, null, Why.BLIND, came, false, felt, null, rose, lain, abed);
            }
            if (who == Who.OUT && full(own)) {
                return new InRoom(Is.UNKNOWN, false, since, null, Why.CROWDED, came, gone && !(closed() && several), felt, coming(now), rose, lain, abed);
            }
            if (who == Who.LOST || open) {
                return new InRoom(who == Who.LOST ? Is.SOMEONE : Is.UNKNOWN, false, since, until(now), felt(now) ? Why.STILL : null, came, false, felt, null, rose, lain, abed);
            }
            return new InRoom(Is.NOBODY, false, since, null, null, came, gone && !(closed() && several), felt, coming(now), rose, lain, abed);
        }
    }

    @Autowired
    public Presence(MoreSensors more, Placements placements, People people) {
        this(all(more, placements), people, Clock.systemUTC());
        // Until {@link StillThere} has gone through the recordings.
        waits();
    }

    /** A home with one sensor, in the living room. */
    public Presence(Sensors sensors, Placements placements) {
        this(sensors, placements::current, Clock.systemUTC());
    }

    Presence(Sensors sensors, Supplier<Placement> placement, Clock clock) {
        this(one(sensors, placement), null, clock);
    }

    Presence(Eyes sources, People people, Clock clock) {
        this.sources = sources;
        this.merged = people != null ? people : new People(sources::numbers, sources::reading, sources::placement);
        this.clock = clock;
        this.startedAt = clock.instant();
        this.living = sources.in(FloorPlan.Room.LIVING_ROOM);
        this.now = snapshot(startedAt);
        sources.watch(this::heard);
    }

    private static Eyes all(MoreSensors more, Placements placements) {
        return new Eyes() {
            @Override
            public List<Integer> numbers() {
                return more.numbers();
            }

            @Override
            public Reading reading(int number) {
                return more.reading(number);
            }

            @Override
            public Placement placement(int number) {
                return number == more.followed() ? placements.current() : placements.others().get(number);
            }

            @Override
            public Integer in(FloorPlan.Room room) {
                return more.in(room);
            }

            @Override
            public void watch(IntConsumer onReading) {
                more.watchEach(onReading);
            }
        };
    }

    private static Eyes one(Sensors sensors, Supplier<Placement> placement) {
        return new Eyes() {
            @Override
            public List<Integer> numbers() {
                return List.of(1);
            }

            @Override
            public Reading reading(int number) {
                return sensors.reading();
            }

            @Override
            public Placement placement(int number) {
                return placement.get();
            }

            @Override
            public Integer in(FloorPlan.Room room) {
                return room == FloorPlan.Room.LIVING_ROOM ? 1 : null;
            }

            @Override
            public void watch(IntConsumer onReading) {
                sensors.watch(() -> onReading.accept(1));
            }
        };
    }

    /** Called after each reading, from whichever thread brought it, with nothing held: ask {@link #now} for what it made of it. */
    public void listen(Runnable onReading) {
        listeners.add(onReading);
    }

    /** Where everyone is, as of the last reading. */
    public Snapshot now() {
        return now;
    }

    /**
     * Whether two of these are two people: one sensor sees both, or one of them rests while the other is about. Two that
     * different sensors see are often one, put over a metre apart: someone lying on the bed above all. And only the room's own
     * sensor ({@code own}) will do while it answers: through a wall, a tracker keeps an echo beside whoever it follows for
     * seconds on end. Null for any sensor.
     */
    static boolean two(List<People.Person> here, Integer own) {
        return here.stream().anyMatch(a -> here.stream().anyMatch(b -> a.id() != b.id()
                && (a.held() != b.held() || a.sensors().stream().anyMatch(n -> (own == null || own.equals(n)) && b.sensors().contains(n)))));
    }

    /** Where everyone is as of this moment: with no new reading, someone lost for long enough is gone. */
    public synchronized Snapshot look() {
        if (waiting) {
            return now;
        }
        Instant at = clock.instant();
        zones.forEach(z -> z.look(at));
        return now = snapshot(at);
    }

    /** Whether anything may go by {@link #now} yet: not while it is still being worked out where everyone was before a restart. */
    public boolean known() {
        return known;
    }

    /** Leaves the readings alone until {@link #goesOn}: where everyone was before a restart is being worked out. */
    synchronized void waits() {
        waiting = true;
        known = false;
        restart();
    }

    /**
     * Goes on from what another one of these made of the recordings. First everyone hears how the home was when the restart was over
     * ({@code then}), so whoever came in since is an arrival, as if there had been no restart.
     */
    void goOnFrom(Presence past, Snapshot then) {
        synchronized (this) {
            merged.goOnFrom(past.merged);
            eyes.clear();
            eyes.putAll(past.eyes);
            people = past.people;
            persons = past.persons;
            for (int i = 0; i < zones.size(); i++) {
                zones.get(i).goOnFrom(past.zones.get(i));
            }
            now = then;
            known = true;
        }
        listeners.forEach(Runnable::run);
    }

    /** Only who was resting goes on from {@code past}: too long went by to say anything of the rooms. */
    synchronized void restingFrom(Presence past) {
        merged.goOnFrom(past.merged);
    }

    /** The readings count again. */
    void goesOn() {
        FloorPlan.Room said;
        synchronized (this) {
            waiting = false;
            known = true;
            said = answered;
            answered = null;
            now = snapshot(clock.instant());
            if (said != null) {
                answer(said);
            }
        }
        listeners.forEach(Runnable::run);
    }

    /** Forgets where people were: the next readings are the starting point again. */
    private void restart() {
        startedAt = clock.instant();
        for (Zone z : zones) {
            z.heardSince = null;
            z.who = null;
            z.felt = null;
            z.lying.clear();
            z.beside.clear();
            z.listed = Set.of();
            z.lastHere = true;
            z.quiet = true;
            z.known = Set.of();
            z.waived.clear();
        }
        now = snapshot(startedAt);
    }

    /**
     * A person says where they are: in one of the three areas, or none of them (another room, or out). Each room
     * is taken to be as they say; the sensors carry on from there.
     */
    public Snapshot told(FloorPlan.Room room) {
        Snapshot made;
        synchronized (this) {
            made = answer(room);
        }
        answers.forEach(l -> l.accept(room));
        return made;
    }

    /** Called after a person says where they are ({@link #told}), with what they said, and with nothing held. */
    void listenTold(Consumer<FloorPlan.Room> onAnswer) {
        answers.add(onAnswer);
    }

    private Snapshot answer(FloorPlan.Room room) {
        Instant at = clock.instant();
        if (waiting) {
            answered = room;
        }
        // Someone a sensor holds at the living room's kitchen end, saying "living room", is there: that end counts for
        // the kitchen too, so they are in both.
        boolean shared = room == FloorPlan.Room.LIVING_ROOM && eyes.values().stream()
                .anyMatch(e -> Arrays.stream(e.slots).anyMatch(s -> s.held && FloorPlan.atSharedEnd(s.spot)));
        for (Zone z : zones) {
            boolean alsoHere = shared && z.room == FloorPlan.Room.KITCHEN;
            z.told(z.room == room || alsoHere, alsoHere, at);
        }
        return now = snapshot(at);
    }

    /** What the page shows of who watches a room. */
    public synchronized Watch watch(FloorPlan.Room room) {
        return new Watch(sources.in(room), zones.stream().anyMatch(z -> z.room == room && !z.quiet));
    }

    /** Which area of the floor plan each person the followed sensor's tracker sees is in, from where it stands now. */
    public List<String> areas(Reading r) {
        if (r == null || r.tracker() == null) {
            return List.of();
        }
        return r.tracker().targets().stream().map(t -> FloorPlan.room(placement().floor(t.x(), t.y())).name()).toList();
    }

    /** Where the followed sensor stands now. */
    public Placement placement() {
        return sources.placement(living);
    }

    /**
     * Whether someone not at rest is in a room or at its edge: in its doorway, or at the end of the next room that counts for it
     * too. Someone only a sensor further off sees is there as well while the room's own range radar feels a body: that is too
     * little to take them to have come in, but nobody can say on it that they did not.
     */
    synchronized boolean at(FloorPlan.Room room) {
        Instant t = clock.instant();
        boolean felt = zones.stream().anyMatch(z -> z.room == room && z.felt(z.own(), t));
        return people.stream().anyMatch(p -> (p.sure() || felt) && !p.held() && FloorPlan.near(room, new double[] {p.x(), p.z()}));
    }

    /** A sensor said something: every room is looked at again, as each can be seen by any of them. */
    private void heard(int number) {
        Reading r = sources.reading(number);
        if (r == null || r.tracker() == null || r.range() == null) {
            return;
        }
        synchronized (this) {
            if (waiting) {
                return;
            }
            Instant at = clock.instant();
            eyes.computeIfAbsent(number, Eye::new).take(r, sources.placement(number), roomOf(number), at);
            people = everyone();
            zones.forEach(z -> z.look(at));
            now = snapshot(at);
        }
        listeners.forEach(Runnable::run);
    }

    private List<Someone> everyone() {
        persons = merged.now();
        return persons.stream().map(p -> new Someone(p.x(), p.z(), p.room(), p.moving(), p.sure(), p.held())).toList();
    }

    private Snapshot snapshot(Instant at) {
        Map<FloorPlan.Room, InRoom> rooms = new EnumMap<>(FloorPlan.Room.class);
        boolean settled = false;
        for (Zone z : zones) {
            rooms.put(z.room, z.taken(at));
            settled |= z.who != null && !z.settling(at);
        }
        return new Snapshot(at, people, java.util.Collections.unmodifiableMap(rooms), settled);
    }

    private boolean anyUsable() {
        for (Eye e : eyes.values()) {
            if (e.usable) {
                return true;
            }
        }
        return false;
    }

    private FloorPlan.Room roomOf(int number) {
        for (Zone z : zones) {
            if (Objects.equals(sources.in(z.room), number)) {
                return z.room;
            }
        }
        return null;
    }

    /**
     * True when this reading shows a person rather than something that creeps: someone moving fast enough, or a
     * strong echo on the range radar. True too while the range radar reports no gates, as then nothing says otherwise.
     */
    static boolean body(Reading r) {
        if (r.tracker() != null && r.tracker().targets().stream().anyMatch(t -> Math.abs(t.speed()) >= BODY_SPEED)) {
            return true;
        }
        List<Integer> move = r.range() == null ? null : r.range().moveGates();
        if (move == null || move.stream().allMatch(Objects::isNull)) {
            return true;
        }
        for (int i = FIRST_GATE; i < move.size(); i++) {
            Integer e = move.get(i);
            if (e != null && e >= BODY_MOVE) {
                return true;
            }
        }
        List<Integer> still = r.range().stillGates();
        for (int i = FIRST_GATE; still != null && i <= LAST_GATE && i < still.size(); i++) {
            Integer e = still.get(i);
            if (e != null && e >= BODY_STILL) {
                return true;
            }
        }
        return false;
    }
}
