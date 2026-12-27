package work.osmosis.homecontrol.reflex;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.LightLog;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.Sensors;

/**
 * Each room follows its own sensor: it switches on when someone comes in and off once it has been empty for a while.
 * A sensor's placement turns what its tracker holds into spots on the home's floor ({@link Placement#floor}), and the
 * floor plan says which area a spot is in ({@link FloorPlan}). The rule itself knows nothing of where a sensor hangs or
 * which way it faces, so moving one moves nothing here. Everything that decides lives in this app; the hub only passes
 * the sensors' words and the bulbs' commands along. What each sensor said lately is kept in an {@link Eye}.
 *
 * <p>Edge-triggered: it acts when someone comes into a room and when the room has been empty for the wait, and
 * otherwise leaves the lights alone, so a switch-off or a scene picked by hand sticks while the room is occupied.
 * It decides on the very message that brings the evidence, from whichever sensor; nothing waits for a next reading.
 *
 * <p><b>Coming in.</b> A dark room lights as soon as one of these holds, and there is a sign of a body rather than of
 * something that creeps ({@link #body}):
 * <ul>
 * <li>its own sensor has someone walking on its floor: past the line at all. Someone who only stands there, or appears
 *     out of nothing, must be a step inside ({@link FloorPlan#MARGIN}), as a position wanders a few decimetres;
 * <li>its own sensor and another both have someone in the room, one of them moving;
 * <li>its own sensor is not answering, and another has someone moving a step inside.
 * </ul>
 * A position that has not changed for a second is no arrival: a tracker leaves such echoes behind where someone
 * walked away. The radars see through inner walls, and one sensor alone puts someone on the wrong side of a line easily,
 * the further away the easier; so another room's sensor never lights a room by itself while the room's own answers.
 *
 * <p><b>Leaving.</b> A room is left when its own sensor holds someone elsewhere and nobody in it, or no longer holds
 * anyone in it while another sensor has them walking in that sensor's own room. The wait then runs, and the room goes
 * off. Someone the trackers merely lose may only be sitting still: they are taken to be in the room as long as its own
 * range radar feels someone still ({@link #STILL_HOLD}), and until then the room is not empty, so it does not light
 * itself again when they move. That radar tells distance and no direction, and feels people through walls, so it never
 * counts for someone last seen elsewhere, and never switches a room on. It stops counting once the tracker has seen
 * nobody for {@link #STILL_ALONE_MAX} seconds, so something that echoes like a person cannot keep a room lit for good.
 *
 * <p>The first readings after a start are the starting point, not an arrival, so a restart never switches the lights on
 * by itself; but a start that sees nobody in a room counts down to off like any other empty minute, so a lit, empty
 * room is never left lit. A room whose sensor goes quiet stays as it is until it is back, unless another sensor sees
 * someone come in or leave.
 *
 * <p>A room with no sensor of its own (one sensor for the home) goes by what the others see of it: someone a step
 * inside is in it, someone a step inside another area, or nobody seen at all, means it is empty.
 *
 * <p>A person's own word beats the sensors' for the moment it is given ({@link #told}): the page's four buttons
 * say which of the three areas they are in, or none, and each room is taken to be as they say, the named one on
 * and the others off at once, with no wait, since there is no doubt to wait out. The sensors carry on from there.
 *
 * <p>A tracker follows at most {@link #TRACKER_SLOTS} people, its own choice of which. While a room's sensor holds that
 * many and none of them in the room, there may be a fourth in it: the room is not taken to be empty, and a wait that
 * runs out holds it ({@link #FULL}) until a slot is free and still nobody is seen in it.
 *
 * <p>The policy (which rooms follow, and the wait before switching off) is kept in a small file next to the jar.
 */
@Service
@org.springframework.context.annotation.DependsOn("homeFile")
public class Reflex implements Handover {

    /**
     * What the page shows: the policy ({@code follow} is the living room, {@code kitchen} the kitchen, {@code auto}
     * every room by its name), what each room is taken to be, and the living room's reading again at the top
     * ({@code present}, {@code since}, {@code keptOn}) as the feedback lines have always recorded it.
     */
    public record State(boolean follow, boolean kitchen, int offAfter, boolean sensorOnline, boolean present, Instant since,
                        Action lastAction, String keptOn, Map<String, Boolean> auto, Map<String, Where> rooms) {
    }

    /**
     * What one room is taken to be: whether someone is in it and since when, whether its off wait is running, its
     * last switch, and why it is being kept on with nobody seen. {@code offAt} is when the running wait ends, so the
     * page can count it down; it only reports the timer, it never decides anything. {@code sensor} is the number of the
     * sensor in the room (null for none), {@code sensorOnline} whether what the room goes by answers.
     */
    public record Where(boolean present, Instant since, boolean waiting, Action lastAction, String keptOn, Instant offAt,
                        Integer sensor, boolean sensorOnline) {
    }

    /**
     * What a guest's page is told: only whether each room follows the sensor ({@code follow} is the living room),
     * nothing of who the sensor sees or how long the lights wait.
     */
    public record Following(boolean follow, boolean kitchen) {
    }

    /** A switch this made: "on" or "off", and when. */
    public record Action(String did, Instant at) {
    }

    /**
     * What the page asks for: a room (the living room when left out) to follow the sensor, or to be left alone;
     * {@code "All"} sets every room at once. {@code offAfter} sets how many seconds a room's lights wait after the
     * last person leaves it, for every room; it can come alone.
     */
    public record Request(String room, Boolean follow, Integer offAfter) {
    }

    /** A change that was refused, with the reason the page shows. */
    public static class Refused extends RuntimeException {
        Refused(String reason) {
            super(reason);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(Reflex.class);
    static final String ROOM = "Living room", KITCHEN = "Kitchen", BEDROOM = "Bedroom";
    /** The rooms that can follow the sensors, in the order they are switched. */
    static final List<String> ROOMS = List.of(ROOM, KITCHEN);
    /** A request naming this instead of a room switches every room at once. */
    static final String ALL = "All";
    /** Seconds a room stays on after the tracker last saw someone in it. */
    static final int DEFAULT_OFF_AFTER = 10;
    /** The shortest wait: a second. The still sign and a full tracker still hold a room past it. */
    static final int MIN_OFF_AFTER = 1;
    static final int MAX_OFF_AFTER = 3600;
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
     * Seconds one still sign holds a room, at least. Still signs from someone sitting can be tens of seconds
     * apart: a short hold lets the room go dark under them, a long one keeps an empty room lit longer after they go.
     */
    static final int STILL_HOLD = 30;
    /**
     * Seconds a room waits at least for someone its tracker lost without anything saying they left, however short the
     * wait is set: it loses people who stop walking for up to ten seconds before either radar has them again.
     */
    static final int LOST_WAIT = 10;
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
    /** A refused switch is sent again after 15 s, then twice as long each time up to 5 min, about half an hour in all. */
    static final int RETRIES = 8, RETRY_FIRST = 15, RETRY_MOST = 300;
    /**
     * Seconds after the rule first hears the sensor (a start, a deploy's new copy) in which its readings only set
     * where people are, never an arrival: its first readings come in pieces, and a room can look empty and then
     * entered a moment later with someone sitting in it all along.
     */
    static final int SETTLE = 5;
    /**
     * Seconds a room may stand empty and still come back as it was set by hand (a scene, a colour, a level); emptier
     * for longer, it comes on at the level for now again.
     */
    static final int KEEP_PICK = 30 * 60;
    /**
     * Seconds between looks, and how many looks at most, while a room's lights have not said yet how they are (just
     * after a start): switching on before then sent the level for now over a lit room and its scene.
     */
    static final int HEAR_EVERY = 2, HEAR_LOOKS = 10;
    /** Seconds the still signal may keep a room on after its tracker last saw anyone. */
    static final int STILL_ALONE_MAX = 7200;
    /** Why a room is being kept on with nobody seen: the range radar sees someone still. */
    static final String STILL = "still";
    /** Why a room is being kept on with nobody seen: the tracker is following all the people it can. */
    static final String FULL = "full";
    /** How many people the tracker follows at most. */
    static final int TRACKER_SLOTS = LivingSensor.TARGETS;

    /** How bright and how warm a room comes on, and why, as the time of day says ({@link Daylight#level}). */
    public record Level(int brightness, int warmth, String why) {
    }

    /** The home's sensors as the rule sees them: what each says, where each hangs, and which one is in a room. */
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

    private final Sensors sensors;
    private final Eyes sources;
    private final Lights lights;
    private final ObjectMapper json;
    private final Path file;
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService timer;
    private final Clock clock;
    /** The level a room comes on at; none (as it was) until {@link Daylight} says. */
    private volatile Function<String, Level> level = room -> null;
    /** The same level, only looked at, to leave a dark room ready for it ({@link Zone#ready}). */
    private volatile Function<String, Level> readyLevel = room -> null;
    /**
     * How often a dark room that follows the sensor is looked at, in seconds, and how long after it was last sent
     * anything to get ready it is left alone unless it has been switched since. Its bulbs then hold the level and
     * warmth it will come on in, so the switch-on is one message and the room lights about a third of a second
     * sooner (see {@link work.osmosis.homecontrol.lights.Zigbee2Mqtt#firstSteps}).
     */
    static final int READY_EVERY = 5, READY_GAP = 60;
    /** How long after the rule switched a room it is not made ready: its bulbs may still be fading off. */
    static final int READY_AFTER = 5;
    private Instant readyLooked;

    private int offAfter = DEFAULT_OFF_AFTER;
    private Action lastAction;
    private final Instant startedAt;
    /** What each sensor said lately, by number. */
    private final Map<Integer, Eye> eyes = new TreeMap<>();
    /** The followed sensor's number: the living room's. */
    private final int living;
    /** {@link #SETTLE}; the tests that are not about a start set it to 0. */
    int settle = SETTLE;
    /** The rooms, in the order they are switched. */
    private final List<Zone> zones;

    /** What a room is taken to be. */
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

    /** One room that follows the sensors: which area of the floor plan it is, and what it is taken to be. */
    private final class Zone {
        final String name;
        final FloorPlan.Room room;
        /** What an arrival is logged as. */
        final String seen;
        /** Whether it follows the sensors. */
        boolean follows;
        /** Null until a sensor has said anything of it: the first reading is the starting point. */
        Who who;
        Instant since;
        /** When what the room goes by was first heard since this copy took the house; null until it was. */
        Instant heardSince;
        /** When the wait began: they left, or were lost. */
        Instant leftAt;
        Action lastAction;
        /** How the room looked, set by hand, when the rule switched it off as empty; null if it was not. */
        Lights.Look picked;
        /** Since when the room stood empty when {@link #picked} was kept. */
        Instant pickedEmpty;
        ScheduledFuture<?> off;
        /** A switch the lights refused, to be sent again. */
        ScheduledFuture<?> retry;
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
        /** Null, {@link #STILL} or {@link #FULL}: why the room is being kept on with nobody seen. */
        String keptOn;
        /** Seconds of the wait running now. */
        int wait;
        /** Whether something is in the room that gives no sign of a person: logged once, not at every reading. */
        boolean doubted;
        /** Whether nothing the room goes by was answering at the last look. */
        boolean quiet = true;
        /**
         * The tracker slots that held something in the room when the person said they were not in it, by sensor and
         * slot: that is not them, so it lights nothing until it leaves or is lost, and a new arrival is needed.
         */
        final Set<Integer> waived = new HashSet<>();

        Zone(String name, FloorPlan.Room room, boolean follows, String seen) {
            this.name = name;
            this.room = room;
            this.follows = follows;
            this.seen = seen;
        }

        /** The sensor in this room; null with none. */
        Eye own() {
            Integer n = sources.in(room);
            return n == null ? null : eyes.get(n);
        }

        boolean present() {
            return who == Who.IN;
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
                        near = true;
                    } else if (FloorPlan.gone(room, s.spot)) {
                        gone = true;
                    }
                }
                if (in != null) {
                    lastShared = room == FloorPlan.Room.KITCHEN && FloorPlan.room(in.spot) == FloorPlan.Room.LIVING_ROOM;
                    if (othersAwayFrom(in.spot, now)) {
                        companyAt = now;
                    }
                    return Seen.HERE;
                }
                if (seenByAnother(own, now)) {
                    return Seen.HERE;
                }
                // With every slot taken, nobody in this room may be someone the tracker has no slot for.
                if (near || own.full()) {
                    return Seen.MAYBE;
                }
                boolean company = companyAt != null && leftAt != null
                        && Duration.between(companyAt, leftAt).toMillis() < COMPANY * 1000L;
                return gone || seenElsewhere(own, now) ? company && who == Who.LOST ? Seen.NOBODY : Seen.AWAY : Seen.NOBODY;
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
            boolean body = false, coming = false;
            boolean judged = own != null && own.usable;
            Eye.Slot mine = null;
            if (judged) {
                for (Eye.Slot s : own.slots) {
                    if (!s.held || waived.contains(key(own, s)) || !FloorPlan.enters(room, s.spot)) {
                        continue;
                    }
                    if (comesIn(own, s, now)) {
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
                    if (!s.held || waived.contains(key(e, s))) {
                        continue;
                    }
                    if (judged ? FloorPlan.enters(room, s.spot) && (s.moving(now) || mine.moving(now))
                            : FloorPlan.clearlyCounts(room, s.spot) && (own == null || s.moving(now))) {
                        coming = true;
                        body |= e.body(now) || judged && own.body(now);
                    }
                }
            }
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

        /** Whether nothing this room goes by answers: its own sensor, or with none any at all. */
        private boolean deaf(Eye own) {
            if (own != null) {
                return !own.usable;
            }
            for (Eye e : eyes.values()) {
                if (e.usable) {
                    return false;
                }
            }
            return true;
        }

        /** Whether the first few seconds since the room's sensor was heard still run: its readings only set where people are. */
        boolean settling(Instant now) {
            return heardSince != null && now.isBefore(heardSince.plusSeconds(settle));
        }

        /** Looks at the room after any sensor said something; true when what it is taken to be changed. Lock held. */
        boolean look(Instant now) {
            Eye own = own();
            boolean was = quiet;
            quiet = deaf(own);
            if (quiet && !was) {
                // Nothing more will be heard; keep the lights as they are rather than guess.
                cancelOff();
            }
            if (quiet && (own == null || who == null && heardSince == null && !anyUsable())) {
                return quiet != was;
            }
            if (heardSince == null) {
                heardSince = now;
            }
            boolean changed = quiet != was || step(own, now);
            if (quiet != was) {
                step(own, now);
            }
            if (was && !quiet && who != Who.IN && off == null && keptOn == null) {
                // Heard again after going quiet, which dropped the wait: an empty room counts down again.
                left(own != null ? Math.max(offAfter, STILL_HOLD) : offAfter, now);
            }
            return changed;
        }

        private boolean anyUsable() {
            for (Eye e : eyes.values()) {
                if (e.usable) {
                    return true;
                }
            }
            return false;
        }

        private boolean step(Eye own, Instant now) {
            Seen saw = see(own, now);
            if (saw == Seen.AWAY) {
                lastHere = false;
            } else if (saw == Seen.HERE && (who == null || who == Who.IN || settling(now))) {
                lastHere = true;
            }
            if (who == null || settling(now)) {
                // The first readings are the starting point, not news: nothing is switched on for them.
                Who next = saw == Seen.HERE || saw == Seen.NOBODY && own != null && own.usable && own.someone && own.held() == 0
                        || saw == Seen.MAYBE && own == null && nobodyHeld() ? Who.IN : Who.OUT;
                if (who != null && who == next) {
                    return false;
                }
                who = next;
                since = now;
                // Nobody here at the start: count down as if they had just left, so a lit room isn't left lit
                // until someone comes and goes. Someone sitting still is not tracked, so the still sign gets a
                // whole hold to show first.
                if (who == Who.OUT) {
                    left(own != null ? Math.max(offAfter, STILL_HOLD) : offAfter, now);
                } else {
                    cancelOff();
                }
                return true;
            }
            unwaive();
            switch (who) {
                case IN -> {
                    if (saw == Seen.HERE || saw == Seen.MAYBE) {
                        return false;
                    }
                    // Lost with a sensor of its own watching, they may only be keeping still.
                    who = saw == Seen.NOBODY && own != null ? Who.LOST : Who.OUT;
                    since = now;
                    left(who == Who.LOST ? Math.max(offAfter, LOST_WAIT) : offAfter, now);
                    return true;
                }
                case LOST -> {
                    if (saw == Seen.HERE) {
                        who = Who.IN;
                        since = now;
                        cancelOff();
                        back();
                        return true;
                    }
                    if (saw == Seen.AWAY) {
                        who = Who.OUT;
                        if (STILL.equals(keptOn) || off != null && wait > offAfter) {
                            // Held for someone who may only be keeping still, and who turns out to have left.
                            left(offAfter, leftAt);
                        }
                        return true;
                    }
                    if (off == null && keptOn == null && !now.isBefore(leftAt.plusSeconds(Math.max(offAfter, STILL_HOLD)))
                            && !stillSeen(Math.max(offAfter, STILL_HOLD))) {
                        who = Who.OUT;
                    }
                    return false;
                }
                default -> {
                    if (arriving(own, now)) {
                        who = Who.IN;
                        since = now;
                        lastHere = true;
                        arrived();
                        return true;
                    }
                    if (FULL.equals(keptOn) && !fullNow(own)) {
                        // A slot is free again and still nobody is seen here: the wait runs once more from now.
                        left(offAfter, now);
                        return true;
                    }
                    return false;
                }
            }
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
        private boolean fullNow(Eye own) {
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
         * Someone lost sight of is seen again without having left. The room is as they had it, so nothing is sent,
         * unless it is dark and nobody switched it off by hand (a switch-on that never got through).
         */
        private void back() {
            if (follows && !anyOn() && !lights.setByHand(name)) {
                act(true, seen);
            }
        }

        Where where() {
            Instant offAt = off == null ? null : clock.instant().plusMillis(Math.max(0, off.getDelay(TimeUnit.MILLISECONDS)));
            return new Where(present(), since, off != null, lastAction, keptOn, offAt, sources.in(room), !quiet);
        }

        /** Called with the lock held, when someone is seen in the room after nobody was. */
        void arrived() {
            cancelOff();
            if (follows) {
                act(true, seen);
            }
        }

        /**
         * A person says whether they are in this room: taken as read, and the light follows at once, no wait. A
         * room that does not follow the sensors is noted but left alone. Called with the lock held.
         */
        void told(boolean here, boolean shared, Instant now) {
            lastHere = here;
            lastShared = shared;
            companyAt = null;
            waived.clear();
            if (!here) {
                for (Eye e : eyes.values()) {
                    for (Eye.Slot s : e.slots) {
                        if (s.held && FloorPlan.enters(room, s.spot)) {
                            waived.add(key(e, s));
                        }
                    }
                }
            }
            if (who == null || present() != here) {
                since = now;
            }
            who = here ? Who.IN : Who.OUT;
            leftAt = now;
            cancelOff();
            if (!follows) {
                return;
            }
            if (here) {
                act(true, shared ? "you said you are in the living room, at the end it shares" : "you said you are in it");
            } else if (!knownOff()) {
                act(false, "you said you are not in it");
            }
        }

        /**
         * The rule was switched back on: the room is set as the rule has it now. Someone in it:
         * on, at the level for now. Empty: off once the wait since it emptied has run, at once if it already has.
         * Called with the lock held, the room already following.
         */
        void resume() {
            if (who == null || quiet) {
                return;
            }
            cancelOff();
            if (present()) {
                act(true, "following the sensor again, someone is in it");
                return;
            }
            left(offAfter, leftAt == null ? clock.instant() : leftAt);
        }

        /** Counts down to off, {@code seconds} after {@code from}, when nobody was seen in the room any more. */
        void left(int seconds, Instant from) {
            cancelOff();
            leftAt = from;
            if (follows) {
                wait = seconds;
                long gone = Duration.between(from, clock.instant()).toMillis();
                off = timer.schedule(this::offNow, Math.max(0, seconds * 1000L - gone), TimeUnit.MILLISECONDS);
            }
        }

        void offNow() {
            synchronized (Reflex.this) {
                off = null;
                String before = keptOn;
                keptOn = null;
                boolean acted = false;
                int hold = Math.max(wait, STILL_HOLD);
                Eye own = own();
                if (who == null || present() || !follows || deaf(own) && lastHere) {
                    // Someone came back, or the rule or the sensor went off meanwhile: nothing to do.
                } else if (fullNow(own)) {
                    // Every slot taken: the tracker cannot vouch for this room. Held until a reading with a free
                    // slot, which starts the wait again (step) or finds someone here (arrived).
                    keptOn = FULL;
                    who = Who.OUT;
                } else if (lastHere && stillSeen(hold)) {
                    keptOn = STILL;
                    long remaining = hold - Duration.between(stillAt(), clock.instant()).toSeconds();
                    off = timer.schedule(this::offNow, Math.max(1, remaining), TimeUnit.SECONDS);
                } else {
                    who = Who.OUT;
                    if (!knownOff()) {
                        act(false, "nobody seen in it for " + wait + " s");
                        acted = true;
                    }
                }
                if (!acted && Objects.equals(before, keptOn)) {
                    return;
                }
            }
            tell();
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

        /** True when a range radar felt someone still within the hold, and a tracker saw anyone not too long ago. */
        private boolean stillSeen(int hold) {
            Instant at = stillAt(), now = clock.instant();
            if (at == null || Duration.between(at, now).toSeconds() >= hold) {
                return false;
            }
            Eye own = own() == null ? eyes.get(living) : own();
            Instant tracked = own == null || own.trackedAt == null ? startedAt : own.trackedAt;
            if (Duration.between(tracked, now).toSeconds() >= STILL_ALONE_MAX) {
                log.warn("The {}'s radar still sees something still, but its tracker has seen nobody for {} s: not trusting it",
                        name.toLowerCase(), STILL_ALONE_MAX);
                return false;
            }
            return true;
        }

        void cancelOff() {
            keptOn = null;
            if (off != null) {
                off.cancel(false);
                off = null;
            }
        }

        /** Switches the room's lights, logging {@code why}. Called with the lock held. */
        void act(boolean on, String why) {
            act(on, why, 0);
        }

        /**
         * A switch refused (the hub out of reach, the lights busy) is sent again later while the room is still taken
         * to be as it was, so a lit, empty room is not left lit because the home's internet dropped as the wait ran
         * out. Any newer switch drops it.
         */
        private boolean act(boolean on, String why, int tries) {
            return act(on, why, tries, 0);
        }

        private boolean act(boolean on, String why, int tries, int looks) {
            cancelRetry();
            if (on && !heard() && looks < HEAR_LOOKS) {
                // Just after a start the bulbs have not said yet whether they are on: wait for them, so a lit room
                // keeps what it shows rather than taking the level for now over it.
                if (looks == 0) {
                    log.info("{} on: {}; waiting to hear how its lights are first", name, why);
                }
                retry = timer.schedule(() -> heardBack(why, looks + 1), HEAR_EVERY, TimeUnit.SECONDS);
                return false;
            }
            if (on && anyOn() && lights.setByHand(name)) {
                // Lit, and last set by hand (a scene, a colour or a level picked on the page or at a light): it is
                // kept until the room empties, so the rule's level does not sweep it away.
                lastAction = Reflex.this.lastAction = new Action("on", clock.instant());
                save();
                log.info("{} on: {}, set by hand, left as it is", name, why);
                return true;
            }
            if (on && allOn()) {
                // Walking back into a room still lit leaves it as it is: sending the level for now again would jump
                // the lamps to full by day while the daylight had them dimmed, and the daylight would then take the
                // jump for a change by hand and stop following.
                lastAction = Reflex.this.lastAction = new Action("on", clock.instant());
                save();
                log.info("{} on: {}, already lit, left as it is", name, why);
                return true;
            }
            if (!on) {
                // Set by hand as it empties: kept, so coming back soon brings that look back.
                picked = anyOn() && lights.setByHand(name) ? lights.look(name) : null;
                pickedEmpty = picked == null ? null : !present() && since != null ? since : clock.instant();
            }
            try {
                boolean back = on && picked != null && pickedEmpty != null
                        && Duration.between(pickedEmpty, clock.instant()).toSeconds() < KEEP_PICK;
                if (back) {
                    lights.restore(name, picked, LightLog.Source.sensorRuleBack(why));
                } else {
                    Level at = on ? level.apply(name) : null;
                    lights.apply(new Lights.Request(name, "room", on, at == null ? null : at.brightness(),
                            at == null ? null : at.warmth(), null, null), LightLog.Source.sensorRule(at == null ? why : why + ", " + at.why()));
                }
                if (on) {
                    picked = null;
                    pickedEmpty = null;
                }
                lastAction = Reflex.this.lastAction = new Action(on ? "on" : "off", clock.instant());
                save();
                log.info("{} {}: {}{}", name, on ? "on" : "off", why, back ? ", " + Lights.BACK : "");
                return true;
            } catch (RuntimeException e) {
                log.warn("Could not switch the {} {}: {}", name.toLowerCase(), on ? "on" : "off", e.getMessage());
                if (tries < RETRIES) {
                    long delay = Math.min(RETRY_MOST, (long) RETRY_FIRST << tries);
                    retry = timer.schedule(() -> again(on, why, tries + 1), delay, TimeUnit.SECONDS);
                }
                return false;
            }
        }

        void cancelRetry() {
            if (retry != null) {
                retry.cancel(false);
                retry = null;
            }
        }

        /** Looks again at a room waiting to hear its lights, while someone is still taken to be in it. */
        private void heardBack(String why, int looks) {
            synchronized (Reflex.this) {
                retry = null;
                if (!follows || !present() || !act(true, why, 0, looks)) {
                    return;
                }
            }
            tell();
        }

        private void again(boolean on, String why, int tries) {
            synchronized (Reflex.this) {
                retry = null;
                if (!follows || who == null || present() != on || (!on && (quiet || knownOff()))
                        || !act(on, why + ", sent again", tries)) {
                    return;
                }
            }
            tell();
        }

        /**
         * True when every bulb of the room that answers has said whether it is on. A bulb's state comes a moment
         * after it is known to exist, so just after a start a lit room looks unlit.
         */
        boolean heard() {
            Lights.View v = lights.view();
            Room room = v.rooms().stream().filter(r -> r.name().equals(name)).findFirst().orElse(null);
            if (room == null) {
                return false;
            }
            List<Light> bulbs = v.lights().stream().filter(l -> room.lights().contains(l.name())).toList();
            return !bulbs.isEmpty() && bulbs.stream().filter(l -> !Boolean.FALSE.equals(l.online()))
                    .allMatch(l -> l.on() != null);
        }

        /** True when any bulb of the room is known to be on. */
        boolean anyOn() {
            Lights.View v = lights.view();
            Room room = v.rooms().stream().filter(r -> r.name().equals(name)).findFirst().orElse(null);
            return room != null && v.lights().stream()
                    .anyMatch(l -> room.lights().contains(l.name()) && Boolean.TRUE.equals(l.on()));
        }

        /** True when every bulb of the room is known to be on. */
        boolean allOn() {
            Lights.View v = lights.view();
            Room room = v.rooms().stream().filter(r -> r.name().equals(name)).findFirst().orElse(null);
            if (room == null) {
                return false;
            }
            List<Light> bulbs = v.lights().stream().filter(l -> room.lights().contains(l.name())).toList();
            return !bulbs.isEmpty() && bulbs.stream().allMatch(l -> Boolean.TRUE.equals(l.on()));
        }

        /** When this room was last sent something to get ready, and the action of the rule's it was sent after. */
        Instant readied;
        Action readiedAfter;

        /**
         * Leaves the room's dark bulbs holding what it will come on in: the look picked by hand that coming back
         * brings back, while that is kept and is one white scene, else the level for now.
         */
        void ready(Instant now) {
            if (!follows || !knownOff()
                    || lastAction != null && now.isBefore(lastAction.at().plusSeconds(READY_AFTER))
                    || readied != null && readiedAfter == lastAction && now.isBefore(readied.plusSeconds(READY_GAP))) {
                return;
            }
            int[] look;
            if (picked != null && pickedEmpty != null && Duration.between(pickedEmpty, now).toSeconds() < KEEP_PICK) {
                look = Lights.white(picked);
            } else {
                Level at = readyLevel.apply(name);
                look = at == null ? null : new int[] {at.brightness(), at.warmth()};
            }
            if (look == null) {
                return;
            }
            try {
                if (lights.ready(name, look[0], look[1])) {
                    readied = now;
                    readiedAfter = lastAction;
                    log.info("{} left ready to come on", name);
                }
            } catch (RuntimeException e) {
                log.debug("Could not leave the {} ready: {}", name.toLowerCase(), e.getMessage());
            }
        }

        /** True when every bulb of the room is known to be off, so an "off" would change nothing. */
        boolean knownOff() {
            Lights.View v = lights.view();
            Room room = v.rooms().stream().filter(r -> r.name().equals(name)).findFirst().orElse(null);
            if (room == null) {
                return false;
            }
            for (Light l : v.lights()) {
                if (room.lights().contains(l.name()) && !Boolean.FALSE.equals(l.on())) {
                    return false;
                }
            }
            return true;
        }
    }

    @Autowired
    public Reflex(Sensors sensors, MoreSensors more, Lights lights, ObjectMapper json, Placements placements,
                  @Value("${home.reflex.file:data/reflex.json}") String file) {
        this(sensors, all(more, placements), lights, json, file, daemon(), Clock.systemUTC());
    }

    /** A home with one sensor, in the living room. */
    public Reflex(Sensors sensors, Lights lights, ObjectMapper json, Placements placements, String file) {
        this(sensors, lights, json, placements::current, file, daemon(), Clock.systemUTC());
    }

    Reflex(Sensors sensors, Lights lights, ObjectMapper json, Supplier<Placement> placement, String file,
           ScheduledExecutorService timer, Clock clock) {
        this(sensors, one(sensors, placement), lights, json, file, timer, clock);
    }

    Reflex(Sensors sensors, Eyes sources, Lights lights, ObjectMapper json, String file, ScheduledExecutorService timer,
           Clock clock) {
        this.sensors = sensors;
        this.sources = sources;
        this.lights = lights;
        this.json = json;
        this.file = file.isBlank() ? null : Path.of(file);
        this.timer = timer;
        this.clock = clock;
        this.startedAt = clock.instant();
        this.living = sources.in(FloorPlan.Room.LIVING_ROOM);
        this.zones = List.of(
                new Zone(ROOM, FloorPlan.Room.LIVING_ROOM, true, "someone is in the room"),
                new Zone(KITCHEN, FloorPlan.Room.KITCHEN, true, "someone is in the kitchen"),
                new Zone(BEDROOM, FloorPlan.Room.BEDROOM, false, "someone is in the bedroom"));
        load();
        sources.watch(this::heard);
    }

    private static ScheduledExecutorService daemon() {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "reflex");
            t.setDaemon(true);
            return t;
        });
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

    /** Seconds a lit room takes to reach a level picked on the page: quick, so the change shows as it is made. */
    static final double RELEVEL_FADE = 2.0;

    /**
     * The level for now was changed on the page: each room this rule switched on, and that is still all lit, takes
     * it at once rather than at the next time it comes on. A room switched off, on by hand, or set by hand since
     * (a scene, a colour, a level), is left alone.
     */
    public void relevel(Level at) {
        relevel(at, RELEVEL_FADE);
    }

    /** As {@link #relevel(Level)}, over {@code fade} seconds: bedtime dims slowly rather than at once. */
    public void relevel(Level at, double fade) {
        if (at == null) {
            return;
        }
        synchronized (this) {
            for (Zone z : zones) {
                if (!z.follows || z.lastAction == null || !"on".equals(z.lastAction.did()) || !z.allOn()) {
                    continue;
                }
                if (lights.setByHand(z.name)) {
                    // A scene or a level picked by hand since the rule lit it: bedtime does not dim it away.
                    log.info("{} left as it is for {}: set by hand", z.name, at.why());
                    continue;
                }
                String why = "the level for now changed, " + at.why();
                try {
                    lights.apply(new Lights.Request(z.name, "room", null, at.brightness(), at.warmth(), null, fade),
                            LightLog.Source.sensorRule(why));
                    log.info("{} to {}", z.name, at.why());
                } catch (RuntimeException e) {
                    log.warn("Could not change the {}'s level: {}", z.name.toLowerCase(), e.getMessage());
                }
            }
        }
    }

    /** Where the level a room comes on at is asked for, each time one comes on. */
    public void levelBy(Function<String, Level> level) {
        this.level = level;
    }

    /** Where the level a room would come on at is asked for without it coming on. */
    public void readyBy(Function<String, Level> level) {
        this.readyLevel = level;
    }

    /** Leaves each dark room that follows the sensor ready to come on, looked at every {@link #READY_EVERY} seconds. */
    synchronized void keepReady() {
        Instant now = clock.instant();
        if (readyLooked != null && now.isBefore(readyLooked.plusSeconds(READY_EVERY))) {
            return;
        }
        readyLooked = now;
        zones.forEach(z -> z.ready(now));
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    /** The other copy decides from now on; a light counting down to off, or waiting to be sent again, is left to it. */
    @Override
    public synchronized void release() {
        zones.forEach(Zone::cancelOff);
        zones.forEach(Zone::cancelRetry);
    }

    @Override
    public synchronized void take() {
        load();
        // Where people were is not known to this copy: the sensors' next readings are the starting point again.
        zones.forEach(z -> {
            z.heardSince = null;
            z.who = null;
            z.lastHere = true;
        });
    }

    public synchronized State state() {
        Map<String, Where> rooms = new LinkedHashMap<>();
        Map<String, Boolean> auto = new LinkedHashMap<>();
        for (Zone z : zones) {
            rooms.put(z.name, z.where());
            auto.put(z.name, z.follows);
        }
        Zone living = zone(ROOM);
        return new State(living.follows, zone(KITCHEN).follows, offAfter, !living.quiet, living.present(), living.since,
                lastAction, living.keptOn, auto, rooms);
    }

    /** Called after the state changes, from whichever thread saw it. */
    public void listen(Runnable onChange) {
        listeners.add(onChange);
    }

    /** Whether each room follows the sensor, and nothing more. */
    public synchronized Following following() {
        return new Following(zone(ROOM).follows, zone(KITCHEN).follows);
    }

    public void apply(Request r) {
        if (r.offAfter() != null) {
            offAfter(r.offAfter());
            if (r.follow() == null) {
                return;
            }
        }
        String room = r.room() == null ? ROOM : r.room();
        boolean all = ALL.equals(room);
        if (!all && !ROOMS.contains(room)) {
            throw new Refused("Only the living room and the kitchen can follow the sensor");
        }
        if (r.follow() == null) {
            throw new Refused("Say whether " + (all ? "the rooms" : "the " + room.toLowerCase()) + " should follow the sensor");
        }
        synchronized (this) {
            List<String> changed = new ArrayList<>();
            for (String name : all ? ROOMS : List.of(room)) {
                Zone z = zone(name);
                if (z.follows == r.follow()) {
                    continue;
                }
                z.follows = r.follow();
                if (!r.follow()) {
                    z.cancelOff();
                } else {
                    z.resume();
                }
                changed.add(z.name.toLowerCase());
            }
            if (changed.isEmpty()) {
                return;
            }
            boolean one = changed.size() == 1;
            log.info("The {} {} the sensor", String.join(" and ", changed),
                r.follow() ? (one ? "now follows" : "now follow") : (one ? "no longer follows" : "no longer follow"));
            save();
        }
        tell();
    }

    private void offAfter(int seconds) {
        if (seconds < MIN_OFF_AFTER || seconds > MAX_OFF_AFTER) {
            throw new Refused("The lights wait between a second and an hour");
        }
        synchronized (this) {
            if (seconds == offAfter) {
                return;
            }
            offAfter = seconds;
            log.info("The lights now go off {} s after the last person leaves", seconds);
            save();
        }
        tell();
    }

    private Zone zone(String room) {
        return zones.stream().filter(z -> z.name.equals(room)).findFirst().orElseThrow();
    }

    /**
     * A person says where they are: in one of the three areas, or none of them (another room, or out). Each room
     * is taken to be as they say and its light follows at once; the sensor carries on from there.
     */
    public void told(FloorPlan.Room room) {
        synchronized (this) {
            Instant now = clock.instant();
            // Someone a sensor holds at the living room's kitchen end, saying "living room", is there: that end lights
            // the kitchen too, so the kitchen stays on and they are not waived from it.
            boolean shared = room == FloorPlan.Room.LIVING_ROOM && eyes.values().stream()
                    .anyMatch(e -> Arrays.stream(e.slots).anyMatch(s -> s.held && FloorPlan.atSharedEnd(s.spot)));
            for (Zone z : zones) {
                boolean alsoHere = shared && z.room == FloorPlan.Room.KITCHEN;
                z.told(z.room == room || alsoHere, alsoHere, now);
            }
        }
        tell();
    }

    /** Which area of the floor plan each person the tracker sees is in, from where the sensor stands now. */
    public List<String> areas(Reading r) {
        if (r == null || r.tracker() == null) {
            return List.of();
        }
        return r.tracker().targets().stream().map(t -> FloorPlan.room(placement().floor(t.x(), t.y())).name()).toList();
    }

    /** Where the sensor stands now, as this rule reads it. */
    public Placement placement() {
        return sources.placement(living);
    }

    /** A sensor said something: every room is looked at again, as each can be seen by any of them. */
    private void heard(int number) {
        Reading r = sources.reading(number);
        if (r == null || r.tracker() == null || r.range() == null) {
            return;
        }
        synchronized (this) {
            Instant now = clock.instant();
            Eye eye = eyes.computeIfAbsent(number, Eye::new);
            eye.take(r, sources.placement(number), roomOf(number), now);
            boolean changed = false, settled = false;
            for (Zone z : zones) {
                changed |= z.look(now);
                settled |= z.who != null && !z.settling(now);
            }
            if (settled) {
                keepReady();
            }
            if (!changed) {
                return;
            }
        }
        tell();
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

    private void tell() {
        listeners.forEach(Runnable::run);
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            JsonNode n = json.readTree(Files.readString(file, StandardCharsets.UTF_8));
            zone(ROOM).follows = n.path("follow").asBoolean(true);
            zone(KITCHEN).follows = n.path("kitchen").asBoolean(true);
            offAfter = Math.max(MIN_OFF_AFTER, Math.min(MAX_OFF_AFTER, n.path("offAfter").asInt(DEFAULT_OFF_AFTER)));
            // What the rule last did in each room, so a deploy's new copy still knows which rooms it lit: the level
            // for the evening reaches only those.
            for (Zone z : zones) {
                JsonNode a = n.path("rooms").path(z.name);
                String did = a.path("did").asString(""), at = a.path("at").asString("");
                if (!did.isEmpty() && !at.isEmpty()) {
                    z.lastAction = new Action(did, Instant.parse(at));
                    if (a.hasNonNull("picked") && a.hasNonNull("pickedEmpty")) {
                        z.picked = json.treeToValue(a.get("picked"), Lights.Look.class);
                        z.pickedEmpty = Instant.parse(a.get("pickedEmpty").asString());
                    }
                    if (lastAction == null || z.lastAction.at().isAfter(lastAction.at())) {
                        lastAction = z.lastAction;
                    }
                }
            }
        } catch (IOException | JacksonException | java.time.format.DateTimeParseException e) {
            log.warn("Could not read {}; the living room and the kitchen follow the sensor as usual: {}", file, e.getMessage());
        }
    }

    private void save() {
        if (file == null) {
            return;
        }
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Map<String, Object> rooms = new LinkedHashMap<>();
            for (Zone z : zones) {
                if (z.lastAction != null) {
                    Map<String, Object> room = new LinkedHashMap<>();
                    room.put("did", z.lastAction.did());
                    room.put("at", z.lastAction.at().toString());
                    if (z.picked != null && z.pickedEmpty != null) {
                        // How it was set by hand, so a deploy's new copy still brings it back.
                        room.put("picked", z.picked);
                        room.put("pickedEmpty", z.pickedEmpty.toString());
                    }
                    rooms.put(z.name, room);
                }
            }
            Files.writeString(file, json.writeValueAsString(Map.of("follow", zone(ROOM).follows, "kitchen", zone(KITCHEN).follows, "offAfter", offAfter,
                    "rooms", rooms)), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Could not keep the policy in {}: {}", file, e.getMessage());
        }
    }
}
