package work.osmosis.homecontrol.notify;

import work.osmosis.homecontrol.home.Home;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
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
import work.osmosis.homecontrol.reflex.FloorPlan;
import work.osmosis.homecontrol.sensor.HomeAir;

/**
 * Tells the phone when the air in a room wants a window opened: once the stuffiest room's CO2 level ({@link HomeAir}) has stayed above
 * the notify level for {@link #HOLD} (800 ppm unless the owner picks another on the page), and not again until it
 * has come back down {@link #SETTLE} ppm below it, so a level hovering around the line sends one notification, not
 * one per reading. It also keeps the level the page calls stuffy, which only the page uses.
 * The minute keeps a breath right at the sensor, or a sensor's first readings after it comes back, from counting.
 * Between {@link #QUIET_FROM}:00 and {@link #QUIET_UNTIL}:00 it stays silent, so nobody is woken: if the air is still
 * above the level when the night ends, the phone is told then; if it came down in the night, nothing is said.
 *
 * <p>Whether it has told already is kept in a small file next to the jar, so a restart or a deploy while the air is
 * still stuffy says nothing new. Straight to the home-screen app when the phone has signed up there; through the
 * ntfy topic, when one is set, only until it has.
 */
@Service
public class AirAlert implements Handover {

    private static final Logger log = LoggerFactory.getLogger(AirAlert.class);
    /** Above this many ppm for {@link #HOLD}, the phone is told, until the owner picks another level. */
    static final int NOTIFY_AT = 800;
    /** From this many ppm the page calls the air stuffy, until the owner picks another level. */
    static final int STUFFY_AT = 1000;
    /** The levels the owner can pick lie in this range. */
    static final int LOWEST = 450, HIGHEST = 5000;
    /** This far below the notify level the air is fresh again, and the next rise is told. */
    static final int SETTLE = 50;
    static final Duration HOLD = Duration.ofMinutes(1);
    /** The night, in the home's time, when the phone is not told; a rise is told when it ends, if it is still high. */
    static final int QUIET_FROM = 23, QUIET_UNTIL = 7;

    /** The two levels the page shows and sets. */
    public record Levels(int notifyAt, int stuffyAt) {
    }

    /** What the page asks for: either level, or both. */
    public record Request(Integer notifyAt, Integer stuffyAt) {
    }

    /** A level that was refused, with the reason the page shows. */
    public static class Refused extends RuntimeException {
        Refused(String reason) {
            super(reason);
        }
    }

    private final HomeAir air;
    private final WebPush push;
    private final Ntfy ntfy;
    private final Path file;
    private final Supplier<Instant> clock;
    /** Sends away from the sensor's thread: a push service can take seconds to answer. */
    private final Executor sender;
    private final ObjectMapper json = new ObjectMapper();
    private Standby standby = Standby.alone();

    /** Whether the phone has been told about this rise, and since when the level has been above the line. */
    private boolean told;
    private Instant above;
    private int notifyAt = NOTIFY_AT;
    private int stuffyAt = STUFFY_AT;
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    @Autowired
    public AirAlert(HomeAir air, WebPush push, Ntfy ntfy, @Value("${home.alerts.file:data/air-alert.json}") String file,
                    Standby standby) {
        this(air, push, ntfy, file.isBlank() ? null : Path.of(file), Instant::now, Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "air-alert");
            t.setDaemon(true);
            return t;
        }));
        this.standby = standby;
    }

    AirAlert(HomeAir air, WebPush push, Ntfy ntfy, Path file, Supplier<Instant> clock, Executor sender) {
        this.air = air;
        this.push = push;
        this.ntfy = ntfy;
        this.file = file;
        this.clock = clock;
        this.sender = sender;
        load();
        air.watch(this::onReading);
    }

    public synchronized Levels levels() {
        return new Levels(notifyAt, stuffyAt);
    }

    /** Called whenever a level changes. */
    public void listen(Runnable listener) {
        listeners.add(listener);
    }

    /** Sets either level or both. A new notify level starts the count afresh. */
    public void set(Request r) {
        if (r.notifyAt() == null && r.stuffyAt() == null) {
            throw new Refused("Say which level to set");
        }
        for (Integer v : new Integer[] {r.notifyAt(), r.stuffyAt()}) {
            if (v != null && (v < LOWEST || v > HIGHEST)) {
                throw new Refused("A level lies between " + LOWEST + " and " + HIGHEST + " ppm");
            }
        }
        synchronized (this) {
            if (r.notifyAt() != null && r.notifyAt() != notifyAt) {
                notifyAt = r.notifyAt();
                told = false;
                above = null;
                log.info("The phone is now told when CO2 stays above {} ppm", notifyAt);
            }
            if (r.stuffyAt() != null && r.stuffyAt() != stuffyAt) {
                stuffyAt = r.stuffyAt();
                log.info("The air now counts as stuffy from {} ppm", stuffyAt);
            }
            save();
        }
        listeners.forEach(Runnable::run);
    }

    /** Whether the phone has been told about the air now. */
    synchronized boolean told() {
        return told;
    }

    /** Starts from what the other copy left on the disk. */
    @Override
    public synchronized void take() {
        above = null;
        load();
    }

    void onReading() {
        if (!standby.active()) {
            return;
        }
        HomeAir.Now s = air.now();
        if (s.co2() == null) {
            return;
        }
        long co2 = Math.round(s.co2());
        int high;
        synchronized (this) {
            high = notifyAt;
            if (co2 <= high) {
                above = null;
            }
            if (told) {
                if (co2 < high - SETTLE) {
                    told = false;
                    save();
                    log.info("CO2 is back down to {} ppm; the next rise above {} will be told", co2, high);
                }
                return;
            }
            if (co2 <= high) {
                return;
            }
            Instant now = clock.get();
            if (above == null) {
                above = now;
            }
            if (Duration.between(above, now).compareTo(HOLD) < 0 || night(now)) {
                return;
            }
            told = true;
            save();
        }
        log.info("CO2 has been above {} ppm for a minute ({} now); telling the phone", high, co2);
        sender.execute(() -> tell(co2, s.room(), high));
    }

    static boolean night(Instant t) {
        int h = t.atZone(Home.zoneId()).getHour();
        return h >= QUIET_FROM || h < QUIET_UNTIL;
    }

    private void tell(long co2, FloorPlan.Room room, int high) {
        String title = "CO₂ above " + high + " ppm";
        String where = room == null ? "home" : room.name().toLowerCase(Locale.ROOT).replace('_', ' ');
        String body = "The " + where + " is at " + co2 + " ppm. A window open for a few minutes clears it.";
        // The ntfy topic is public to anyone who guesses its name, so it never carries a reading or a room.
        if (!push.send(title, body, "/", "co2") && !ntfy.send("Home Control", "Open the app to see an alert.", SiteAddress.url())) {
            log.warn("Could not tell the phone the CO2 is high");
        }
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            JsonNode n = json.readTree(Files.readString(file, StandardCharsets.UTF_8));
            told = n.path("told").asBoolean(false);
            notifyAt = level(n.path("notifyAt").asInt(NOTIFY_AT), NOTIFY_AT);
            stuffyAt = level(n.path("stuffyAt").asInt(STUFFY_AT), STUFFY_AT);
        } catch (IOException | JacksonException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
        }
    }

    private static int level(int v, int fallback) {
        return v < LOWEST || v > HIGHEST ? fallback : v;
    }

    /** Called with the lock held. */
    private void save() {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, json.writeValueAsString(Map.of("told", told, "notifyAt", notifyAt, "stuffyAt", stuffyAt)), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the CO2 alert in {}: {}", file, e.getMessage());
        }
    }
}
