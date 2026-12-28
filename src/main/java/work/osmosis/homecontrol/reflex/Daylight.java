package work.osmosis.homecontrol.reflex;

import work.osmosis.homecontrol.home.Home;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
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
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.LightLog;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.Sensors;

/**
 * The lamps follow the time of day: the most light by day, a bit less in the evening, and at night just enough to
 * find the way without waking up. Three parts ({@link Part}): the day runs from sunrise until sunset or a fixed
 * earliest evening ({@link #EVENING_FROM}, 17:00), whichever is later; the evening from
 * then until bedtime ({@link #BEDTIME}, midnight); the night from bedtime until sunrise. A room the lights rule switches
 * on comes on at the part's level ({@link #level}): full by day, the evening's share, the night's share at the
 * warmest. When the day turns to evening, a living room this rule is keeping lit dims to the evening's level; at
 * bedtime every room the lights rule lit dims to the night's, slowly, rather than staying bright until it next
 * comes on.
 *
 * <p>By day, the living room's lamps make up for the daylight it is missing: the
 * brightest the sensor has held for a whole daytime minute ({@link Sun}) in the days kept is a full room, and the
 * lamps give the share of it the daylight does not, {@code (brightest - now) / brightest}. Dark outside, they go to
 * full; at the brightest light of the week, to their lowest.
 *
 * <p>The room is kept at a chosen share of that brightest, the aim ({@link #AIM}% until another is picked). That
 * share of the daylight missing is only the first move; from there the lamps go up or down until the sensor reads
 * the aim, since it sees the lamps as well as the daylight. Each move waits {@link #SETTLE} for
 * the sensor to see the last, is half the shortfall's share of full (at least {@link #STEP}, at most {@link #MOST}),
 * and stops within {@link #NEAR} of the aim. Short of it at full, or past it at their lowest, they stay there. Only the living room, only while someone is in it and its lamps are on: this never
 * switches a lamp on or off, the lights rule does that.
 *
 * <p>Each move is a short fade, and a cloud does not set them flickering. The moment the lamps are changed by anything else (a switch-off, a scene, a
 * brightness picked on the page) it lets go, and leaves them alone until the room has emptied: a choice made by
 * hand stands for as long as the person who made it is in the room.
 */
@Service
public class Daylight implements Handover {

    private static final Logger log = LoggerFactory.getLogger(Daylight.class);
    /** Brightness runs from 1 to this, as the bulbs take it. */
    static final int FULL = 254;
    /** The smallest move made: 5% of full. */
    static final int STEP = 13;
    /** The biggest move made towards the aim: a quarter of full. */
    static final int MOST = 64;
    /** Within this share of the aim, or this many lux (the sensor reads in tenths at night), the room counts as there. */
    static final double NEAR = 0.08, NEAR_LUX = 0.2;
    /** The share of the brightest the room is kept at, in percent, until another is picked on the page. */
    static final int AIM = 75;
    static final int LOWEST_AIM = 10, HIGHEST_AIM = 100;
    /** How long after a move the bulbs may still report something in between, and the sensor still see the change. */
    static final Duration SETTLE = Duration.ofSeconds(10);
    /** How far a bulb may read from what was sent and still be taken as unchanged (the bulbs round). */
    static final int SLACK = 3;
    /** How often the brightest minute is worked out again: it reads the whole week. */
    static final Duration BRIGHTEST_EVERY = Duration.ofMinutes(1);
    static final Double FADE = 2.0;
    /** How old the daylight a room comes on by may be: the sensor reads every few seconds. */
    static final Duration ARRIVAL_FOR = Duration.ofMinutes(1);
    /** The dimming to the evening's level at the turn of the day is slow enough to go unnoticed. */
    static final Double EVENING_FADE = 30.0;
    /** The evening's and the night's share of full, in percent, until others are picked on the page. */
    static final int EVENING = 50, NIGHT = 5;
    static final int LOWEST_LEVEL = 1, HIGHEST_LEVEL = 100;
    /** Minutes after midnight the evening starts at the earliest and the night starts (bedtime). */
    static final int EVENING_FROM = 17 * 60, BEDTIME = 0;
    static final int DAY_MINUTES = 24 * 60, NOON = 12 * 60;
    /** How warm the lamps come on, in mireds: a plain white by day, warmer in the evening, the warmest at night. */
    static final int DAY_WARMTH = 366, EVENING_WARMTH = 447, NIGHT_WARMTH = 500;

    /** The parts of the day, each with its own level. */
    public enum Part {
        DAY, EVENING, NIGHT
    }

    /**
     * The plan: the day's share of the brightest, the evening's and the night's share of full, the minute
     * the evening starts at the earliest (0: at sunset) and bedtime, after midnight; and the part it is now, which
     * the page only reads. A field left out of a change stays as it is.
     */
    public record Plan(Integer day, Integer evening, Integer night, Integer eveningFrom, Integer bedtime, Part part) {
    }

    /** An aim that was refused, with the reason the page shows. */
    public static class Refused extends RuntimeException {
        Refused(String reason) {
            super(reason);
        }
    }

    private final Sensors sensors;
    private final Lights lights;
    private final Reflex reflex;
    private final History history;
    private final Supplier<Instant> clock;
    private Standby standby = Standby.alone();

    /** What this last set the lamps to, and when; null while it has not set them since the room filled. */
    private Integer set;
    private Instant setAt;
    /** True once the lamps were changed by hand, until the room empties. */
    private boolean handsOff;
    /**
     * The level the living room would come on at by day, worked out from the daylight while it stands empty and dark,
     * and when; and the level it last came on at this way, and when, for the first move to start from.
     */
    private Integer arrival, cameOnWith;
    private Instant arrivalAt, cameOnAt;
    private final Sun sun;
    private final Path file;
    private final ObjectMapper json = new ObjectMapper();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private int aim = AIM;
    /** Whether the living room followed the sensor at the last reading. */
    private boolean followed = true;
    private int evening = EVENING, night = NIGHT, eveningFrom = EVENING_FROM, bedtime = BEDTIME;
    /** The part of the day at the last reading; null before the first. */
    private Part lastPart;
    /** The brightest daytime minute, worked out again every {@link #BRIGHTEST_EVERY}. */
    private Float brightestDay;
    private Instant brightestAt;

    @Autowired
    public Daylight(Sensors sensors, Lights lights, Reflex reflex, History history, Sun sun,
                    @Value("${home.daylight.file:data/daylight.json}") String file, Standby standby) {
        this(sensors, lights, reflex, history, sun, file.isBlank() ? null : Path.of(file), Instant::now);
        this.standby = standby;
    }

    Daylight(Sensors sensors, Lights lights, Reflex reflex, History history, Sun sun, Path file, Supplier<Instant> clock) {
        this.sun = sun;
        this.file = file;
        load();
        this.sensors = sensors;
        this.lights = lights;
        this.reflex = reflex;
        this.history = history;
        this.clock = clock;
        reflex.levelBy(this::arrival);
        reflex.readyBy(this::expected);
        sensors.watch(this::onReading);
    }

    /** The other copy may have moved the lamps: start over as if the room had just filled. */
    @Override
    public synchronized void take() {
        set = null;
        setAt = null;
        handsOff = false;
        lastPart = null;
        followed = true;
        arrival = null;
        cameOnWith = null;
        load();
    }

    public synchronized Plan plan() {
        return new Plan(aim, evening, night, eveningFrom, bedtime, part(clock.get()));
    }

    /**
     * The most light the sensor held for a whole daytime minute in the days kept, as the lamps go by it: worked out
     * at most once a {@link #BRIGHTEST_EVERY}, so a page asking for it never waits for the week to be read again.
     */
    public synchronized Float brightestDay() {
        return brightest(clock.get());
    }

    /** Called whenever the plan changes, and when the part of the day turns. */
    public void listen(Runnable listener) {
        listeners.add(listener);
    }

    /** Changes the fields given; a room the lights rule lit takes a new level for now at once, the rest when they come on. */
    public void setPlan(Plan next) {
        check(next.day(), LOWEST_AIM, HIGHEST_AIM, "The day's aim lies between " + LOWEST_AIM + "% and " + HIGHEST_AIM + "% of the brightest");
        check(next.evening(), LOWEST_LEVEL, HIGHEST_LEVEL, "The evening's level lies between " + LOWEST_LEVEL + "% and " + HIGHEST_LEVEL + "%");
        check(next.night(), LOWEST_LEVEL, HIGHEST_LEVEL, "The night's level lies between " + LOWEST_LEVEL + "% and " + HIGHEST_LEVEL + "%");
        check(next.eveningFrom(), 0, DAY_MINUTES - 1, "Pick a time of day for the evening to start");
        check(next.bedtime(), 0, DAY_MINUTES - 1, "Pick a time of day for bedtime");
        if (next.eveningFrom() != null && next.eveningFrom() != 0 && next.eveningFrom() < NOON) {
            throw new Refused("The evening starts in the afternoon, or at sunset");
        }
        Reflex.Level was, now;
        synchronized (this) {
            Plan before = plan();
            was = level(clock.get());
            if (next.day() != null) { aim = next.day(); }
            if (next.evening() != null) { evening = next.evening(); }
            if (next.night() != null) { night = next.night(); }
            if (next.eveningFrom() != null) { eveningFrom = next.eveningFrom(); }
            if (next.bedtime() != null) { bedtime = next.bedtime(); }
            Plan after = plan();
            if (!after.equals(before)) {
                log.info("Lamps now: {}% of the brightest by day, {}% in the evening, {}% at night", aim, evening, night);
                save();
            }
            now = level(clock.get());
        }
        // Outside this lock: the rule takes its own, and it is always taken before this one.
        if (standby.active() && (was.brightness() != now.brightness() || was.warmth() != now.warmth())) {
            reflex.relevel(now);
        }
        listeners.forEach(Runnable::run);
    }

    private static void check(Integer v, int low, int high, String reason) {
        if (v != null && (v < low || v > high)) {
            throw new Refused(reason);
        }
    }

    /**
     * The part of the day at {@code at}: day while the sun is up, and on after sunset until the evening's earliest
     * start; night from bedtime until sunrise; evening in between.
     */
    synchronized Part part(Instant at) {
        int m = minuteOfDay(at);
        if (sun.isDay(at) || (m >= NOON && m < eveningFrom)) {
            return Part.DAY;
        }
        boolean night = bedtime < NOON ? m >= bedtime && m < NOON : m >= bedtime || m < NOON;
        return night ? Part.NIGHT : Part.EVENING;
    }

    static int minuteOfDay(Instant at) {
        ZonedDateTime t = at.atZone(Home.zoneId());
        return t.getHour() * 60 + t.getMinute();
    }

    /** The level a room the lights rule switches on comes on at, now. */
    synchronized Reflex.Level level(Instant at) {
        return switch (part(at)) {
            case DAY -> new Reflex.Level(FULL, DAY_WARMTH, "full for the day");
            case EVENING -> new Reflex.Level(share(evening), EVENING_WARMTH, evening + "% for the evening");
            case NIGHT -> new Reflex.Level(share(night), NIGHT_WARMTH, night + "% for the night");
        };
    }

    /**
     * The level {@code room} comes on at, now: by day the living room comes on straight at the share of the aim the
     * daylight is missing, rather than at full and dimmed a moment later; otherwise as {@link #level} says.
     */
    synchronized Reflex.Level arrival(String room) {
        Instant now = clock.get();
        Reflex.Level l = level(now);
        if (!Reflex.ROOM.equals(room) || part(now) != Part.DAY || arrival == null || arrivalAt == null
                || now.isAfter(arrivalAt.plus(ARRIVAL_FOR))) {
            return l;
        }
        cameOnWith = arrival;
        cameOnAt = now;
        return new Reflex.Level(arrival, l.warmth(), Math.round(arrival * 100.0 / FULL) + "% for the daylight");
    }

    /** The level {@link #arrival} would give {@code room} now, only looked at: the room is not coming on. */
    synchronized Reflex.Level expected(String room) {
        Instant now = clock.get();
        Reflex.Level l = level(now);
        if (!Reflex.ROOM.equals(room) || part(now) != Part.DAY || arrival == null || arrivalAt == null
                || now.isAfter(arrivalAt.plus(ARRIVAL_FOR))) {
            return l;
        }
        return new Reflex.Level(arrival, l.warmth(), Math.round(arrival * 100.0 / FULL) + "% for the daylight");
    }

    static int share(int percent) {
        return (int) Math.max(1, Math.min(FULL, Math.round(FULL * percent / 100.0)));
    }

    synchronized boolean handsOff() {
        return handsOff;
    }

    void onReading() {
        if (!standby.active()) {
            return;
        }
        Sensors.Summary s = sensors.summary();
        if (s == null || !s.online() || !reflex.known()) {
            return;
        }
        Reflex.State state = reflex.state();
        Reflex.Where room = state.rooms().get(Reflex.ROOM);
        boolean turned;
        Part part;
        Reflex.Level level;
        synchronized (this) {
            Integer wasSet = set;
            boolean wasOff = handsOff, wasFollowed = followed;
            Part wasPart = lastPart;
            turned = decide(s, state, room);
            if (!java.util.Objects.equals(wasSet, set) || wasOff != handsOff || wasFollowed != followed || wasPart != lastPart) {
                save();
            }
            part = lastPart;
            level = level(clock.get());
        }
        if (turned) {
            // Outside this lock, as in setPlan: bedtime dims every room the rule keeps lit, not just the next to come on.
            if (part == Part.NIGHT) {
                reflex.relevel(level, EVENING_FADE);
            }
            listeners.forEach(Runnable::run);
        }
    }

    /** Called with the lock held; true when the part of the day turned. */
    private boolean decide(Sensors.Summary s, Reflex.State state, Reflex.Where room) {
        Instant now = clock.get();
        Part part = part(now);
        Part was = lastPart;
        lastPart = part;
        boolean turned = was != null && was != part;
        if (!state.follow()) {
            followed = false;
        } else if (!followed) {
            // The rule was switched back on: start over as if the room had just filled, choices made by hand included.
            followed = true;
            set = null;
            setAt = null;
            handsOff = false;
        }
        {
            if (room == null || !room.present()) {
                if (set != null || handsOff) {
                    log.info("Living room empty: the lamps follow the daylight again when someone is back");
                }
                set = null;
                setAt = null;
                handsOff = false;
                ready(now, part, state, s);
                return turned;
            }
            if (set == null && cameOnWith != null) {
                // It came on at the daylight's level just now: that was the first move, and the next starts from it.
                if (!now.isAfter(cameOnAt.plus(SETTLE))) {
                    set = cameOnWith;
                    setAt = cameOnAt;
                }
                cameOnWith = null;
                cameOnAt = null;
            }
            if (handsOff || !state.follow() || s.light() == null) {
                return turned;
            }
            List<Light> lamps = lamps();
            if (lamps.isEmpty() || lamps.stream().anyMatch(l -> l.on() == null && !Boolean.FALSE.equals(l.online()))) {
                // Not heard yet, just after a start: that is no change by hand.
                return turned;
            }
            boolean settled = setAt == null || !now.isBefore(setAt.plus(SETTLE));
            if (set != null && settled && lamps.stream().anyMatch(l -> !Boolean.TRUE.equals(l.on())
                    || l.brightness() == null || Math.abs(l.brightness() - set) > SLACK)) {
                handsOff = true;
                log.info("Living room lamps changed by hand: left alone until the room empties");
                return turned;
            }
            if (lamps.stream().anyMatch(l -> !Boolean.TRUE.equals(l.on()))) {
                // Not on (or not all on): the lights rule switches them, not this.
                return turned;
            }
            if (part != Part.DAY) {
                // Evening and night keep a fixed level; only the turn from day to evening dims a room kept lit.
                set = null;
                setAt = null;
                if (was == Part.DAY && part == Part.EVENING) {
                    toEvening();
                }
                return turned;
            }
            if (!settled) {
                return turned;
            }
            Float max = brightest(now);
            if (max == null || max <= 0) {
                return turned;
            }
            double goal = max * aim / 100.0;
            // The first move is the share of the aim the daylight is missing; from there, towards the aim as read.
            int target = set == null ? target(goal, s.light()) : towards(set, goal, s.light());
            if (set != null && target == set) {
                return turned;
            }
            if (lights.setByHand(Reflex.ROOM)) {
                // A scene or a level picked by hand (one the brightness check above can miss, as a scene keeps the
                // same brightness): the daylight leaves it alone too, until the room empties.
                handsOff = true;
                log.info("Living room lamps set by hand: left alone until the room empties");
                return turned;
            }
            try {
                String why = "Living room lamps to " + Math.round(target * 100.0 / FULL) + "% (" + Math.round(s.light())
                        + " lux now, aiming for " + Math.round(goal) + ": " + aim + "% of the brightest daytime "
                        + Math.round(max) + ")";
                lights.apply(new Lights.Request(Reflex.ROOM, "room", null, target, null, null, FADE), LightLog.Source.daylight(why));
                set = target;
                setAt = now;
                log.info(why);
            } catch (RuntimeException e) {
                log.warn("Could not set the living room's brightness: {}", e.getMessage());
            }
        }
        return turned;
    }

    /**
     * Called with the lock held, while the living room is empty: by day, with its lamps all off, the sensor reads
     * the daylight alone, and that gives the level the room comes on at next.
     */
    private void ready(Instant now, Part part, Reflex.State state, Sensors.Summary s) {
        arrival = null;
        arrivalAt = null;
        if (part != Part.DAY || !state.follow() || s.light() == null) {
            return;
        }
        List<Light> lamps = lamps();
        if (lamps.isEmpty() || lamps.stream().anyMatch(l -> !Boolean.FALSE.equals(l.on()))) {
            return;
        }
        Float max = brightest(now);
        if (max == null || max <= 0) {
            return;
        }
        arrival = target(max * aim / 100.0, s.light());
        arrivalAt = now;
    }

    /** Called with the lock held: the day is over, and the living room goes down to the evening's level, slowly. */
    private void toEvening() {
        if (lights.setByHand(Reflex.ROOM)) {
            log.info("Living room lamps left as they are for the evening: set by hand");
            return;
        }
        Reflex.Level l = level(clock.get());
        String why = "Living room lamps to " + evening + "% for the evening";
        try {
            lights.apply(new Lights.Request(Reflex.ROOM, "room", null, l.brightness(), l.warmth(), null, EVENING_FADE),
                    LightLog.Source.daylight(why));
            log.info(why);
        } catch (RuntimeException e) {
            log.warn("Could not dim the living room for the evening: {}", e.getMessage());
        }
    }

    /** The share of full the daylight is missing, as the bulbs take it: never off, the lights rule does that. */
    static int target(double brightest, double now) {
        double share = (brightest - now) / brightest;
        return (int) Math.max(1, Math.min(FULL, Math.round(FULL * share)));
    }

    /**
     * The next move from {@code at} towards {@code goal} lux with {@code now} lux read: none within {@link #NEAR} of
     * it (or {@link #NEAR_LUX}), else half the shortfall's share of full, at least {@link #STEP} and at most {@link #MOST}, never off.
     */
    static int towards(int at, double goal, double now) {
        double off = (goal - now) / goal;
        if (Math.abs(off) <= NEAR || Math.abs(goal - now) <= NEAR_LUX) {
            return at;
        }
        int move = (int) Math.max(STEP, Math.min(MOST, Math.round(Math.abs(off) * FULL / 2)));
        return Math.max(1, Math.min(FULL, at + (off > 0 ? move : -move)));
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            JsonNode n = json.readTree(Files.readString(file, StandardCharsets.UTF_8));
            aim = within(n.path("aimPercent").asInt(AIM), LOWEST_AIM, HIGHEST_AIM, AIM);
            evening = within(n.path("eveningPercent").asInt(EVENING), LOWEST_LEVEL, HIGHEST_LEVEL, EVENING);
            night = within(n.path("nightPercent").asInt(NIGHT), LOWEST_LEVEL, HIGHEST_LEVEL, NIGHT);
            eveningFrom = within(n.path("eveningFrom").asInt(EVENING_FROM), 0, DAY_MINUTES - 1, EVENING_FROM);
            bedtime = within(n.path("bedtime").asInt(BEDTIME), 0, DAY_MINUTES - 1, BEDTIME);
            JsonNode k = n.path("now");
            set = k.path("set").isNumber() ? (Integer) k.path("set").asInt() : null;
            setAt = k.path("setAt").isString() ? Instant.parse(k.path("setAt").asString()) : null;
            handsOff = k.path("handsOff").asBoolean(false);
            followed = k.path("followed").asBoolean(true);
            lastPart = k.path("part").isString() ? Part.valueOf(k.path("part").asString()) : null;
        } catch (IOException | JacksonException | java.time.format.DateTimeParseException | IllegalArgumentException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
        }
    }

    private static int within(int v, int low, int high, int otherwise) {
        return v < low || v > high ? otherwise : v;
    }

    /** Called with the lock held. */
    private void save() {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            // What the lamps were last set to and why they are left alone: a restart goes on from there.
            Map<String, Object> now = new java.util.LinkedHashMap<>(Map.of("handsOff", handsOff, "followed", followed));
            if (set != null) {
                now.put("set", set);
            }
            if (setAt != null) {
                now.put("setAt", setAt.toString());
            }
            if (lastPart != null) {
                now.put("part", lastPart.name());
            }
            Files.writeString(tmp, json.writeValueAsString(Map.of("aimPercent", aim, "eveningPercent", evening, "nightPercent", night,
                    "eveningFrom", eveningFrom, "bedtime", bedtime, "now", now)), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the lamps' plan in {}: {}", file, e.getMessage());
        }
    }

    /** The living room's bulbs that can dim, as last heard. */
    private List<Light> lamps() {
        Lights.View v = lights.view();
        Room room = v.rooms().stream().filter(r -> r.name().equals(Reflex.ROOM)).findFirst().orElse(null);
        if (room == null) {
            return List.of();
        }
        return v.lights().stream().filter(l -> room.lights().contains(l.name()) && l.canDim()).toList();
    }

    /** Called with the lock held. */
    private Float brightest(Instant now) {
        if (brightestAt == null || !now.isBefore(brightestAt.plus(BRIGHTEST_EVERY))) {
            brightestDay = history.heldMax(History.Air.LIGHT, sun::isDay);
            brightestAt = now;
        }
        return brightestDay;
    }
}
