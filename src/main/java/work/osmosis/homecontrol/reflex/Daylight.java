package work.osmosis.homecontrol.reflex;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.home.Home;

/**
 * The lamps follow the time of day: the most light by day, a bit less in the evening, and at night just enough to
 * find the way without waking up. Three parts ({@link Part}): the day runs from sunrise until sunset or a fixed
 * earliest evening ({@link #EVENING_FROM}, 17:00), whichever is later; the evening from
 * then until bedtime ({@link #BEDTIME}, midnight); the night from bedtime until sunrise. A room the lights rule switches
 * on comes on at the part's level ({@link #level}), each a share of full picked on the page, the night's at the warmest.
 * When the evening or the night starts, every room the lights rule lit dims to the new level, slowly, rather than
 * staying bright until it next comes on. A room set by hand is left alone ({@link Reflex#relevel}).
 */
@Service
public class Daylight implements Handover {

    private static final Logger log = LoggerFactory.getLogger(Daylight.class);
    /** Brightness runs from 1 to this, as the bulbs take it. */
    static final int FULL = 254;
    /** The dimming at the turn of the day is slow enough to go unnoticed. */
    static final double TURN_FADE = 30.0;
    /** Each part's share of full, in percent, until others are picked on the page. */
    static final int DAY = 100, EVENING = 50, NIGHT = 5;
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
     * The plan: each part's share of full, the minute
     * the evening starts at the earliest (0: at sunset) and bedtime, after midnight; and the part it is now, which
     * the page only reads. A field left out of a change stays as it is.
     */
    public record Plan(Integer day, Integer evening, Integer night, Integer eveningFrom, Integer bedtime, Part part) {
    }

    /** A plan that was refused, with the reason the page shows. */
    public static class Refused extends RuntimeException {
        Refused(String reason) {
            super(reason);
        }
    }

    private final Reflex reflex;
    private final Supplier<Instant> clock;
    private Standby standby = Standby.alone();
    private final Sun sun;
    private final Path file;
    private final ObjectMapper json = new ObjectMapper();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private int day = DAY, evening = EVENING, night = NIGHT, eveningFrom = EVENING_FROM, bedtime = BEDTIME;
    /** The part of the day when last looked at; null before the first time. Kept, so a turn during a restart is not missed. */
    private Part lastPart;

    @Autowired
    public Daylight(Reflex reflex, Sun sun, @Value("${home.daylight.file:data/daylight.json}") String file, Standby standby) {
        this(reflex, sun, file.isBlank() ? null : Path.of(file), Instant::now);
        this.standby = standby;
    }

    Daylight(Reflex reflex, Sun sun, Path file, Supplier<Instant> clock) {
        this.reflex = reflex;
        this.sun = sun;
        this.file = file;
        this.clock = clock;
        load();
        reflex.levelBy(room -> level(clock.get()));
    }

    /** The other copy may have changed the plan, or seen the day turn. */
    @Override
    public synchronized void take() {
        load();
    }

    public synchronized Plan plan() {
        return new Plan(day, evening, night, eveningFrom, bedtime, part(clock.get()));
    }

    /** Called whenever the plan changes, and when the part of the day turns. */
    public void listen(Runnable listener) {
        listeners.add(listener);
    }

    /** Changes the fields given; a room the lights rule lit takes a new level for now at once, the rest when they come on. */
    public void setPlan(Plan next) {
        check(next.day(), LOWEST_LEVEL, HIGHEST_LEVEL, "The day's level lies between " + LOWEST_LEVEL + "% and " + HIGHEST_LEVEL + "%");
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
            if (next.day() != null) { day = next.day(); }
            if (next.evening() != null) { evening = next.evening(); }
            if (next.night() != null) { night = next.night(); }
            if (next.eveningFrom() != null) { eveningFrom = next.eveningFrom(); }
            if (next.bedtime() != null) { bedtime = next.bedtime(); }
            Plan after = plan();
            if (!after.equals(before)) {
                log.info("Lamps now: {}% by day, {}% in the evening, {}% at night", day, evening, night);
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
            case DAY -> new Reflex.Level(share(day), DAY_WARMTH, day == 100 ? "full for the day" : day + "% for the day");
            case EVENING -> new Reflex.Level(share(evening), EVENING_WARMTH, evening + "% for the evening");
            case NIGHT -> new Reflex.Level(share(night), NIGHT_WARMTH, night + "% for the night");
        };
    }

    static int share(int percent) {
        return (int) Math.max(1, Math.min(FULL, Math.round(FULL * percent / 100.0)));
    }

    /** Whether the day has turned: the rooms the rule keeps lit go to the new part's level as the evening or the night starts. */
    @Scheduled(fixedRate = 1000)
    void look() {
        if (!standby.active() || !reflex.known()) {
            return;
        }
        Part part;
        Reflex.Level level;
        synchronized (this) {
            Part was = lastPart;
            part = part(clock.get());
            if (part == was) {
                return;
            }
            lastPart = part;
            save();
            if (was == null) {
                return;
            }
            level = level(clock.get());
        }
        // Outside this lock, as in setPlan.
        if (part != Part.DAY) {
            reflex.relevel(level, TURN_FADE);
        }
        listeners.forEach(Runnable::run);
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            JsonNode n = json.readTree(Files.readString(file, StandardCharsets.UTF_8));
            day = within(n.path("dayPercent").asInt(DAY), LOWEST_LEVEL, HIGHEST_LEVEL, DAY);
            evening = within(n.path("eveningPercent").asInt(EVENING), LOWEST_LEVEL, HIGHEST_LEVEL, EVENING);
            night = within(n.path("nightPercent").asInt(NIGHT), LOWEST_LEVEL, HIGHEST_LEVEL, NIGHT);
            eveningFrom = within(n.path("eveningFrom").asInt(EVENING_FROM), 0, DAY_MINUTES - 1, EVENING_FROM);
            bedtime = within(n.path("bedtime").asInt(BEDTIME), 0, DAY_MINUTES - 1, BEDTIME);
            lastPart = n.path("part").isString() ? Part.valueOf(n.path("part").asString()) : null;
        } catch (IOException | JacksonException | IllegalArgumentException e) {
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
            Map<String, Object> out = new LinkedHashMap<>(Map.of("dayPercent", day, "eveningPercent", evening, "nightPercent", night,
                    "eveningFrom", eveningFrom, "bedtime", bedtime));
            if (lastPart != null) {
                out.put("part", lastPart.name());
            }
            Files.writeString(tmp, json.writeValueAsString(out), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the lamps' plan in {}: {}", file, e.getMessage());
        }
    }
}
