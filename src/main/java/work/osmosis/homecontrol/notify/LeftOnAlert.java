package work.osmosis.homecontrol.notify;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
import work.osmosis.homecontrol.lights.House;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.sensor.HomePresence;
import work.osmosis.homecontrol.speaker.Speaker;
import work.osmosis.homecontrol.speaker.Speakers;

/**
 * Tells the phone when something is still on in an empty home: once a light or the speaker has been on for
 * {@link #AFTER_MINUTES} minutes (or what the owner picks on the page) with nobody seen at all, by any sensor in any
 * room ({@link HomePresence}): someone asleep in the bedroom is home. The wait counts from
 * the later of the two: the home going empty, or that thing coming on, so a lamp switched on from the phone while
 * away gets the whole wait rather than being told about at once. Whether
 * the lights follow the sensor makes no difference; a light it could not switch off, or one outside its rooms, is
 * exactly what this is for.
 *
 * <p>Once per empty spell: it is told again only after a sensor has seen someone, or after everything has been
 * off. While one of the sensors is not answering nobody can be ruled out, so the count starts over. When
 * that is all that keeps it from telling (the others have seen nobody for the whole wait and something is on), the log
 * and the page's settings say which sensor it is ({@link Settings#cannotTell}). Since when the
 * home has been empty and whether the phone has been told are kept next to the jar, so a deploy neither restarts
 * the hour nor sends it twice; so are since when each thing has been on and since when a sensor has not answered. Just
 * after a start the sensors and the bulbs speak one after the other: for {@link #SETTLE} one not heard yet is waited for.
 */
@Service
public class LeftOnAlert implements Handover {

    private static final Logger log = LoggerFactory.getLogger(LeftOnAlert.class);
    /** Minutes with nobody seen before the phone is told, until the owner picks another wait. */
    static final int AFTER_MINUTES = 60;
    /** The waits the owner can pick lie in this range; 0 turns the alert off. */
    static final int SHORTEST = 5, LONGEST = 24 * 60;
    /** How often it looks, besides each reading: the lights can stay on with no reading changing. */
    static final long LOOK_SECONDS = 30;
    /** How long after a start what was known before it stands against a sensor or a bulb that has not spoken yet. */
    static final Duration SETTLE = Duration.ofMinutes(2);

    /**
     * What the page shows and sets, and in words why it cannot tell now though something has been on for the whole wait:
     * which sensors do not answer. Null while it can tell, or has nothing to.
     */
    public record Settings(int afterMinutes, String cannotTell) {
    }

    public record Request(Integer afterMinutes) {
    }

    /** A wait that was refused, with the reason the page shows. */
    public static class Refused extends RuntimeException {
        Refused(String reason) {
            super(reason);
        }
    }

    private final HomePresence home;
    private final Lights lights;
    private final Speakers speakers;
    private final WebPush push;
    private final Ntfy ntfy;
    private final Path file;
    private final Supplier<Instant> clock;
    private final Executor sender;
    private final ObjectMapper json = new ObjectMapper();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService timer;
    private Standby standby = Standby.alone();

    private Instant emptySince;
    /** Since when each thing still on (a room, a loose bulb, the speaker) has been seen on in this empty spell. */
    private final Map<String, Instant> onSince = new LinkedHashMap<>();
    /**
     * Whether what is on now was already on when the home went empty: true on the spell's first look, and after
     * reading a file kept before these times were.
     */
    private boolean firstLook;
    private boolean told;
    private int afterMinutes = AFTER_MINUTES;
    /** Since when the sensors that answer have seen nobody while another does not answer, and what that keeps back. */
    private Instant blindSince;
    /** When the file was read, while everything heard before it may not have spoken again yet; null once it has. */
    private Instant readAt;
    private String cannotTell;

    @Autowired
    public LeftOnAlert(HomePresence home, Lights lights, Speakers speakers, WebPush push, Ntfy ntfy,
                       @Value("${home.left-on.file:data/left-on.json}") String file, Standby standby) {
        this(home, lights, speakers, push, ntfy, file.isBlank() ? null : Path.of(file), Instant::now,
                Executors.newSingleThreadExecutor(r -> daemon(r, "left-on-alert")));
        this.standby = standby;
        timer = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "left-on-look"));
        timer.scheduleWithFixedDelay(this::check, LOOK_SECONDS, LOOK_SECONDS, TimeUnit.SECONDS);
    }

    LeftOnAlert(HomePresence home, Lights lights, Speakers speakers, WebPush push, Ntfy ntfy, Path file,
                Supplier<Instant> clock, Executor sender) {
        this.home = home;
        this.lights = lights;
        this.speakers = speakers;
        this.push = push;
        this.ntfy = ntfy;
        this.file = file;
        this.clock = clock;
        this.sender = sender;
        load();
        home.watch(this::check);
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    @PreDestroy
    void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
        // A notification on its way to the phone is still sent, as it is on the disk as told.
        if (sender instanceof ExecutorService s) {
            s.close();
        }
    }

    public synchronized Settings settings() {
        return new Settings(afterMinutes, cannotTell);
    }

    public void listen(Runnable listener) {
        listeners.add(listener);
    }

    /** Sets the wait; 0 means never tell. A new wait counts from when the home went empty, as before. */
    public void set(Request r) {
        Integer v = r.afterMinutes();
        if (v == null) {
            throw new Refused("Say how long to wait");
        }
        if (v != 0 && (v < SHORTEST || v > LONGEST)) {
            throw new Refused("The wait lies between " + SHORTEST + " minutes and a day");
        }
        synchronized (this) {
            if (v == afterMinutes) {
                return;
            }
            afterMinutes = v;
            save();
        }
        log.info(v == 0 ? "The phone is no longer told about things left on" : "The phone is told when something is on after {} minutes with nobody seen", v);
        listeners.forEach(Runnable::run);
        check();
    }

    synchronized boolean told() {
        return told;
    }

    @Override
    public synchronized void take() {
        load();
    }

    void check() {
        try {
            look();
        } catch (RuntimeException e) {
            log.warn("Could not check for things left on: {}", e.getMessage());
        }
    }

    private void look() {
        if (!standby.active()) {
            return;
        }
        HomePresence.Now s = home.now();
        Instant now = clock.get();
        if (blind(s, now)) {
            listeners.forEach(Runnable::run);
        }
        List<String> on;
        long minutes;
        synchronized (this) {
            if (readAt != null && !s.present()) {
                if (settling(now) && (!s.online() || !stillOn().containsAll(onSince.keySet()))) {
                    return;
                }
                readAt = null;
            }
            if (!s.empty()) {
                // Someone is home, or nobody can be ruled out: the next empty spell starts afresh.
                if (emptySince != null || told || !onSince.isEmpty()) {
                    emptySince = null;
                    onSince.clear();
                    told = false;
                    save();
                }
                return;
            }
            if (emptySince == null) {
                emptySince = now;
                firstLook = true;
                save();
            }
            on = stillOn();
            boolean changed = onSince.keySet().retainAll(on);
            for (String o : on) {
                if (!onSince.containsKey(o)) {
                    // Already on when the home went empty: the wait counts from then. Switched on later: from now.
                    onSince.put(o, firstLook ? emptySince : now);
                    changed = true;
                }
            }
            if (firstLook) {
                firstLook = false;
                changed = true;
            }
            if (on.isEmpty()) {
                if (told || changed) {
                    told = false;
                    save();
                }
                return;
            }
            if (changed) {
                save();
            }
            minutes = Duration.between(emptySince, now).toMinutes();
            if (told || afterMinutes == 0) {
                return;
            }
            Instant cut = now.minus(Duration.ofMinutes(afterMinutes));
            on = on.stream().filter(o -> !onSince.get(o).isAfter(cut)).toList();
            if (on.isEmpty()) {
                return;
            }
            told = true;
            save();
        }
        log.info("Nobody seen for {} minutes and {} still on; telling the phone", minutes, on);
        long m = minutes;
        List<String> told = on;
        sender.execute(() -> tell(told, m));
    }

    /**
     * Keeps why it cannot tell: only a sensor that does not answer stands in the way, for the whole wait, with something
     * on. Said in the log once. True when that changed.
     */
    private synchronized boolean blind(HomePresence.Now s, Instant now) {
        if (settling(now) && !s.online() && !s.present()) {
            // Which of the sensors are silent is not known before each had time to speak.
            return false;
        }
        String why = null;
        Instant was = blindSince;
        if (s.online() || s.present()) {
            blindSince = null;
        } else {
            if (blindSince == null) {
                blindSince = now;
            }
            if (afterMinutes != 0 && Duration.between(blindSince, now).toMinutes() >= afterMinutes && !stillOn().isEmpty()) {
                List<String> silent = home.silent().stream().map(q -> q.room() == null ? "sensor " + q.number()
                        : "the " + q.room().name().toLowerCase(Locale.ROOT).replace('_', ' ') + " sensor").toList();
                why = "Can't tell if anyone is home: " + listed(silent) + (silent.size() == 1 ? " is" : " are") + " not answering";
            }
        }
        boolean said = !Objects.equals(why, cannotTell);
        cannotTell = why;
        if (said || !Objects.equals(was, blindSince)) {
            save();
        }
        if (!said) {
            return false;
        }
        if (why != null) {
            log.warn("Something is still on and nobody has been seen for {} minutes, but the phone is not told. {}", afterMinutes, why);
        }
        return true;
    }

    /** Whether the app has just started, or taken the house over. Called with the lock held. */
    private boolean settling(Instant now) {
        return readAt != null && now.isBefore(readAt.plus(SETTLE));
    }

    private static String listed(List<String> what) {
        return what.size() == 1 ? what.getFirst() : String.join(", ", what.subList(0, what.size() - 1)) + " and " + what.getLast();
    }

    /** The rooms with a light on (a room's name for any of its bulbs), loose bulbs by name, then the speaker. */
    private List<String> stillOn() {
        List<String> on = new ArrayList<>();
        House h = lights.house();
        if (h != null && h.lights() != null) {
            List<String> lit = h.lights().stream()
                    .filter(l -> Boolean.TRUE.equals(l.on()) && !Boolean.FALSE.equals(l.online()))
                    .map(Light::name).toList();
            List<String> inRooms = new ArrayList<>();
            for (Room r : h.rooms()) {
                if (r.lights().stream().anyMatch(lit::contains)) {
                    on.add(r.name());
                }
                inRooms.addAll(r.lights());
            }
            lit.stream().filter(n -> !inRooms.contains(n)).forEach(on::add);
        }
        Speaker sp = speakers.speaker();
        if (sp != null && sp.available() && sp.on()) {
            on.add("the speaker");
        }
        return on;
    }

    private void tell(List<String> on, long minutes) {
        String what = listed(on);
        String title = Character.toUpperCase(what.charAt(0)) + what.substring(1) + (on.size() == 1 ? " is" : " are") + " still on";
        String body = "Nobody has been seen at home for " + span(minutes) + ".";
        // The ntfy topic is public to anyone who guesses its name, so it never says what is on or that the home is empty.
        if (!push.send(title, body, "/", "left-on")
                && !ntfy.send("Home Control", "Open the app to see an alert.", SiteAddress.url())) {
            log.warn("Could not tell the phone something is left on");
        }
    }

    static String span(long minutes) {
        if (minutes < 60) {
            return minutes + " minutes";
        }
        long h = minutes / 60, m = minutes % 60;
        String hours = h == 1 ? "an hour" : h + " hours";
        return m == 0 ? hours : hours + " and " + m + " minutes";
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            JsonNode n = json.readTree(Files.readString(file, StandardCharsets.UTF_8));
            told = n.path("told").asBoolean(false);
            String since = n.path("emptySince").asString(null);
            emptySince = since == null || since.isBlank() ? null : Instant.parse(since);
            onSince.clear();
            JsonNode kept = n.path("onSince");
            kept.propertyNames().forEach(k -> onSince.put(k, Instant.parse(kept.path(k).asString())));
            firstLook = emptySince != null && kept.isMissingNode();
            String blind = n.path("blindSince").asString("");
            blindSince = blind.isBlank() ? null : Instant.parse(blind);
            cannotTell = n.path("cannotTell").asString("").isBlank() ? null : n.path("cannotTell").asString();
            readAt = clock.get();
            int after = n.path("afterMinutes").asInt(AFTER_MINUTES);
            afterMinutes = after == 0 || (after >= SHORTEST && after <= LONGEST) ? after : AFTER_MINUTES;
        } catch (IOException | JacksonException | java.time.format.DateTimeParseException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
        }
    }

    /** Called with the lock held. */
    private void save() {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("emptySince", Objects.toString(emptySince, ""));
            m.put("told", told);
            m.put("blindSince", Objects.toString(blindSince, ""));
            m.put("cannotTell", Objects.toString(cannotTell, ""));
            Map<String, String> since = new LinkedHashMap<>();
            onSince.forEach((k, v) -> since.put(k, v.toString()));
            m.put("onSince", since);
            m.put("afterMinutes", afterMinutes);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, json.writeValueAsString(m), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the left-on alert in {}: {}", file, e.getMessage());
        }
    }
}
