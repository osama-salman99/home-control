package work.osmosis.homecontrol.reflex;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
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

/**
 * The lights: each room that follows switches on when someone comes in and off once it has been empty for a while. Where
 * people are is {@link Presence}'s to say; this only reads its snapshots, and knows nothing of how it finds out. Everything
 * that decides lives in this app; the hub only passes words and commands along.
 *
 * <p>Edge-triggered: it acts when someone comes into a room and when the room has been empty for the wait, and
 * otherwise leaves the lights alone, so a switch-off or a scene picked by hand sticks while the room is occupied.
 * It decides on the very snapshot that brings the news; nothing waits for a next one.
 *
 * <p><b>On</b> when someone comes in. Someone who was there from the start never came in, so a restart switches nothing on;
 * someone lost sight of and seen again never left.
 *
 * <p><b>Off</b> once nobody has been seen in it for the wait and it is known to be empty. A room that someone may still be
 * in, or that nobody can tell anything of, is left as it is, however long that lasts: {@code keptOn} says why.
 *
 * <p><b>The bedroom</b> is slept in, so there the rule would rather leave a light off than wake anyone. It does not follow
 * until someone says it should. While it is dark with someone in it ({@link Zone#resting}) nobody coming in lights it, not
 * the sleeper turning over nor a second person. That ends when the only one in it is seen to go, once nothing has hinted at
 * anyone in it for {@link #REST_EMPTY} seconds, or when someone lights it by hand. The sleeper getting up does light it, day or
 * night: once they have been lying in the dark for {@link #LAIN} seconds and are out of bed, sitting on its edge included. So putting the light out on
 * the way to bed lights nothing.
 *
 * <p>Lit, it dims to off over {@link #DIM_OVER} minutes once someone is lying in it and nobody is up ({@link Zone#dims}), from
 * whatever it shows. Changing the light by hand starts that time again, from the new light. Whoever gets up before the end has it
 * back as it was; someone else walking in only stops it where it is, so as not to light up a sleeper.
 *
 * <p>A person's own word beats everything for the moment it is given ({@link #told}): the page's four buttons
 * say which of the three areas they are in, or none, and the named one goes on and the others off at once, with no wait,
 * since there is no doubt to wait out.
 *
 * <p>The policy (which rooms follow, and the wait before switching off) is kept in a small file next to the jar.
 */
@Service
@org.springframework.context.annotation.DependsOn("homeFile")
public class Reflex implements Handover {

    /**
     * What the page shows: the policy ({@code follow} is the living room, {@code kitchen} the kitchen, {@code auto}
     * every room by its name; {@code ahead} which of them light as someone walks up to them), what each room is taken to be, and the living room's reading again at the top
     * ({@code present}, {@code since}, {@code keptOn}) as the feedback lines have always recorded it.
     */
    public record State(boolean follow, boolean kitchen, int offAfter, boolean sensorOnline, boolean present, Instant since,
                        Action lastAction, String keptOn, Map<String, Boolean> auto, Map<String, Boolean> ahead, Map<String, Where> rooms) {
    }

    /**
     * What one room is taken to be: whether someone is seen in it and since when, whether its off wait is running, its
     * last switch, and why it is being kept on with nobody seen. {@code offAt} is when its lights go off unless someone
     * comes, so the page can count down to it: null while someone may still be in it, wait or no wait. {@code is} is what
     * the room is taken to be ("SOMEONE", "NOBODY", or "UNKNOWN" while nothing can tell) and {@code people} how many are
     * in it, as the lights go by them. {@code dimsTill} is when a bedroom dimming for whoever lies in it will be off, else null. {@code watch} is for the page alone.
     */
    public record Where(boolean present, Instant since, boolean waiting, Action lastAction, String keptOn, Instant offAt,
                        String is, int people, Instant dimsTill, @JsonUnwrapped Presence.Watch watch) {
    }

    /**
     * What a guest's page is told: only whether each room follows the sensor ({@code follow} is the living room,
     * {@code auto} every room by its name), nothing of who is where or how long the lights wait.
     */
    public record Following(boolean follow, boolean kitchen, Map<String, Boolean> auto) {
    }

    /** A switch this made: "on" or "off", and when. */
    public record Action(String did, Instant at) {
    }

    /**
     * What the page asks for: a room (the living room when left out) to follow the sensor, or to be left alone;
     * {@code "All"} sets every room at once. {@code offAfter} sets how many seconds a room's lights wait after the
     * last person leaves it, for every room; {@code ahead} whether {@code room}, which then has to be named, lights as
     * someone walks up to it. Either can come alone.
     */
    public record Request(String room, Boolean follow, Integer offAfter, Boolean ahead) {
        Request(String room, Boolean follow, Integer offAfter) {
            this(room, follow, offAfter, null);
        }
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
    static final List<String> ROOMS = List.of(ROOM, KITCHEN, BEDROOM);
    /** A request naming this instead of a room switches every room at once. */
    static final String ALL = "All";
    /** Seconds a room stays on after someone was last seen in it. */
    static final int DEFAULT_OFF_AFTER = 10;
    /** The shortest wait: a second. A room someone may still be in is kept on past it. */
    static final int MIN_OFF_AFTER = 1;
    static final int MAX_OFF_AFTER = 3600;
    /**
     * Seconds a dark bedroom must have been empty, without a hint of anyone, before someone coming in lights it again, unless
     * the only one in it was seen to go.
     */
    static final int REST_EMPTY = Presence.EMPTY_FOR;
    /** Seconds someone must have been lying in the dark bedroom for their getting up to light it. */
    static final int LAIN = 60;
    /** Minutes the bedroom takes to dim to off, from when someone lies down in it. */
    static final int DIM_OVER = 30;
    /** Seconds of that before the first step, so lying down for a moment changes nothing, and between steps, each a fade as long. */
    static final int DIM_STEP = 60;
    /** Seconds someone on their way in has to be seen in the room; else it goes off again. */
    static final int AHEAD_FOR = 3;
    /** Seconds nobody coming from the same side lights the room ahead after someone who never came. */
    static final int AHEAD_NOT = 30;
    /** A refused switch is sent again after 15 s, then twice as long each time up to 5 min, about half an hour in all. */
    static final int RETRIES = 8, RETRY_FIRST = 15, RETRY_MOST = 300;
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
    /** How long (s) after a start the bedroom's lights may take to be heard before they are gone by as they are. */
    static final int HEAR_FOR = 20;
    /** Why a room is being kept on with nobody seen: someone is felt in it, still. */
    static final String STILL = "still";
    /** Why a room is being kept on with nobody seen: there are too many people to follow them all. */
    static final String FULL = "full";

    /** How bright and how warm a room comes on, and why, as the time of day says ({@link Daylight#level}). */
    public record Level(int brightness, int warmth, String why) {
    }

    private final Presence presence;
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
     * How often a dark room that follows is looked at, in seconds, and how long after it was last sent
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
    /** The rooms, in the order they are switched. */
    private final List<Zone> zones;
    /** When what was kept was last read. */
    private Instant loaded = Instant.EPOCH;

    /**
     * A bedroom dimming for whoever lies in it: since when its time counts, from when and from which levels the steps go down, when
     * its lights were last changed before, and how they looked then and whether that was set by hand.
     */
    private record Dim(Instant start, Instant from, Map<String, Integer> levels, long changed, Lights.Look look, boolean byHand) {
    }

    /** One room and its lights. */
    private final class Zone {
        final String name;
        final FloorPlan.Room area;
        /** What an arrival is logged as. */
        final String seen;
        /** Whether it follows. Read by the lights as well, without the lock. */
        volatile boolean follows;
        /** Whether it lights as someone walks up to it, rather than when they are in; and whether it does until told otherwise. */
        boolean ahead;
        final boolean aheadAtFirst;
        /** What it was last taken to be; null until anything was. */
        Presence.InRoom room;
        Action lastAction;
        /** How the room looked, set by hand, when the rule switched it off as empty; null if it was not. */
        Lights.Look picked;
        /** Since when the room stood empty when {@link #picked} was kept. */
        Instant pickedEmpty;
        ScheduledFuture<?> off;
        /** When {@link #off} runs out. */
        Instant due;
        /** A switch the lights refused, to be sent again. */
        ScheduledFuture<?> retry;
        /** Null, {@link #STILL} or {@link #FULL}: why the room is being kept on with nobody seen. */
        String keptOn;
        /** Whom the room was lit for before they were in it; null for nobody. */
        Presence.Coming expected;
        /** Until when nobody from an area lights the room ahead: someone from there did not come after all. */
        final Map<FloorPlan.Room, Instant> notAhead = new EnumMap<>(FloorPlan.Room.class);
        /** The bedroom: whether it is dark with someone in it, as far as anyone can tell. Always false for other rooms. */
        boolean resting;
        /** When the bedroom's lights were last looked at for {@link #resting}. */
        Instant restLooked;
        /** The bedroom: since when its lights have been off, as far as is known, and when that was last looked at. */
        Instant darkSince, darkLooked;
        /** The bedroom: since when any of its lights has been on; the dimming under way or stopped halfway; and when to look at it next. */
        Instant litSince, dimNext;
        Dim dim;
        /** Why the light is to come back up, while the lights refuse it; and when to ask again. */
        String undimWhy;
        Instant undimNext;
        /** Whether a switch-on the room is still owed was refused, or waits for its lights to be heard. */
        boolean owesOn;
        /** Whether the rule dimmed the bedroom to off with someone lying in it: whoever gets up then never put it out themselves. */
        boolean dimmedOut;

        Zone(String name, FloorPlan.Room area, boolean follows, boolean ahead, String seen) {
            this.name = name;
            this.area = area;
            this.follows = follows;
            this.ahead = this.aheadAtFirst = ahead;
            this.seen = seen;
            this.resting = sleeps();
        }

        /** Whether people sleep here. */
        private boolean sleeps() {
            return area == FloorPlan.Room.BEDROOM;
        }

        boolean present() {
            return room != null && room.seen();
        }

        /** Whether nothing can say who is in it. */
        private boolean blind() {
            return room == null || room.why() == Presence.Why.BLIND;
        }

        /** Whether {@code next} says someone came in since the last look. */
        private boolean cameIn(Presence.InRoom next) {
            return room != null && next.came() != room.came();
        }

        /** Takes in what the room is now taken to be, and acts on what changed; true when the page should hear. Lock held. */
        boolean look(Presence.InRoom next, Instant now) {
            boolean came = cameIn(next), blindWas = blind();
            Presence.InRoom was = room;
            String kept = keptOn;
            ScheduledFuture<?> wait = off;
            Instant till = dimsTill(), goesOff = offAt();
            room = next;
            if (blind()) {
                // Nothing more will be heard; keep the lights as they are rather than guess.
                cancelOff();
            } else if (next.seen()) {
                if (came) {
                    boolean lit = expected != null;
                    cancelOff();
                    if (follows && !resting && !lit && !undim(seen)) {
                        act(true, seen);
                    }
                } else if (was != null && !was.seen()) {
                    cancelOff();
                    if (was.is() == Presence.Is.SOMEONE) {
                        back();
                    }
                }
                if (was != null && next.rose() != was.rose()) {
                    gotUp(now);
                }
                if (was == null && owesOn && follows) {
                    act(true, seen + ", sent again");
                }
            } else if (was == null || blindWas || was.seen() || next.is() != was.is() || !Objects.equals(next.since(), was.since())) {
                left(now);
            }
            if (next.next() != null && ahead && follows) {
                lightAhead(next.next(), now);
            }
            rest(now);
            return was == null || came || was.is() != next.is() || was.seen() != next.seen() || was.why() == Presence.Why.BLIND != blind()
                    || !Objects.equals(kept, keptOn) || wait != off || !Objects.equals(goesOff, offAt()) || !Objects.equals(till, dimsTill());
        }

        /**
         * Someone is about to come in: lights the dark room for them, as coming in would a moment later, so also when
         * somebody put it out by hand before it emptied. Never the bedroom unless it is surely empty: someone may be asleep in there.
         */
        private void lightAhead(Presence.Coming who, Instant now) {
            if (sleeps() && (resting || room.is() != Presence.Is.NOBODY) || expected != null || !knownOff()
                    || notAhead.containsKey(who.from()) && now.isBefore(notAhead.get(who.from()))) {
                return;
            }
            cancelOff();
            if (act(true, "someone is coming")) {
                expected = who;
                due = now.plusSeconds(AHEAD_FOR);
                save();
                off = timer.schedule(this::nobodyCame, AHEAD_FOR, TimeUnit.SECONDS);
            } else {
                cancelRetry();
            }
        }

        private void nobodyCame() {
            synchronized (Reflex.this) {
                off = null;
                if (expected == null) {
                    return;
                }
                boolean leave = !follows || present() || blind() || lights.handled(name, due.minusSeconds(AHEAD_FOR));
                if (!leave && atEdge()) {
                    // Whoever it was lit for has stopped a step short of it.
                    due = due.plusSeconds(1);
                    save();
                    off = timer.schedule(this::nobodyCame, 1, TimeUnit.SECONDS);
                    return;
                }
                notAhead.put(expected.from(), clock.instant().plusSeconds(AHEAD_NOT));
                expected = null;
                if (leave) {
                    return;
                }
                act(false, "nobody came in after all");
            }
            tell();
        }

        /** Whether someone stands at its edge: in its doorway, or at the end of the next room that counts for it too. */
        private boolean atEdge() {
            return presence.now().people().stream().anyMatch(p -> p.sure() && !p.held() && FloorPlan.near(area, new double[] {p.x(), p.z()}));
        }

        /** Whoever lay in the dark is out of bed: lit for them, even if they put the light out themselves. */
        private void gotUp(Instant now) {
            if (!follows || undim("someone got up")) {
                return;
            }
            if (darkSince == null || anyOn() || room.lain() == null
                    || !dimmedOut && now.isBefore((room.lain().isAfter(darkSince) ? room.lain() : darkSince).plusSeconds(LAIN))) {
                return;
            }
            resting = false;
            act(true, "someone got up");
        }

        /**
         * Dims the lit bedroom while someone lies in it, a step a minute, and puts it out at the end. The time counts from the
         * latest of lying down, the light coming on and the last change to it, so a light set by hand from bed gets all of it.
         */
        private void dims(Instant now) {
            if (litSince == null) {
                forget();
                dimNext = null;
                return;
            }
            if (!follows || blind() || room.abed() == null) {
                // Stopped where it is; lying down again starts from there.
                dimNext = null;
                if (undimWhy != null && follows && !blind() && !now.isBefore(undimNext)) {
                    undim(undimWhy);
                }
                return;
            }
            if (undimWhy != null) {
                undimWhy = null;
                save();
            }
            if (dimNext != null && now.isBefore(dimNext)) {
                return;
            }
            long changed = lights.changedAt(name);
            Instant start = Collections.max(List.of(room.abed(), litSince, Instant.ofEpochMilli(changed)));
            if (now.isBefore(start.plusSeconds(DIM_STEP))) {
                dimNext = start.plusSeconds(DIM_STEP);
                return;
            }
            Instant end = start.plusSeconds(DIM_OVER * 60L);
            if (dim == null || !start.equals(dim.start())) {
                boolean same = dim != null && dim.changed() == changed;
                dim = new Dim(start, now, lights.levels(name), changed, same ? dim.look() : lights.look(name), same ? dim.byHand() : lights.setByHand(name));
                save();
                log.info("{} dims to off by {}: someone is lying in it", name, end);
            }
            dimNext = now.plusSeconds(DIM_STEP);
            if (!now.isBefore(end)) {
                if (act(false, "dimmed over " + DIM_OVER + " minutes, someone is lying in it")) {
                    dimmedOut = true;
                    litSince = dimNext = null;
                    save();
                }
                return;
            }
            Instant to = dimNext.isAfter(end) ? end : dimNext;
            dimNext = to;
            double share = Duration.between(to, end).toMillis() / (double) Duration.between(dim.from(), end).toMillis();
            Map<String, Integer> levels = new LinkedHashMap<>();
            dim.levels().forEach((bulb, was) -> levels.put(bulb, (int) Math.max(1, Math.round(was * share))));
            try {
                lights.dim(name, levels, Math.max(Lights.FADE, Duration.between(now, to).toMillis() / 1000.0));
            } catch (RuntimeException e) {
                log.warn("Could not dim the {}: {}", name.toLowerCase(), e.getMessage());
            }
        }

        /** When the dimming under way will have put the room out; null with none. */
        private Instant dimsTill() {
            return dimNext == null || dim == null ? null : dim.start().plusSeconds(DIM_OVER * 60L);
        }

        /** Whether the dimming is still what the room shows: nothing else has changed its lights since. */
        private boolean dimmed() {
            return dim != null && anyOn() && lights.changedAt(name) == dim.changed();
        }

        /** Brings a bedroom that was dimming back to how it was; false when it was not, or its light was changed since. */
        private boolean undim(String why) {
            undimWhy = null;
            if (!dimmed()) {
                return false;
            }
            Dim was = dim;
            dimNext = null;
            Level at = was.byHand() ? null : level.apply(name);
            try {
                if (at != null) {
                    lights.apply(new Lights.Request(name, "room", null, at.brightness(), at.warmth(), null, RELEVEL_FADE),
                            LightLog.Source.sensorRule(why + ", " + at.why()));
                } else if (was.look() != null) {
                    lights.restore(name, was.look(), was.byHand() ? LightLog.Source.sensorRuleBack(why) : LightLog.Source.sensorRule(why));
                }
                forget();
                log.info("{} no longer dims: {}", name, why);
            } catch (RuntimeException e) {
                undimWhy = why;
                save();
                undimNext = clock.instant().plusSeconds(RETRY_FIRST);
                log.warn("Could not bring the {} back up: {}", name.toLowerCase(), e.getMessage());
            }
            return true;
        }

        private void forget() {
            if (dim != null) {
                dim = null;
                save();
            }
        }

        /** Keeps {@link #resting} up to date: after a start too, when nobody knows who sleeps there. */
        private void rest(Instant now) {
            if (!sleeps()) {
                return;
            }
            if (heard() || !now.isBefore(loaded.plusSeconds(HEAR_FOR))) {
                lookAtLights(now);
            }
            if (resting && room.is() == Presence.Is.NOBODY && (room.left() || !now.isBefore(room.felt().plusSeconds(REST_EMPTY)))) {
                resting = false;
            }
        }

        /** What the bedroom's lights say, once they are heard: just after a start a lit room looks dark. */
        private void lookAtLights(Instant now) {
            if (darkLooked == null || Duration.between(darkLooked, now).toMillis() >= 1000) {
                darkLooked = now;
                boolean lit = anyOn(), wasOut = dimmedOut, turned = lit ? litSince == null : darkSince == null;
                Instant from = now;
                if (lit && litSince == null && darkSince == null) {
                    // Nothing was kept of it: lit since it was last changed, as the history has it.
                    long changed = lights.changedAt(name);
                    from = changed == 0 ? now : Instant.ofEpochMilli(changed);
                }
                darkSince = lit ? null : darkSince == null ? now : darkSince;
                litSince = !lit ? null : litSince == null ? from : litSince;
                dimmedOut &= !lit;
                if (turned || dimmedOut != wasOut) {
                    save();
                }
                dims(now);
            }
            boolean empty = room.is() == Presence.Is.NOBODY;
            // Too many people elsewhere to tell says nothing new of who is in here.
            if ((resting || !empty && room.why() != Presence.Why.CROWDED) && (restLooked == null || Duration.between(restLooked, now).toMillis() >= 1000)) {
                restLooked = now;
                resting = !anyOn();
            }
        }

        /**
         * Someone lost sight of is seen again without having left. The room is as they had it, so nothing is sent,
         * unless it is dark and nobody switched it off by hand (a switch-on that never got through).
         */
        private void back() {
            if (follows && !sleeps() && !anyOn() && !lights.setByHand(name)) {
                act(true, seen);
            }
        }

        /**
         * When the lights go off unless someone comes; null while they are to stay on. The wait also runs while someone may
         * still be in the room, out of sight or expected: it then ends in another look, not in the dark.
         */
        private Instant offAt() {
            if (off == null || expected != null || room == null || room.is() != Presence.Is.NOBODY) {
                return null;
            }
            Instant over = room.since() == null ? due : room.since().plusSeconds(offAfter);
            return due.isAfter(over) ? due : over;
        }

        Where where() {
            Presence.Snapshot all = presence.now();
            int people = all == null ? 0 : (int) all.people().stream().filter(p -> p.room() == area).count();
            Presence.Is is = room == null ? Presence.Is.UNKNOWN : room.is();
            return new Where(present(), room == null ? null : room.since(), off != null, lastAction, keptOn, offAt(),
                    is.name(), people, dimsTill(), presence.watch(area));
        }

        /**
         * A person says whether they are in this room: taken as read, and the light follows at once, no wait. A
         * room that does not follow is noted but left alone. Called with the lock held.
         */
        void told(Presence.InRoom next, boolean shared) {
            boolean here = next.seen();
            room = next;
            cancelOff();
            if (!follows) {
                return;
            }
            if (here) {
                if (sleeps() && resting) {
                    // They are lying in the dark: an answer is no switch.
                    return;
                }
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
        void resume(Presence.InRoom next, Instant now) {
            room = next;
            cancelOff();
            if (blind()) {
                return;
            }
            if (present()) {
                if (!sleeps() || anyOn()) {
                    act(true, "following again, someone is in it");
                }
                return;
            }
            left(now);
        }

        /** Nobody is seen in the room any more: counts down to off, from when that began. */
        private void left(Instant now) {
            if (!follows || expected != null || room.is() == Presence.Is.UNKNOWN && room.until() == null && (off != null || keptOn != null)) {
                return;
            }
            // Kept on as there were too many people to tell: the wait runs once more from now.
            Instant from = FULL.equals(keptOn) || room.since() == null ? now : room.since(), at = from.plusSeconds(offAfter);
            if (room.until() != null && room.until().isAfter(at)) {
                at = room.until();
            }
            if (room.is() == Presence.Is.NOBODY) {
                keptOn = null;
            }
            if (off != null && !due.isAfter(at)) {
                return;
            }
            cancelOff();
            waits(at, now);
            if (room.why() == Presence.Why.STILL && !now.isBefore(from.plusSeconds(offAfter))) {
                // The wait was over before a restart: it was already being kept on for them.
                keptOn = STILL;
            }
        }

        private void waits(Instant at, Instant now) {
            due = at;
            off = timer.schedule(this::offNow, Math.max(0, Duration.between(now, at).toMillis()), TimeUnit.MILLISECONDS);
        }

        /** The wait has run out: off if the room is empty now, else looked at again when it may be. */
        void offNow() {
            synchronized (Reflex.this) {
                Instant goesOff = offAt();
                off = null;
                Instant now = clock.instant();
                Presence.InRoom next = presence.look().rooms().get(area);
                if (cameIn(next)) {
                    // Someone came in this very moment: that comes first.
                    look(next, now);
                } else {
                    String before = keptOn;
                    Presence.Is was = room.is();
                    room = next;
                    keptOn = null;
                    boolean acted = false;
                    if (present() || !follows || blind()) {
                        // Someone came back, or the rule went off meanwhile, or nobody can tell: nothing to do.
                    } else if (room.why() == Presence.Why.CROWDED) {
                        keptOn = FULL;
                    } else if (room.is() != Presence.Is.NOBODY) {
                        keptOn = room.why() == Presence.Why.STILL ? STILL : null;
                        waits(room.until(), now);
                    } else if (now.isBefore(room.since().plusSeconds(offAfter))) {
                        // Someone still was felt in it until a moment ago.
                        waits(room.since().plusSeconds(offAfter), now);
                    } else {
                        // Not seen leaving, they may be lying in the bedroom after all: it stays dark until it is empty.
                        resting |= sleeps() && !room.left();
                        if (!knownOff()) {
                            act(false, "nobody seen in it for " + Duration.between(room.since(), now).toSeconds() + " s");
                            acted = true;
                        }
                    }
                    if (!acted && was == room.is() && Objects.equals(before, keptOn) && Objects.equals(goesOff, offAt())) {
                        return;
                    }
                }
            }
            tell();
        }

        void cancelOff() {
            keptOn = null;
            expected = null;
            if (off != null) {
                off.cancel(false);
                off = null;
            }
        }

        /** Switches the room's lights, logging {@code why}; false when they refused. Called with the lock held. */
        boolean act(boolean on, String why) {
            return act(on, why, 0);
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
                owes(true);
                return false;
            }
            if (!on && !heard() && clock.instant().isBefore(loaded.plusSeconds(HEAR_FOR))) {
                // Nor is it known then whether there is anything to switch off.
                retry = timer.schedule(() -> heardOff(why), HEAR_EVERY, TimeUnit.SECONDS);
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
            if (!on && heard()) {
                // Set by hand as it empties: kept, so coming back soon brings that look back.
                picked = dimmed() ? dim.byHand() ? dim.look() : null : anyOn() && lights.setByHand(name) ? lights.look(name) : null;
                pickedEmpty = picked == null ? null : !present() && room != null && room.since() != null ? room.since() : clock.instant();
            }
            try {
                // A look picked on the page while the room was dark comes first: it is the newest thing asked of it.
                boolean asked = on && lights.holds(name);
                boolean back = on && !asked && picked != null && pickedEmpty != null
                        && Duration.between(pickedEmpty, clock.instant()).toSeconds() < KEEP_PICK;
                if (back) {
                    lights.restore(name, picked, LightLog.Source.sensorRuleBack(why));
                } else {
                    // The bulbs that kept a look come on in it; the level for now is for any that kept none.
                    Level at = on ? level.apply(name) : null;
                    lights.apply(new Lights.Request(name, "room", on, at == null ? null : at.brightness(),
                            at == null ? null : at.warmth(), null, null), asked ? LightLog.Source.sensorRulePicked(why)
                            : LightLog.Source.sensorRule(at == null ? why : why + ", " + at.why()));
                }
                if (on) {
                    picked = null;
                    pickedEmpty = null;
                }
                dim = null;
                lastAction = Reflex.this.lastAction = new Action(on ? "on" : "off", clock.instant());
                save();
                log.info("{} {}: {}{}", name, on ? "on" : "off", why, back ? ", " + Lights.BACK : asked ? ", " + Lights.PICKED : "");
                return true;
            } catch (RuntimeException e) {
                log.warn("Could not switch the {} {}: {}", name.toLowerCase(), on ? "on" : "off", e.getMessage());
                if (tries < RETRIES) {
                    long delay = Math.min(RETRY_MOST, (long) RETRY_FIRST << tries);
                    retry = timer.schedule(() -> again(on, why, tries + 1), delay, TimeUnit.SECONDS);
                    owes(on);
                }
                return false;
            }
        }

        private void owes(boolean on) {
            if (owesOn != on) {
                owesOn = on;
                save();
            }
        }

        void cancelRetry() {
            owes(false);
            letGo();
        }

        /** Stops the timer for a switch the lights refused; the room is still owed it. */
        void letGo() {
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

        /** The same for an empty room: once its lights are heard, off only if one of them is on. */
        private void heardOff(String why) {
            synchronized (Reflex.this) {
                retry = null;
                if (!follows || room == null || present() || blind() || knownOff() || !act(false, why)) {
                    return;
                }
            }
            tell();
        }

        private void again(boolean on, String why, int tries) {
            synchronized (Reflex.this) {
                retry = null;
                if (!follows || room == null || present() != on || (!on && (blind() || knownOff()))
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
         * Leaves the room's dark bulbs holding what it will come on in: the look picked on the page while it was dark,
         * or the one picked by hand that coming back brings back, while that is kept and is one white look; else the
         * level for now.
         */
        void ready(Instant now) {
            if (!follows || !knownOff()
                    || lastAction != null && now.isBefore(lastAction.at().plusSeconds(READY_AFTER))
                    || readied != null && readiedAfter == lastAction && now.isBefore(readied.plusSeconds(READY_GAP))) {
                return;
            }
            int[] look;
            if (lights.holds(name)) {
                // Picked on the page while it was dark: that is what it comes on in, colours and all.
                look = lights.heldWhite(name);
            } else if (picked != null && pickedEmpty != null && Duration.between(pickedEmpty, now).toSeconds() < KEEP_PICK) {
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
    public Reflex(Presence presence, Lights lights, ObjectMapper json, @Value("${home.reflex.file:data/reflex.json}") String file) {
        this(presence, lights, json, file, daemon(), Clock.systemUTC());
    }

    Reflex(Presence presence, Lights lights, ObjectMapper json, String file, ScheduledExecutorService timer, Clock clock) {
        this.presence = presence;
        this.lights = lights;
        this.json = json;
        this.file = file.isBlank() ? null : Path.of(file);
        this.timer = timer;
        this.clock = clock;
        // Many walk past the living room's line without going in, so it does not light ahead until asked to.
        this.zones = List.of(
                new Zone(ROOM, FloorPlan.Room.LIVING_ROOM, true, false, "someone is in the room"),
                new Zone(KITCHEN, FloorPlan.Room.KITCHEN, true, true, "someone is in the kitchen"),
                new Zone(BEDROOM, FloorPlan.Room.BEDROOM, false, true, "someone is in the bedroom"));
        load();
        // In a room that follows, a scene or a colour picked on the page lights nothing: only its lit bulbs change.
        lights.followedBy(room -> zones.stream().anyMatch(z -> z.follows && z.name.equals(room)));
        presence.listen(this::look);
    }

    private static ScheduledExecutorService daemon() {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "reflex");
            t.setDaemon(true);
            return t;
        });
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
                if (z.dimmed()) {
                    log.info("{} left as it is for {}: it is dimming to off", z.name, at.why());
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
        save();
        zones.forEach(Zone::cancelOff);
        zones.forEach(Zone::letGo);
    }

    @Override
    public synchronized void take() {
        zones.forEach(z -> {
            z.room = null;
            z.resting = z.sleeps();
            z.dimNext = z.darkLooked = z.restLooked = null;
        });
        load();
    }

    /** Whether each room follows the sensors, by its name. */
    private Map<String, Boolean> auto() {
        return each(z -> z.follows);
    }

    private Map<String, Boolean> each(Function<Zone, Boolean> says) {
        Map<String, Boolean> rooms = new LinkedHashMap<>();
        zones.forEach(z -> rooms.put(z.name, says.apply(z)));
        return rooms;
    }

    public synchronized State state() {
        Map<String, Where> rooms = new LinkedHashMap<>();
        zones.forEach(z -> rooms.put(z.name, z.where()));
        Zone living = zone(ROOM);
        Where there = rooms.get(ROOM);
        return new State(living.follows, zone(KITCHEN).follows, offAfter, there.watch().sensorOnline(), there.present(), there.since(),
                lastAction, living.keptOn, auto(), each(z -> z.ahead), rooms);
    }

    /** Whether the rooms can be gone by: not in the first moments after a restart, while where everyone was is still worked out. */
    public boolean known() {
        return presence.known();
    }

    /** Called after the state changes, from whichever thread saw it. */
    public void listen(Runnable onChange) {
        listeners.add(onChange);
    }

    /** Whether each room follows the sensor, and nothing more. */
    public synchronized Following following() {
        return new Following(zone(ROOM).follows, zone(KITCHEN).follows, auto());
    }

    public void apply(Request r) {
        if (r.offAfter() != null) {
            offAfter(r.offAfter());
        }
        if (r.ahead() != null) {
            ahead(r.room(), r.ahead());
        }
        if (r.follow() == null && (r.offAfter() != null || r.ahead() != null)) {
            return;
        }
        String room = r.room() == null ? ROOM : r.room();
        boolean all = ALL.equals(room);
        if (!all && !ROOMS.contains(room)) {
            throw new Refused("Only the living room, the kitchen and the bedroom can follow the sensor");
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
                    z.resume(presence.now().rooms().get(z.area), clock.instant());
                }
                changed.add(z.name.toLowerCase());
            }
            if (changed.isEmpty()) {
                return;
            }
            boolean one = changed.size() == 1;
            log.info("The {} {} the sensor", String.join(", ", changed),
                r.follow() ? (one ? "now follows" : "now follow") : (one ? "no longer follows" : "no longer follow"));
            save();
        }
        tell();
    }

    private void ahead(String room, boolean on) {
        if (room == null || !ROOMS.contains(room)) {
            throw new Refused("Say which room lights as someone walks up to it");
        }
        synchronized (this) {
            Zone z = zone(room);
            if (on == z.ahead) {
                return;
            }
            z.ahead = on;
            log.info("The {} now lights {}", room.toLowerCase(), on ? "as someone walks up to it" : "once someone is in it");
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
            Map<FloorPlan.Room, Presence.InRoom> rooms = presence.told(room).rooms();
            // The living room's end that the kitchen shares is in both.
            zones.forEach(z -> z.told(rooms.get(z.area), z.area != room));
        }
        tell();
    }

    /** Something was heard of where people are: every room is looked at again. */
    private void look() {
        synchronized (this) {
            if (!presence.known()) {
                // Where everyone was before a restart is still being worked out: the lights stay as they are.
                return;
            }
            Presence.Snapshot home = presence.now();
            Instant now = clock.instant();
            boolean changed = false;
            for (Zone z : zones) {
                changed |= z.look(home.rooms().get(z.area), now);
            }
            if (home.settled()) {
                keepReady();
            }
            if (!changed) {
                return;
            }
        }
        tell();
    }

    private void tell() {
        listeners.forEach(Runnable::run);
    }

    private void load() {
        loaded = clock.instant();
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            JsonNode n = json.readTree(Files.readString(file, StandardCharsets.UTF_8));
            zone(ROOM).follows = n.path("follow").asBoolean(true);
            zone(KITCHEN).follows = n.path("kitchen").asBoolean(true);
            zone(BEDROOM).follows = n.path("bedroom").asBoolean(false);
            // One switch for every room until 2026-12-29, never used: a file from then says nothing of a room.
            zones.forEach(z -> z.ahead = n.path("ahead").path(z.name).asBoolean(z.aheadAtFirst));
            offAfter = Math.max(MIN_OFF_AFTER, Math.min(MAX_OFF_AFTER, n.path("offAfter").asInt(DEFAULT_OFF_AFTER)));
            // How a bedroom that was dimming looked before: getting up still brings that back.
            JsonNode d = n.path("dim");
            zone(BEDROOM).undimWhy = d.path("undim").asString(null);
            zone(BEDROOM).undimNext = loaded;
            zone(BEDROOM).dim = !d.hasNonNull("look") ? null : new Dim(Instant.EPOCH, Instant.EPOCH, Map.of(), d.path("changed").asLong(),
                    json.treeToValue(d.get("look"), Lights.Look.class), d.path("byHand").asBoolean());
            // What the rule last did in each room, so a deploy's new copy still knows which rooms it lit: the level
            // for the evening reaches only those.
            for (Zone z : zones) {
                JsonNode a = n.path("rooms").path(z.name);
                z.owesOn = a.path("owesOn").asBoolean(false);
                z.dimmedOut = a.path("dimmedOut").asBoolean(false);
                z.litSince = instant(a, "litSince");
                z.darkSince = instant(a, "darkSince");
                z.notAhead.clear();
                for (Map.Entry<String, JsonNode> from : a.path("notAhead").properties()) {
                    z.notAhead.put(FloorPlan.Room.valueOf(from.getKey()), Instant.parse(from.getValue().asString()));
                }
                Instant until = instant(a, "expectedUntil");
                if (until != null && until.isAfter(loaded)) {
                    z.expected = new Presence.Coming(FloorPlan.Room.valueOf(a.path("expectedFrom").asString()), until);
                    z.due = until;
                    z.off = timer.schedule(z::nobodyCame, Duration.between(loaded, until).toMillis(), TimeUnit.MILLISECONDS);
                }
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
        } catch (IOException | JacksonException | java.time.format.DateTimeParseException | IllegalArgumentException e) {
            log.warn("Could not read {}; the living room and the kitchen follow the sensor as usual: {}", file, e.getMessage());
        }
    }

    private static Instant instant(JsonNode n, String field) {
        return n.hasNonNull(field) ? Instant.parse(n.get(field).asString()) : null;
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
                Map<String, Object> room = new LinkedHashMap<>();
                // What a restart must not lose and neither the lights nor the recordings can tell.
                if (z.owesOn) {
                    room.put("owesOn", true);
                }
                if (z.dimmedOut) {
                    room.put("dimmedOut", true);
                }
                if (z.litSince != null) {
                    room.put("litSince", z.litSince.toString());
                }
                if (z.darkSince != null) {
                    room.put("darkSince", z.darkSince.toString());
                }
                if (!z.notAhead.isEmpty()) {
                    Map<String, String> not = new LinkedHashMap<>();
                    z.notAhead.forEach((from, until) -> not.put(from.name(), until.toString()));
                    room.put("notAhead", not);
                }
                if (z.expected != null) {
                    room.put("expectedFrom", z.expected.from().name());
                    room.put("expectedUntil", z.due.toString());
                }
                if (z.lastAction != null) {
                    room.put("did", z.lastAction.did());
                    room.put("at", z.lastAction.at().toString());
                    if (z.picked != null && z.pickedEmpty != null) {
                        // How it was set by hand, so a deploy's new copy still brings it back.
                        room.put("picked", z.picked);
                        room.put("pickedEmpty", z.pickedEmpty.toString());
                    }
                }
                if (!room.isEmpty()) {
                    rooms.put(z.name, room);
                }
            }
            Map<String, Object> all = new LinkedHashMap<>(Map.of("follow", zone(ROOM).follows, "kitchen", zone(KITCHEN).follows,
                    "bedroom", zone(BEDROOM).follows, "offAfter", offAfter, "ahead", each(z -> z.ahead), "rooms", rooms));
            Dim dim = zone(BEDROOM).dim;
            if (dim != null && dim.look() != null) {
                Map<String, Object> kept = new LinkedHashMap<>(Map.of("look", dim.look(), "changed", dim.changed(), "byHand", dim.byHand()));
                if (zone(BEDROOM).undimWhy != null) {
                    kept.put("undim", zone(BEDROOM).undimWhy);
                }
                all.put("dim", kept);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, json.writeValueAsString(all), StandardCharsets.UTF_8);
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.warn("Could not keep the policy in {}: {}", file, e.getMessage());
        }
    }
}
