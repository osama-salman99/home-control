package work.osmosis.homecontrol.notify;

import work.osmosis.homecontrol.home.Home;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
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
import work.osmosis.homecontrol.sensor.HomeAir;

/**
 * Tells the phone when the air in a room wants a window opened. Each room with a sensor that measures CO2 is watched on
 * its own ({@link HomeAir#levels}): once its level has stayed above the notify level for {@link #HOLD} (800 ppm unless
 * the owner picks another on the page) the phone is told, and not again about that room until it has come back down
 * {@link #SETTLE} ppm below it, so a level hovering around the line sends one notification, not one per reading. Rooms
 * that go stuffy within a minute of each other are told in one notification. It also keeps the level the page calls
 * stuffy, which only the page uses.
 * The minute keeps a breath right at the sensor, or a sensor's first readings after it comes back, from counting: a
 * sensor that stops answering starts its room's minute over.
 * Between {@link #QUIET_FROM}:00 and {@link #QUIET_UNTIL}:00 it stays silent, so nobody is woken: if the air is still
 * above the level when the night ends, the phone is told then; if it came down in the night, nothing is said.
 *
 * <p>Which rooms it has told about and since when each is above the line are kept in a small file next to the jar, so
 * a restart or a deploy while the air is still stuffy says nothing new, and a minute that had begun goes on. Straight to the home-screen app when the phone has signed up there; through the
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
    /** A minute that began this long ago was over before the app stopped, or the app was gone too long to go on with it. */
    static final Duration GOES_ON = Duration.ofMinutes(2);
    /** The night, in the home's time, when the phone is not told; a rise is told when it ends, if it is still high. */
    static final int QUIET_FROM = 23, QUIET_UNTIL = 7;

    /** What a sensor in no room yet is told as. */
    static final String HOME = "HOME";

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

    /** The rooms the phone has been told about in this rise, and since when each room has been above the line. */
    private final Set<String> told = new TreeSet<>();
    private final Map<String, Instant> above = new HashMap<>();
    /** The same as the file had it, for each room not heard since; good for {@link #GOES_ON} from when it began. */
    private final Map<String, Instant> before = new HashMap<>();
    /**
     * The file is from before each room was watched on its own and says only that the phone was told. That was about the
     * stuffiest room: which one that is, is settled a {@link #HOLD} after the first reading, when every sensor has spoken.
     */
    private boolean toldOfOne;
    private Instant firstReading;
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
                told.clear();
                toldOfOne = false;
                above.clear();
                before.clear();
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
        return toldOfOne || !told.isEmpty();
    }

    /** Starts from what the other copy left on the disk. */
    @Override
    public synchronized void take() {
        above.clear();
        firstReading = null;
        load();
    }

    void onReading() {
        if (!standby.active()) {
            return;
        }
        // By room: with two sensors in one, the higher of them.
        Map<String, Long> now = new TreeMap<>();
        for (HomeAir.Level l : air.levels()) {
            now.merge(l.room() == null ? HOME : l.room().name(), Math.round(l.co2()), Math::max);
        }
        Map<String, Long> due;
        int high = levels().notifyAt();
        synchronized (this) {
            Set<String> were = Set.copyOf(above.keySet());
            above.keySet().retainAll(now.keySet());
            Instant at = clock.get();
            now.forEach((room, co2) -> look(room, co2, high, at));
            if (!were.equals(above.keySet())) {
                save();
            }
            if (now.isEmpty()) {
                return;
            }
            if (toldOfOne) {
                settle(now, high, at);
                return;
            }
            due = due(now, at);
            if (due.isEmpty()) {
                return;
            }
            told.addAll(due.keySet());
            save();
        }
        log.info("CO2 has been above {} ppm for a minute ({}); telling the phone", high, due);
        sender.execute(() -> tell(due, high));
    }

    /** One room's level: since when it is above the line, and whether a room told about is fresh again. */
    private void look(String room, long co2, int high, Instant at) {
        Instant began = before.remove(room);
        if (co2 > high) {
            above.putIfAbsent(room, began != null && !at.isAfter(began.plus(GOES_ON)) ? began : at);
            return;
        }
        above.remove(room);
        if (co2 < high - SETTLE && told.remove(room)) {
            save();
            log.info("CO2 is back down to {} ppm ({}); the next rise above {} will be told", co2, room, high);
        }
    }

    /** Puts a "told" from before each room was watched on its own down to the stuffiest room, once all have spoken. */
    private void settle(Map<String, Long> now, int high, Instant at) {
        if (firstReading == null) {
            firstReading = at;
        }
        if (Duration.between(firstReading, at).compareTo(HOLD) < 0) {
            return;
        }
        Map.Entry<String, Long> worst = Collections.max(now.entrySet(), Map.Entry.comparingByValue());
        if (worst.getValue() >= high - SETTLE) {
            told.add(worst.getKey());
        }
        toldOfOne = false;
        save();
    }

    /**
     * The rooms to tell the phone about now, with their levels: those above the line for {@link #HOLD} and not told yet.
     * None while another room that went above within a minute of the first of them is still in its own minute: it is a
     * minute away at most, and then one notification names them both.
     */
    private Map<String, Long> due(Map<String, Long> now, Instant at) {
        Map<String, Long> due = new TreeMap<>();
        if (night(at)) {
            return due;
        }
        Instant first = null;
        for (Map.Entry<String, Long> e : now.entrySet()) {
            Instant since = above.get(e.getKey());
            if (since != null && !told.contains(e.getKey()) && Duration.between(since, at).compareTo(HOLD) >= 0) {
                due.put(e.getKey(), e.getValue());
                first = first == null || since.isBefore(first) ? since : first;
            }
        }
        if (first != null) {
            Instant with = first.plus(HOLD);
            if (above.entrySet().stream().anyMatch(e -> !told.contains(e.getKey()) && !due.containsKey(e.getKey())
                    && e.getValue().isBefore(with))) {
                due.clear();
            }
        }
        return due;
    }

    static boolean night(Instant t) {
        int h = t.atZone(Home.zoneId()).getHour();
        return h >= QUIET_FROM || h < QUIET_UNTIL;
    }

    /** Stopping: a notification on its way to the phone is still sent, as it is on the disk as told. */
    @PreDestroy
    void finish() {
        if (sender instanceof ExecutorService s) {
            s.close();
        }
    }

    private void tell(Map<String, Long> rooms, int high) {
        String title = "CO2 above " + high + " ppm";
        List<String> each = rooms.entrySet().stream()
                .map(e -> "the " + e.getKey().toLowerCase(Locale.ROOT).replace('_', ' ') + " is at " + e.getValue() + " ppm").toList();
        String all = each.size() == 1 ? each.getFirst()
                : String.join(", ", each.subList(0, each.size() - 1)) + " and " + each.getLast();
        String body = "T" + all.substring(1) + ". A window open" + (each.size() == 1 ? "" : " in each") + " for a few minutes clears it.";
        // A room told on its own never replaces the notification about another one.
        String tag = each.size() == 1 ? "co2-" + rooms.keySet().iterator().next().toLowerCase(Locale.ROOT) : "co2";
        // The ntfy topic is public to anyone who guesses its name, so it never carries a reading or a room.
        if (!push.send(title, body, "/", tag) && !ntfy.send("Home Control", "Open the app to see an alert.", SiteAddress.url())) {
            log.warn("Could not tell the phone the CO2 is high");
        }
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            JsonNode n = json.readTree(Files.readString(file, StandardCharsets.UTF_8));
            told.clear();
            n.path("rooms").forEach(room -> told.add(room.asString("")));
            before.clear();
            n.path("above").properties().forEach(e -> before.put(e.getKey(), Instant.ofEpochMilli(e.getValue().asLong(0))));
            toldOfOne = !n.has("rooms") && n.path("told").asBoolean(false);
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
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("told", told());
            if (!toldOfOne) {
                m.put("rooms", told);
            }
            Map<String, Long> since = new TreeMap<>();
            before.forEach((room, t) -> since.put(room, t.toEpochMilli()));
            above.forEach((room, t) -> since.put(room, t.toEpochMilli()));
            m.put("above", since);
            m.put("notifyAt", notifyAt);
            m.put("stuffyAt", stuffyAt);
            Files.writeString(tmp, json.writeValueAsString(m), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the CO2 alert in {}: {}", file, e.getMessage());
        }
    }
}
