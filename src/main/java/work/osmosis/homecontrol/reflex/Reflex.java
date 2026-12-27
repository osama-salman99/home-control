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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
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
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.Sensors;

/**
 * The living room and the kitchen follow the sensor, each on its own: a room switches on when the tracker puts
 * someone in it and off once nobody has been seen in it for a while. The sensor's placement turns each tracker
 * position into a spot on the home's floor ({@link Placement#floor}), and the floor plan says which area that spot
 * is in ({@link FloorPlan}): one of the plan's three areas (the living room, the bedroom and the kitchen), or none (a
 * bathroom, a doorway, or outside). The rule itself knows nothing of where the sensor stands or which way it faces,
 * so moving the sensor moves nothing here: a rule that took the spot under the sensor to be one particular room
 * would light the wrong room as soon as the sensor was moved. Each room has its own switch, so someone entering one
 * room does not light the other. Everything that decides lives in this app; the hub only passes the sensor's words
 * and the bulbs' commands along.
 *
 * <p>Edge-triggered: it acts when someone appears in a room and when the room has been empty for the wait, and
 * otherwise leaves the lights alone, so a switch-off or a scene picked by hand sticks while the room is occupied.
 * The first reading after a start is the starting point, not an arrival, so a restart never switches the lights on
 * by itself; but a start that sees nobody in a room counts down to off like any other empty minute, so a lit, empty
 * room is never left lit. Nothing says where anyone was before the start, though, and someone sitting still is not
 * tracked, so until the tracker places someone the still sign can keep the living room on, and its first wait is the
 * still hold (otherwise a restart could switch the room off seconds in, with someone sitting still in it). A sensor
 * that goes quiet (offline, or the network down) changes nothing: the lights stay as they are until it is back and
 * says what it sees.
 *
 * <p>A room is empty once the tracker holds nobody in it and either holds someone in another room or nobody is
 * seen at all. Presence without a place (the range radar alone, with the tracker holding nobody) says nothing
 * about which room, so it keeps the rooms as they are; so does a position in no room, a doorway or beyond a wall:
 * someone sitting next to a doorway can have half their readings in it, and must not be switched off. The tracker's
 * own "someone's here" flag, which flickers while it still reports a person inside (several on-off pairs a second),
 * is not read at all: the targets are. The radar sees through inner walls and doors, and the first sight of someone
 * in the room next door is someone there, not here: the room would light while they are still next door, seconds
 * before they step out. So presence on its own, a sighting at the door or through the wall, or the still signal
 * never switches a room on; the next reading that has them inside does.
 *
 * <p>An arrival needs someone clearly inside: the tracker's positions wander a few decimetres and the radar sees
 * through inner walls, so a room switches on only once a target is a step inside every wall, door and line it
 * shares with another room ({@link FloorPlan#clearlyIn}), while someone already in stays in right up to them.
 * Without that, a single reading a few centimetres past an inner wall would light the room while its source is on
 * the other side. Leaving is read the same way round: someone has gone to another room once a target is a step
 * inside it, so a reading a hair past the wall from someone sitting beside it is no exit either.
 *
 * <p>Someone who sits or stands still fades out of the tracker, and the range radar's own "someone's here" stays off
 * for them too, so "nobody seen" is not always "nobody here". One measured thing keeps the living room on for them
 * (only the living room: the range radar's gates look the same way as the tracker, and someone in the kitchen is
 * behind both). The range radar still reports how strongly it sees something still at each distance: an empty room
 * stays at 2 or below, someone sitting dead still reads a few to a few tens depending on how far off they are, and
 * someone behind a wall reads nothing. While that says someone is there, the living room is not switched off. It
 * comes and goes, though: someone sitting far from the sensor can go twenty seconds between still signs, and the room
 * would go dark soon after the tracker lost them. So one still sign holds the room for {@link #STILL_HOLD} seconds,
 * or the wait if that is longer. But the range radar measures distance only, not direction, and it reads someone in a
 * hallway at the edge of the view or in the kitchen just as strongly. So the still signal only counts for someone
 * the tracker last held inside the room; someone it last held in another room has left, and whatever is still out
 * there is not them in here. It stops counting once the tracker has seen nobody for {@link #STILL_ALONE_MAX}
 * seconds, so something that echoes like a person cannot keep the room lit for good. Nothing else is guessed:
 * holding a room for someone lost away from every way out keeps empty rooms lit for long stretches, so the room
 * follows what is measured, and the rule can be switched off by hand when the light should stay. The policy (which
 * rooms follow, and the wait before switching off) is kept in a small file next to the jar so it survives a restart.
 *
 * <p>A person's own word beats the sensor's for the moment it is given ({@link #told}): the page's four buttons
 * say which of the three areas they are in, or none, and each room is taken to be as they say, the named one on
 * and the others off at once, with no wait, since there is no doubt to wait out. The sensor carries on from there:
 * a reading that puts them elsewhere right after is believed as ever, and shows in the notes as a disagreement to
 * learn from.
 *
 * <p>The tracker follows at most {@link #TRACKER_SLOTS} people, its own choice of which. With a fourth in the home
 * it can only vouch for the rooms it has someone in: a room that goes quiet while every slot is taken may hold
 * someone it has no slot for. So while the tracker is full, a room is not taken to be empty, and a wait that runs
 * out then holds the room ({@link #FULL}) until a slot is free again and still nobody is seen in it, when the wait
 * runs once more from the start. In a household of one or two the tracker is rarely full, so this mostly matters
 * with guests in.
 */
@Service
@org.springframework.context.annotation.DependsOn("homeFile")
public class Reflex implements Handover {

    /**
     * What the page shows: the policy ({@code follow} is the living room, {@code kitchen} the kitchen), what each
     * room is taken to be, and the living room's reading again at the top ({@code present}, {@code since},
     * {@code keptOn}) as the feedback lines have always recorded it.
     */
    public record State(boolean follow, boolean kitchen, int offAfter, boolean sensorOnline, boolean present, Instant since,
                        Action lastAction, String keptOn, Map<String, Where> rooms) {
    }

    /**
     * What one room is taken to be: whether someone is in it and since when, whether its off wait is running, its
     * last switch, and why it is being kept on with nobody seen. {@code offAt} is when the running wait ends, so the
     * page can count it down; it only reports the timer, it never decides anything.
     */
    public record Where(boolean present, Instant since, boolean waiting, Action lastAction, String keptOn, Instant offAt) {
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
    static final String ROOM = "Living room", KITCHEN = "Kitchen";
    /** The rooms that can follow the sensor, in the order they are switched. */
    static final List<String> ROOMS = List.of(ROOM, KITCHEN);
    /** A request naming this instead of a room switches every room at once. */
    static final String ALL = "All";
    /** Seconds a room stays on after the tracker last saw someone in it. */
    static final int DEFAULT_OFF_AFTER = 10;
    /** The shortest wait: a second. The still sign and a full tracker still hold a room past it. */
    static final int MIN_OFF_AFTER = 1;
    static final int MAX_OFF_AFTER = 3600;
    /** Still energy (0-100) at which the range radar is taken to see someone still; an empty room stays at 2. */
    static final int STILL_ENERGY = 4;
    /** The range radar's gates read for it: 1.5 to 6 m. Gate 1 always sees something fixed, about a metre off. */
    static final int FIRST_GATE = 2, LAST_GATE = 7;
    /**
     * Seconds one still sign holds the living room, at least. Still signs from someone sitting can be tens of seconds
     * apart: a short hold lets the room go dark under them, a long one keeps an empty room lit longer after they go.
     */
    static final int STILL_HOLD = 30;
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
    /** Seconds the still signal may keep the living room on after the tracker last saw anyone. */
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

    private final Sensors sensors;
    private final Lights lights;
    private final ObjectMapper json;
    /** Where the living room's sensor hangs now: the calibration walk places it. */
    private final Supplier<Placement> placement;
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

    /** Whether the living room, and the kitchen, follow the sensor. */
    private boolean follow = true, kitchen = true;
    private int offAfter = DEFAULT_OFF_AFTER;
    private boolean sensorOnline;
    private Action lastAction;
    /** When the tracker last saw anyone (the start, until it has), and when the range radar last saw someone still. */
    private Instant trackedAt, stillAt;
    /** When the sensors last showed a sign of a person ({@link #body}), not just something that creeps. */
    private Instant bodyAt;
    /** How many people the tracker holds in its latest reading. */
    private int tracked;
    /** When this copy first heard the sensor since it took the house; null until it has. */
    private Instant heardSince;
    /** {@link #SETTLE}; the tests that are not about a start set it to 0. */
    int settle = SETTLE;
    /** The two rooms, in the order they are switched: the living room, then the kitchen. */
    private final List<Zone> zones = List.of(
            new Zone(ROOM, FloorPlan.Room.LIVING_ROOM, true, "someone is in the room"),
            new Zone(KITCHEN, FloorPlan.Room.KITCHEN, false, "someone is in the kitchen"));

    /** Where the tracker puts someone on the flat's floor, seen from where the sensor stands now. */
    private double[] spot(Reading.Target t) {
        return placement.get().floor(t.x(), t.y());
    }

    /** One room that follows the sensor: which room of the floor plan it is, and what it is taken to be. */
    private final class Zone {
        final String name;
        final FloorPlan.Room room;
        /**
         * Whether the range radar's still signal can keep this room on: true for the living room, false for the
         * kitchen, which the sensor only ever sees the near end of.
         */
        final boolean keeps;
        /** What an arrival is logged as. */
        final String seen;
        /** Null until the sensor has said anything: the first reading is the starting point. */
        Boolean present;
        Instant since;
        Action lastAction;
        /** How the room looked, set by hand, when the rule switched it off as empty; null if it was not. */
        Lights.Look picked;
        /** Since when the room stood empty when {@link #picked} was kept. */
        Instant pickedEmpty;
        ScheduledFuture<?> off;
        /** A switch the lights refused, to be sent again. */
        ScheduledFuture<?> retry;
        /**
         * Whether the tracker last held someone in this room rather than in another. True until it has held anyone
         * in any room since the start: nothing says where they were before, so someone sitting still may be here.
         */
        boolean lastHere = true;
        /**
         * Whether the tracker last held them in the living room's end the kitchen shares: someone sitting still at
         * the table there keeps the kitchen on by the still signal too, as it keeps the living room.
         */
        boolean lastShared;
        /** Null or {@link #STILL}: why the room is being kept on with nobody seen. */
        String keptOn;
        /** Seconds of the wait running now. */
        int wait;
        /** Whether something is in the room that gives no sign of a person: logged once, not at every reading. */
        boolean doubted;
        /**
         * The tracker slots that held something in the room when the person said they were not in it: that is not
         * them, so it lights nothing until it leaves or is lost, and a new arrival is needed to light the room.
         */
        final Set<Integer> waived = new HashSet<>();

        Zone(String name, FloorPlan.Room room, boolean keeps, String seen) {
            this.name = name;
            this.room = room;
            this.keeps = keeps;
            this.seen = seen;
        }

        /** Whether this tracker position is in this room, for someone already taken to be in it. */
        boolean in(Reading.Target t) {
            return FloorPlan.counts(room, spot(t));
        }

        /**
         * Whether this tracker position is clearly in another room: a step inside it, as an arrival there needs.
         * The tracker's positions wander a few decimetres either side of a wall, so a reading a hair past it is no
         * exit, just as one a hair on this side is no arrival; a doorway or a spot outside is no other room.
         */
        boolean elsewhere(Reading.Target t) {
            return FloorPlan.clearlyAway(room, spot(t));
        }

        /** Whether this tracker position counts as coming into this room: clearly inside, a step past every wall. */
        boolean enter(Reading.Target t) {
            return FloorPlan.clearlyCounts(room, spot(t));
        }

        boolean follows() {
            return name.equals(KITCHEN) ? kitchen : follow;
        }

        Where where() {
            Instant offAt = off == null ? null : clock.instant().plusMillis(Math.max(0, off.getDelay(TimeUnit.MILLISECONDS)));
            return new Where(present != null && present, since, off != null, lastAction, keptOn, offAt);
        }

        /** Takes one reading; true when what the room is taken to be changed. Called with the lock held. */
        boolean take(List<Reading.Target> targets, boolean someone) {
            boolean here = targets.stream().anyMatch(this::in);
            // With every slot taken, nobody in this room may be someone the tracker has no slot for: it says
            // nothing about this room, so it neither empties it nor counts as them being seen elsewhere.
            boolean full = !here && targets.size() >= TRACKER_SLOTS;
            boolean elsewhere = !here && !full && targets.stream().anyMatch(this::elsewhere);
            if (here || elsewhere) {
                lastHere = here;
                lastShared = here && room == FloorPlan.Room.KITCHEN && targets.stream()
                        .anyMatch(t -> in(t) && FloorPlan.room(spot(t)) == FloorPlan.Room.LIVING_ROOM);
            }
            // Someone held in another room, or nobody seen at all, means this room is empty. Presence without a
            // place (the range radar alone), or a position in no room (a doorway, beyond a wall), says nothing
            // about which room, so it keeps the rooms as they are.
            boolean away = elsewhere || (targets.isEmpty() && !someone);
            if (present == null || settling()) {
                // The first readings are the starting point, not news: nothing is switched on for them.
                boolean now = here || (someone && targets.isEmpty());
                if (present != null && present == now) {
                    return false;
                }
                present = now;
                since = clock.instant();
                // Nobody here at the start: count down as if they had just left, so a lit room isn't left lit
                // until someone comes and goes. Someone sitting still is not tracked, so the still sign gets a
                // whole hold to show first.
                if (!present) {
                    left(keeps ? Math.max(offAfter, STILL_HOLD) : offAfter);
                } else {
                    cancelOff();
                }
                return true;
            }
            waived.removeIf(n -> targets.stream().noneMatch(t -> t.n() == n && enter(t)));
            boolean entering = !present && targets.stream().anyMatch(t -> enter(t) && !waived.contains(t.n()));
            if (entering && !bodySeen()) {
                // Something crept in with no sign of a person, such as a robot vacuum. Wait for one.
                if (!doubted) {
                    log.info("Something is in the {} but gives no sign of a person; not switching on",
                            name.toLowerCase());
                }
                doubted = true;
                return false;
            }
            doubted = false;
            if (entering) {
                present = true;
                since = clock.instant();
                arrived();
                return true;
            }
            if (!present && FULL.equals(keptOn) && !full) {
                // A slot is free again and still nobody is seen here: the wait runs once more from now.
                left();
                return true;
            }
            if (present && away) {
                present = false;
                since = clock.instant();
                left();
                return true;
            }
            return false;
        }

        /**
         * The sensor is heard again after going quiet, which dropped the wait: a room still taken to be empty counts
         * down again, as at the start, so a lit, empty room is not left lit. Called with the lock held.
         */
        void back() {
            if (Boolean.FALSE.equals(present) && off == null && keptOn == null) {
                left(keeps ? Math.max(offAfter, STILL_HOLD) : offAfter);
            }
        }

        /** Called with the lock held, when someone is seen in the room after nobody was. */
        void arrived() {
            cancelOff();
            if (follows()) {
                act(true, seen);
            }
        }

        /**
         * A person says whether they are in this room: taken as read, and the light follows at once, no wait. A
         * room that does not follow the sensor is noted but left alone. Called with the lock held.
         */
        void told(boolean here, boolean shared, List<Reading.Target> targets) {
            lastHere = here;
            lastShared = shared;
            waived.clear();
            if (!here) {
                targets.stream().filter(this::enter).forEach(t -> waived.add(t.n()));
            }
            if (present == null || present != here) {
                since = clock.instant();
            }
            present = here;
            cancelOff();
            if (!follows()) {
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
            if (present == null || !sensorOnline) {
                return;
            }
            cancelOff();
            if (present) {
                act(true, "following the sensor again, someone is in it");
                return;
            }
            long gone = since == null ? 0 : Duration.between(since, clock.instant()).toSeconds();
            wait = offAfter;
            off = timer.schedule(this::offNow, Math.max(0, offAfter - gone), TimeUnit.SECONDS);
        }

        /** Called with the lock held, when nobody is seen in the room after someone was. */
        void left() {
            left(offAfter);
        }

        /** Counts down {@code seconds} to off. */
        void left(int seconds) {
            cancelOff();
            if (follows()) {
                wait = seconds;
                off = timer.schedule(this::offNow, wait, TimeUnit.SECONDS);
            }
        }

        void offNow() {
            synchronized (Reflex.this) {
                off = null;
                String before = keptOn;
                keptOn = null;
                boolean acted = false;
                int hold = Math.max(wait, STILL_HOLD);
                if (present == null || present || !follows() || !sensorOnline) {
                    // Someone came back, or the rule or the sensor went off meanwhile: nothing to do.
                } else if (tracked >= TRACKER_SLOTS) {
                    // Every slot taken: the tracker cannot vouch for this room. Held until a reading with a free
                    // slot, which starts the wait again (take) or finds someone here (arrived).
                    keptOn = FULL;
                } else if ((keeps || lastShared) && lastHere && stillSeen(hold)) {
                    keptOn = STILL;
                    long remaining = hold - Duration.between(stillAt, clock.instant()).toSeconds();
                    off = timer.schedule(this::offNow, Math.max(1, remaining), TimeUnit.SECONDS);
                } else if (!knownOff()) {
                    act(false, "nobody seen in it for " + wait + " s");
                    acted = true;
                }
                if (!acted && Objects.equals(before, keptOn)) {
                    return;
                }
            }
            tell();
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
                pickedEmpty = picked == null ? null : Boolean.FALSE.equals(present) && since != null ? since : clock.instant();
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
                if (!follows() || !Boolean.TRUE.equals(present) || !act(true, why, 0, looks)) {
                    return;
                }
            }
            tell();
        }

        private void again(boolean on, String why, int tries) {
            synchronized (Reflex.this) {
                retry = null;
                if (!follows() || present == null || present != on || (!on && (!sensorOnline || knownOff()))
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
            if (!follows() || !knownOff()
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
    public Reflex(Sensors sensors, Lights lights, ObjectMapper json, Placements placements,
                  @Value("${home.reflex.file:data/reflex.json}") String file) {
        this(sensors, lights, json, placements::current, file, Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "reflex");
            t.setDaemon(true);
            return t;
        }), Clock.systemUTC());
    }

    Reflex(Sensors sensors, Lights lights, ObjectMapper json, Supplier<Placement> placement, String file,
           ScheduledExecutorService timer, Clock clock) {
        this.sensors = sensors;
        this.placement = placement;
        this.lights = lights;
        this.json = json;
        this.file = file.isBlank() ? null : Path.of(file);
        this.timer = timer;
        this.clock = clock;
        this.trackedAt = clock.instant();
        load();
        sensors.watch(this::onReading);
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
                if (!z.follows() || z.lastAction == null || !"on".equals(z.lastAction.did()) || !z.allOn()) {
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
        // Where people were is not known to this copy: the sensor's next readings are the starting point again.
        heardSince = null;
        zones.forEach(z -> z.present = null);
    }

    /** Whether the sensor's readings are still only the starting point: the first few seconds this copy hears it. */
    private boolean settling() {
        return heardSince != null && clock.instant().isBefore(heardSince.plusSeconds(settle));
    }

    public synchronized State state() {
        Map<String, Where> rooms = new LinkedHashMap<>();
        for (Zone z : zones) {
            rooms.put(z.name, z.where());
        }
        Zone living = zones.getFirst();
        return new State(follow, kitchen, offAfter, sensorOnline, living.present != null && living.present, living.since,
                lastAction, living.keptOn, rooms);
    }

    /** Called after the state changes, from whichever thread saw it. */
    public void listen(Runnable onChange) {
        listeners.add(onChange);
    }

    /** Whether each room follows the sensor, and nothing more. */
    public synchronized Following following() {
        return new Following(follow, kitchen);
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
            for (Zone z : all ? zones : List.of(zone(room))) {
                if (z.follows() == r.follow()) {
                    continue;
                }
                if (z.name.equals(KITCHEN)) {
                    kitchen = r.follow();
                } else {
                    follow = r.follow();
                }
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
        Reading r = sensors.reading();
        List<Reading.Target> targets = r == null || r.tracker() == null ? List.of() : r.tracker().targets();
        // Someone the tracker holds at the living room's kitchen end, saying "living room", is there: that end lights
        // the kitchen too, so the kitchen stays on and they are not waived from it.
        boolean shared = room == FloorPlan.Room.LIVING_ROOM
                && targets.stream().anyMatch(t -> FloorPlan.atSharedEnd(spot(t)));
        synchronized (this) {
            for (Zone z : zones) {
                boolean alsoHere = shared && z.room == FloorPlan.Room.KITCHEN;
                z.told(z.room == room || alsoHere, alsoHere, targets);
            }
        }
        tell();
    }

    /** Which area of the floor plan each person the tracker sees is in, from where the sensor stands now. */
    public List<String> areas(Reading r) {
        if (r == null || r.tracker() == null) {
            return List.of();
        }
        return r.tracker().targets().stream().map(t -> FloorPlan.room(spot(t)).name()).toList();
    }

    /** Where the sensor stands now, as this rule reads it. */
    public Placement placement() {
        return placement.get();
    }

    private void onReading() {
        Sensors.Summary s = sensors.summary();
        Reading r = sensors.reading();
        if (s == null || r == null) {
            return;
        }
        synchronized (this) {
            List<Reading.Target> targets = r.tracker().targets();
            tracked = targets.size();
            if (!targets.isEmpty()) {
                trackedAt = clock.instant();
            }
            if (stillSomeone(r.range())) {
                stillAt = clock.instant();
            }
            if (body(r)) {
                bodyAt = clock.instant();
            }
            boolean online = s.online();
            if (online && heardSince == null) {
                heardSince = clock.instant();
            }
            boolean changed = online != sensorOnline;
            sensorOnline = online;
            if (!online) {
                // Nothing more will be heard; keep the lights as they are rather than guess.
                if (changed) {
                    zones.forEach(Zone::cancelOff);
                }
            } else {
                boolean back = changed;
                for (Zone z : zones) {
                    changed |= z.take(targets, s.present());
                    if (back) {
                        z.back();
                    }
                }
                if (!settling()) {
                    keepReady();
                }
            }
            if (!changed) {
                return;
            }
        }
        tell();
    }

    /** True when the range radar saw someone still within the hold, and the tracker saw anyone not too long ago. */
    private boolean stillSeen(int hold) {
        if (stillAt == null || trackedAt == null) {
            return false;
        }
        Instant now = clock.instant();
        if (Duration.between(stillAt, now).toSeconds() >= hold) {
            return false;
        }
        if (Duration.between(trackedAt, now).toSeconds() >= STILL_ALONE_MAX) {
            log.warn("The radar still sees something still, but the tracker has seen nobody for {} s: not trusting it",
                    STILL_ALONE_MAX);
            return false;
        }
        return true;
    }

    /** True when the sensors showed a sign of a person within the last {@link #BODY_FOR} seconds. */
    private boolean bodySeen() {
        return bodyAt != null && Duration.between(bodyAt, clock.instant()).toSeconds() < BODY_FOR;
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

    /** True when any gate from 1.5 to 6 m sees something still as strongly as a person sitting there. */
    static boolean stillSomeone(Reading.Range range) {
        List<Integer> gates = range.stillGates();
        if (gates == null) {
            return false;
        }
        for (int i = FIRST_GATE; i <= LAST_GATE && i < gates.size(); i++) {
            Integer e = gates.get(i);
            if (e != null && e >= STILL_ENERGY) {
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
            follow = n.path("follow").asBoolean(true);
            kitchen = n.path("kitchen").asBoolean(true);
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
            Files.writeString(file, json.writeValueAsString(Map.of("follow", follow, "kitchen", kitchen, "offAfter", offAfter,
                    "rooms", rooms)), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Could not keep the policy in {}: {}", file, e.getMessage());
        }
    }
}
