package work.osmosis.homecontrol.lights;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;

/**
 * The lights' history: one line per change, each saying what made it. A change this app sends is kept with its
 * source (the Home Control page and the device it was on, the sensor rule and why).
 * A change the bulbs report that nothing here sent is kept as made at the light itself (a remote, a switch, the
 * bulb maker's app), and a bulb that stops or starts answering is kept too, as a switch cutting its power looks
 * like that. Only the copy that has the house writes; a slider dragged on the page becomes one line, not dozens.
 *
 * <p>The line still held for the next step of a slider, and which bulbs are still on their way to what this app sent,
 * are in a small file beside the history, so an app that starts during a fade does not take it for a change by hand.
 */
@Service
public class LightLog implements Handover {

    private static final Logger log = LoggerFactory.getLogger(LightLog.class);

    /**
     * What made a change: {@code kind} is page, sensor, outside or light (daylight until 2027, for a rule that is gone); {@code detail} says more;
     * {@code account} is the account id of the guest who made it on the page, and null for the owner and the rules.
     * The id, never the sign-in name: a name is free again once its account is removed.
     */
    public record Source(String kind, String detail, String account) {
        public Source(String kind, String detail) {
            this(kind, detail, null);
        }

        /** From the Home Control page, on this device (null when it can't be told), by the owner. */
        public static Source page(String device) {
            return new Source("page", device);
        }

        /** From the Home Control page, on this device, by the guest with this account id (null: the owner). */
        public static Source page(String device, String guest) {
            return new Source("page", device, guest);
        }

        public static Source sensorRule(String why) {
            return new Source("sensor", why);
        }

        /** The rule putting a room back to how the owner had set it by hand. */
        public static Source sensorRuleBack(String why) {
            return new Source("sensor", why + ", " + Lights.BACK);
        }

        /** The rule lighting a room in the look picked on the page while it was dark. */
        public static Source sensorRulePicked(String why) {
            return new Source("sensor", why + ", " + Lights.PICKED);
        }

        /** The device a browser's User-Agent names, in a word. */
        public static String device(String userAgent) {
            if (userAgent == null) {
                return null;
            }
            for (String d : List.of("iPhone", "iPad", "Android", "Mac", "Windows", "Linux")) {
                if (userAgent.contains(d.equals("Mac") ? "Macintosh" : d)) {
                    return d;
                }
            }
            return null;
        }
    }

    /**
     * One line of the history. {@code target} and {@code kind} are what was asked for (a room, a bulb or all);
     * {@code lights} the bulbs a change seen at the lights was on; {@code by} the account id of the guest who made
     * it, left out for the owner. {@code user} is a guest's sign-in name: lines written before ids were kept hold it,
     * no new line does, and a line on its way to the page carries the name of today there in place of the id
     * ({@link #shownAs}). Fields that did not change are left out.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Event(long at, String source, String detail, String target, String kind, Boolean on,
            Integer brightness, Integer warmth, String colour, String scene, List<String> lights, String user, String by) {

        /** A line nobody signed in made, or the owner did. */
        public Event(long at, String source, String detail, String target, String kind, Boolean on,
                     Integer brightness, Integer warmth, String colour, String scene, List<String> lights) {
            this(at, source, detail, target, kind, on, brightness, warmth, colour, scene, lights, null, null);
        }

        /** This line for the page: the guest by {@code name}, their account id left out. */
        public Event shownAs(String name) {
            return new Event(at, source, detail, target, kind, on, brightness, warmth, colour, scene, lights, name, null);
        }

        boolean sameAsk(Event o) {
            return o != null && scene == null && o.scene == null && Objects.equals(source, o.source)
                    && Objects.equals(detail, o.detail) && Objects.equals(user, o.user) && Objects.equals(by, o.by)
                    && Objects.equals(target, o.target)
                    && Objects.equals(kind, o.kind) && Objects.equals(on, o.on) && lights == null && o.lights == null;
        }
    }

    /** Changes to one target this close together are one line: the latest values, at the latest moment. */
    static final Duration MERGE = Duration.ofSeconds(3);
    /** What the bulbs report this long after a change we sent (fades last up to 10 s) is taken as ours. */
    static final Duration OURS = Duration.ofSeconds(12);
    static final int KEEP_DAYS = 400;
    /** The most lines one read returns. */
    static final int MAX_READ = 1000;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final LightGateway gateway;
    private final Path file;
    /** The line still held and whose changes are ours, for the app that starts next. */
    private final Path nowFile;
    private final Supplier<Instant> clock;
    private final Standby standby;
    /** Each bulb as last heard, to tell what changed; empty until the house has been heard once. */
    private final Map<String, Light> heard = new HashMap<>();
    /** Until when each bulb's reported changes are ours. */
    private final Map<String, Instant> ours = new HashMap<>();
    /** The latest line, held for {@link #MERGE} in case the same ask follows. */
    private Event pending;

    @Autowired
    public LightLog(LightGateway gateway, @Value("${home.lights.history-file:}") String file, Standby standby) {
        this(gateway, file.isBlank() ? null : Path.of(file), Instant::now, standby);
        gateway.listen(this::hear);
    }

    /** With no file the history lives only in memory, for as long as a line is held. */
    public LightLog(LightGateway gateway, Path file, Supplier<Instant> clock) {
        this(gateway, file, clock, Standby.alone());
    }

    private LightLog(LightGateway gateway, Path file, Supplier<Instant> clock, Standby standby) {
        this.standby = standby;
        this.nowFile = file == null ? null : file.resolveSibling(file.getFileName() + ".now");
        this.gateway = gateway;
        this.file = file;
        this.clock = clock;
        trim();
        if (standby.active()) {
            pickUp();
        }
    }

    /** A change this app sent to {@code bulbs}. */
    synchronized void sent(Source source, String target, String kind, Change change, String scene, Collection<String> bulbs) {
        Instant now = clock.get();
        double fade = change == null || change.transition() == null ? 0 : change.transition();
        Instant until = now.plus(OURS).plusMillis(Math.round(fade * 1000));
        bulbs.forEach(b -> ours.put(b, until));
        Event e = new Event(now.toEpochMilli(), source.kind(), source.detail(), target, kind,
                change == null ? null : change.on(), change == null ? null : change.brightness(),
                change == null ? null : change.warmth(), change == null ? null : change.colour(), scene, null,
                null, source.account());
        if (e.sameAsk(pending) && e.at() - pending.at() < MERGE.toMillis()) {
            pending = new Event(e.at(), e.source(), e.detail(), e.target(), e.kind(), e.on(),
                    e.brightness() != null ? e.brightness() : pending.brightness(),
                    e.warmth() != null || e.colour() != null ? e.warmth() : pending.warmth(),
                    e.warmth() != null || e.colour() != null ? e.colour() : pending.colour(), null, null, e.user(), e.by());
            keepNow();
            return;
        }
        flush();
        pending = e;
        keepNow();
    }

    /** Bulbs this app told the same thing again: what they report next is still ours, and no new line is kept. */
    synchronized void again(Collection<String> bulbs) {
        again(bulbs, Lights.FADE);
    }

    /** The same for a change that fades over {@code fade} seconds. */
    synchronized void again(Collection<String> bulbs, double fade) {
        Instant until = clock.get().plus(OURS).plusMillis(Math.round(fade * 1000));
        bulbs.forEach(b -> ours.merge(b, until, (was, now) -> was.isAfter(now) ? was : now));
        keepNow();
    }

    /** Compares what the house reports with what was heard before, and keeps what nothing here sent. */
    synchronized void hear() {
        if (!standby.active()) {
            return;
        }
        House house = gateway.house();
        if (house.link() != Link.CONNECTED) {
            // Whatever changed while the house could not be heard is not known, so start again when it comes back.
            heard.clear();
            return;
        }
        boolean first = heard.isEmpty();
        Instant now = clock.get();
        List<Light> changed = new ArrayList<>();
        List<String> gone = new ArrayList<>(), back = new ArrayList<>();
        // Whether the bulbs that went quiet were lit: one cut at the wall is dark now, but one that only lost the hub's
        // radio (when the bulbs it reaches the hub through are cut) may still be shining.
        List<Boolean> goneLit = new ArrayList<>();
        for (Light l : house.lights()) {
            Light was = heard.put(l.name(), l);
            if (first || was == null) {
                continue;
            }
            if (Boolean.TRUE.equals(was.online()) && Boolean.FALSE.equals(l.online())) {
                gone.add(l.name());
                goneLit.add(Boolean.TRUE.equals(was.on()));
            } else if (Boolean.FALSE.equals(was.online()) && Boolean.TRUE.equals(l.online())) {
                back.add(l.name());
            } else if (!Boolean.FALSE.equals(l.online()) && differs(was, l)) {
                Instant until = ours.get(l.name());
                if (until == null || now.isAfter(until)) {
                    changed.add(l);
                }
            }
        }
        ours.values().removeIf(now::isAfter);
        if (!changed.isEmpty()) {
            Light one = changed.size() == 1 ? changed.get(0) : null;
            Boolean on = changed.stream().allMatch(l -> Objects.equals(l.on(), changed.get(0).on())) ? changed.get(0).on() : null;
            write(new Event(now.toEpochMilli(), "outside", null, null, null, on,
                    one == null ? null : one.brightness(), one == null ? null : one.warmth(), null, null,
                    changed.stream().map(Light::name).toList()));
        }
        if (!gone.isEmpty()) {
            Boolean lit = goneLit.stream().distinct().count() == 1 ? goneLit.get(0) : null;
            write(new Event(now.toEpochMilli(), "light", "stopped answering", null, null, lit, null, null, null, null, gone));
        }
        if (!back.isEmpty()) {
            write(new Event(now.toEpochMilli(), "light", "answering again", null, null, null, null, null, null, null, back));
        }
    }

    /**
     * On or off, or a clear step in brightness, warmth or colour: the bulbs' own small drift is not a change, and
     * neither is a bulb's first report after a restart, when it was known before its state was. Nor is the level a dark bulb
     * keeps for when it comes on: after a restart the hub may say one and the bulb another, with nobody near it.
     */
    static boolean differs(Light a, Light b) {
        if (a.on() == null || Boolean.FALSE.equals(a.on()) && Boolean.FALSE.equals(b.on())) {
            return false;
        }
        return !Objects.equals(a.on(), b.on())
                || far(a.brightness(), b.brightness(), 3)
                || far(a.warmth(), b.warmth(), 5)
                || far(a.x(), b.x(), 0.01) || far(a.y(), b.y(), 0.01);
    }

    private static boolean far(Number a, Number b, double by) {
        if (a == null || b == null) {
            return false;
        }
        return Math.abs(a.doubleValue() - b.doubleValue()) > by;
    }

    /** The lines from {@code from} to {@code to} (ms since 1970), newest first, at most {@link #MAX_READ}. */
    public synchronized List<Event> between(long from, long to) {
        List<Event> out = new ArrayList<>();
        if (pending != null && pending.at() >= from && pending.at() <= to) {
            out.add(pending);
        }
        for (Event e : read().reversed()) {
            if (out.size() >= MAX_READ) {
                break;
            }
            if (e.at() >= from && e.at() <= to) {
                out.add(e);
            }
        }
        return out;
    }

    /** Every line kept, oldest first, the one still held included: what the labels are worked out from. */
    public synchronized List<Event> all() {
        List<Event> out = read();
        if (pending != null) {
            out.add(pending);
        }
        return out;
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 1000)
    synchronized void tick() {
        if (pending != null && clock.get().toEpochMilli() - pending.at() >= MERGE.toMillis()) {
            flush();
        }
    }

    @PreDestroy
    synchronized void stop() {
        flush();
    }

    @Override
    public synchronized void release() {
        flush();
        heard.clear();
    }

    @Override
    public synchronized void take() {
        heard.clear();
        pickUp();
    }

    private void flush() {
        if (pending != null) {
            Event e = pending;
            pending = null;
            write(e);
            keepNow();
        }
    }

    /** What {@link #nowFile} holds: {@code ours} as ms since 1970. */
    private record Now(Event pending, Map<String, Long> ours) {
    }

    private void keepNow() {
        if (nowFile == null || !standby.active()) {
            // Handed over: the line just written is in the history, and what is ours was kept as it was sent.
            return;
        }
        Map<String, Long> until = new HashMap<>();
        ours.forEach((b, t) -> until.put(b, t.toEpochMilli()));
        try {
            Path tmp = nowFile.resolveSibling(nowFile.getFileName() + ".tmp");
            if (tmp.toAbsolutePath().getParent() != null) {
                Files.createDirectories(tmp.toAbsolutePath().getParent());
            }
            Files.writeString(tmp, JSON.writeValueAsString(new Now(pending, until)), StandardCharsets.UTF_8);
            Files.move(tmp, nowFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not keep what the lights' history holds back in {}: {}", nowFile, e.getMessage());
        }
    }

    /** Goes on from where the copy before stopped. */
    private void pickUp() {
        ours.clear();
        pending = null;
        if (nowFile == null || !Files.exists(nowFile)) {
            return;
        }
        try {
            Now n = JSON.readValue(Files.readString(nowFile, StandardCharsets.UTF_8), Now.class);
            Instant now = clock.get();
            if (n.ours() != null) {
                n.ours().forEach((b, t) -> {
                    if (t != null && t >= now.toEpochMilli()) {
                        ours.put(b, Instant.ofEpochMilli(t));
                    }
                });
            }
            // It may have been written just before the stop: a history that ends in it has it.
            List<Event> kept = n.pending() == null ? List.of() : read();
            pending = kept.stream().skip(Math.max(0, kept.size() - 5)).anyMatch(e -> e.equals(n.pending())) ? null : n.pending();
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read what the lights' history held back in {}: {}", nowFile, e.getMessage());
        }
    }

    private void write(Event e) {
        if (file == null) {
            return;
        }
        try {
            if (file.toAbsolutePath().getParent() != null) {
                Files.createDirectories(file.toAbsolutePath().getParent());
            }
            Files.writeString(file, JSON.writeValueAsString(e) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ex) {
            log.warn("Could not keep a line of the lights' history in {}: {}", file, ex.getMessage());
        }
    }

    private List<Event> read() {
        List<Event> out = new ArrayList<>();
        if (file == null || !Files.exists(file)) {
            return out;
        }
        try {
            for (String l : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (l.isBlank()) {
                    continue;
                }
                try {
                    out.add(JSON.readValue(l, Event.class));
                } catch (RuntimeException bad) {
                    // A half-written last line after a crash: the others are still worth showing.
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the lights' history", e);
        }
        return out;
    }

    /** Drops lines older than {@link #KEEP_DAYS}, at start-up. */
    private void trim() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        long cut = clock.get().minus(Duration.ofDays(KEEP_DAYS)).toEpochMilli();
        try {
            List<Event> all = read();
            if (all.isEmpty() || all.get(0).at() >= cut) {
                return;
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            StringBuilder sb = new StringBuilder();
            for (Event e : all) {
                if (e.at() >= cut) {
                    sb.append(JSON.writeValueAsString(e)).append('\n');
                }
            }
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not trim the lights' history in {}: {}", file, e.getMessage());
        }
    }
}
