package work.osmosis.homecontrol.laundry;

import work.osmosis.homecontrol.home.Home;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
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
import work.osmosis.homecontrol.notify.Ntfy;
import work.osmosis.homecontrol.notify.SiteAddress;
import work.osmosis.homecontrol.notify.WebPush;

/**
 * The washer and the dryer: tells the owner's phone when one has finished, names the program each is on, keeps
 * what a cycle has used, counts the cycles, says when a machine needs looking after, and passes on what the page
 * asks of a machine (start, pause, stop, a program, a setting, an option, on or off).
 *
 * <p>Every decision lives here, on the VPS; the Pi's laundry bridge only reports what each machine says and
 * passes commands on. A machine is "done" when it goes from a cycle under way to finished. A finished state
 * heard without a cycle before it (the Pi came back, and no cycle was known) is not news and sends nothing.
 * Neither machine says "finished" by itself. With nobody at it, it switches itself off in its last minute, or it
 * goes on saying "running, one minute left" at 100% with no stage, for half an hour if its door stays shut. Both
 * count as the end, at once; while it still says "running" nothing is sent to it.
 *
 * <p>Looking after them: the washer wants an empty Drum Clean every so many washes, so
 * the washes since the last one are counted and the phone is told when it is time, and again at each wash's end
 * until it has been run; the dryer's lint filter wants a clean after every cycle, which is due from a cycle's end
 * until the owner says it is done or loads the next, and the phone is told at that end. Those are the only things
 * the phone is told about the machines: a program ending, or a Rinse+Spin not following, shows in the app only
 * (the owner's choice, 2026-12-12).
 *
 * <p>A Rinse+Spin after every wash, when that rule is on: at a wash's end the washer is given the Rinse+Spin
 * program and then started. The washer only takes a start from afar while Smart Control is on at its own panel,
 * so without it the wash simply ends there. Nothing is ever sent to a machine in the middle of a cycle.
 *
 * <p>What the page asks goes to a machine one thing at a time, half a second apart: a machine that is given a
 * program needs a moment before it takes that program's settings, and one being switched on before it takes a
 * program. A program's settings go together in one message. What is still waiting is dropped the moment the machine starts a cycle.
 *
 * <p>The dryer's anti-crease is always on: the dryer clears it after each load, so whenever it
 * reports it off between cycles it is put back on, and every program, preset or repeat sent to the dryer ends with
 * it. It can't be switched off from the page.
 *
 * <p>All of it is kept on the disk, so a copy of the app that starts in the middle of a cycle still knows it
 * began, when, and what the machine's meters read then; that it ended, when that happened with no app running; and
 * what was still to be sent to a machine, which goes on its way unless it was asked for more than {@link #OLD_MS} ago.
 */
@Service
@org.springframework.context.annotation.DependsOn("homeFile")
public class Laundry implements Handover {

    private static final Logger log = LoggerFactory.getLogger(Laundry.class);

    /**
     * What the page asks: {@code action} start, pause or stop; "program" with the program's {@code code}; "set"
     * with a {@code setting}'s or an option's key and the {@code value} to give it; "power" with {@code value} on
     * or off; "cleaned" (the drum clean has been run, or the filter cleaned); or "rinseAfter" with {@code value}
     * on or off.
     */
    public record Request(String action, String code, String setting, String value) {
        public Request(String action) {
            this(action, null, null, null);
        }
    }

    /** A command that was refused, with the reason the page shows. */
    public static class Refused extends RuntimeException {
        Refused(String reason) {
            super(reason);
        }
    }

    /** A cycle as it is kept: when it began and ended, the machine's meters when it began, and its program. */
    record Track(Long startedAt, Long endedAt, Integer startWh, Integer startLitres, String course) {
        boolean open() {
            return endedAt == null;
        }
    }

    /** What is kept about one machine: its cycle, the cycles it has finished, and what looking after it is due. */
    private static final class Kept {
        Track track;
        /** Cycles of any kind seen running to their end. */
        int total;
        /** Washer: washes since the last drum clean. */
        int since;
        /** Dryer: the filter wants a clean. */
        boolean due;
        /** The program it last ran, and the settings it ran on (the app's key, the machine's word). */
        String lastCourse;
        Map<String, String> lastUses = Map.of();
        /** While its cycle runs: whether it said it was in its last minutes, and when it should be done. */
        boolean nearEnd;
        Long finishAt;
    }

    /**
     * The Rinse+Spin being put on after a wash: the step it is at and since when. "wait" while the washer still
     * calls itself running, then "program", "spin" and "start" once each has been sent. {@code spin} is the fastest
     * spin it may have, the wash's own (null when the wash's spin wasn't seen): a gentle wash stays gentle.
     */
    record Follow(String step, long since, String spin) {

        Follow at(String step, long since) {
            return new Follow(step, since, spin);
        }
    }

    static final Set<String> ACTIONS = Set.of("start", "pause", "stop", "program", "preset", "again", "set", "power", "cleaned", "rinseAfter");
    static final Set<String> MACHINES = Set.of("washer", "dryer");
    static final int BURST = 4;
    static final double PER_SECOND = 1;
    static final String RINSE_SPIN = "08";
    static final String DRUM_CLEAN = "74";
    /** The gentlest spin that is a spin: what follows a wash that held its water or didn't spin at all. */
    static final String GENTLEST_SPIN = "400";
    /** How long the washer gets to take the Rinse+Spin and start it before the phone hears the wash is done. */
    static final long FOLLOW_MS = 90_000;
    /**
     * How long a washer that still calls itself running after its wash gets to let go by itself. After a wash nobody
     * comes to, it holds its end for hours and ignores every program and start until it is told to stop; that stop is then sent.
     */
    static final long LET_GO_MS = 90_000;
    /**
     * How long a machine told to let go of its ended cycle gets before what was to follow is dropped. The dryer lets go
     * of its Wrinkle Prevent in 5 seconds (2026-12-26), the washer of its wash in up to 40.
     */
    static final long RELEASE_MS = 60_000;
    /** What a machine still holding its ended cycle can be told: it is stopped first, and takes the rest once it let go. */
    private static final Set<String> LETS_GO = Set.of("stop", "power", "program", "preset", "again");
    /**
     * The pause between two things sent to one machine. Tried on both on 2026-12-23: a program and its settings 0.3 s
     * apart end up just as they do 3 s apart.
     */
    static final long GAP_MS = 500;
    /** What was still to be sent when the app stopped is sent by the next one only this soon after it was asked for. */
    static final long OLD_MS = 45_000;
    /** The app was gone for no longer than this: a cycle found under way that was not there before has just begun. */
    static final long BRIEF_MS = 5 * 60_000;
    /** A wash that ended this long before the app was back gets no Rinse+Spin any more: it may have been taken out. */
    static final long LATE_MS = 10 * 60_000;
    /** The dryer's anti-crease, kept on; a program that won't take it is asked again only after this long. */
    static final String CREASE = "wrinklePrevent";
    static final long CREASE_AGAIN_MS = 10 * 60_000;
    private static final String DRYER = "dryer";
    private static final String WASHER = "washer";
    private static final String PREFIX = "x.com.samsung.da.";
    /** Each setting's own name on the machine. */
    private static final Map<String, String> SETTING_NAMES = Map.of("temperature", "waterTemperature", "spin", "spinLevel",
            "rinses", "rinseCycles", "dryLevel", "dryLevel", "dryTime", "dryTime", "wrinklePrevent", "wrinklePrevent");

    private final LaundryGateway gateway;
    private final WebPush push;
    private final Ntfy ntfy;
    private final Path file;
    private final Supplier<Instant> clock;
    private final ScheduledExecutorService timer;
    private final ObjectMapper json = new ObjectMapper();
    private Standby standby = Standby.alone();
    /** A drum clean is due every this many washes. */
    int drumCleanEvery = 30;
    /** Whether each machine had a cycle under way, one that had not run out, when it last reported. */
    private final Map<String, Boolean> wasBusy = new HashMap<>();
    /** The machines not heard from since the file was read, and of those the ones whose last word is too old to go by. */
    private final Set<String> unheard = new HashSet<>();
    private final Set<String> unsure = new HashSet<>();
    private final Map<String, Kept> kept = new HashMap<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private boolean rinseAfter = true;
    private Follow follow;
    /** What is still to be sent to each machine, in order, and when the last thing went. */
    private final Map<String, Deque<String>> waiting = new HashMap<>();
    private final Map<String, Long> sentAt = new HashMap<>();
    /** When what is waiting was asked for; kept apart for what an app that stopped had not sent yet. */
    private final Map<String, Long> askedAt = new HashMap<>();
    private final Set<String> leftOver = new HashSet<>();
    /** When a machine still holding its ended cycle was told to let go of it. */
    private final Map<String, Long> released = new HashMap<>();
    private final Set<String> timed = new HashSet<>();
    /** When the dryer was last told to put its anti-crease back on, by the program on its dial. */
    private final Map<String, Long> creaseAsked = new HashMap<>();
    private double tokens = BURST;
    private long last = System.nanoTime();

    @Autowired
    public Laundry(LaundryGateway gateway, WebPush push, Ntfy ntfy,
                   @Value("${home.laundry.file:data/laundry.json}") String file,
                   @Value("${home.laundry.drum-clean-every:30}") int drumCleanEvery, Standby standby) {
        this(gateway, push, ntfy, file.isBlank() ? null : Path.of(file), Instant::now,
                Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "laundry");
                    t.setDaemon(true);
                    return t;
                }));
        this.drumCleanEvery = drumCleanEvery;
        this.standby = standby;
    }

    Laundry(LaundryGateway gateway, WebPush push, Ntfy ntfy) {
        this(gateway, push, ntfy, null, Instant::now);
    }

    Laundry(LaundryGateway gateway, WebPush push, Ntfy ntfy, Path file, Supplier<Instant> clock) {
        this(gateway, push, ntfy, file, clock, null);
    }

    private Laundry(LaundryGateway gateway, WebPush push, Ntfy ntfy, Path file, Supplier<Instant> clock,
                    ScheduledExecutorService timer) {
        this.gateway = gateway;
        this.push = push;
        this.ntfy = ntfy;
        this.file = file;
        this.clock = clock;
        this.timer = timer;
    }

    @PostConstruct
    void start() {
        load();
        gateway.listenLaundry(this::changed);
        if (timer != null) {
            // A washer that never answers reports nothing new, so the wait for it is ended by the clock.
            timer.scheduleWithFixedDelay(this::tick, 15, 15, TimeUnit.SECONDS);
        }
    }

    @PreDestroy
    void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    @Override
    public synchronized void release() {
        save();
    }

    @Override
    public synchronized void take() {
        load();
    }

    /**
     * The machines, washer first, each with its program's name, the programs it can be put on, its cycle, what
     * looking after it is due, and for the washer whether a Rinse+Spin follows each wash.
     */
    public synchronized List<Machine> machines() {
        return gateway.machines().stream().map(this::dressed).toList();
    }

    /**
     * Whether this machine's cycle has run out while the machine still calls itself running: it says so itself,
     * or it had already finished and is still in that last stretch (a cycle never starts with two minutes left).
     */
    private synchronized boolean ranOut(Machine m) {
        return m.ranOut() || m.lastStretch() && Boolean.FALSE.equals(wasBusy.get(m.id()));
    }

    private Machine dressed(Machine raw) {
        Machine m = ranOut(raw) ? raw.asFinished() : raw;
        String name = Programs.name(m.id(), m.course());
        boolean washer = m.id().equals(WASHER);
        Kept k = kept(m.id());
        Machine.Care care = washer ? new Machine.Care(k.since, drumCleanEvery, k.since >= drumCleanEvery, k.total)
                : new Machine.Care(null, null, k.due, k.total);
        return m.with(name != null ? name : m.program(), cycle(m, k.track), Programs.of(m.id()), care,
                washer ? (Boolean) rinseAfter : null, Options.switched(m.id()), Presets.of(m.id()), again(m.id(), k));
    }

    /**
     * What the machine last ran, as something to tap: the program and every setting it ran on. Named and drawn
     * as the owner's preset when it is one of them exactly; nothing when the program is one that can't be picked
     * from afar.
     */
    private static Presets.Preset again(String id, Kept k) {
        if (k.lastCourse == null || !Programs.has(id, k.lastCourse)) {
            return null;
        }
        List<Presets.Use> uses = k.lastUses.entrySet().stream().filter(e -> !e.getKey().equals(CREASE))
                .map(e -> new Presets.Use(e.getKey(), e.getValue())).toList();
        String program = Programs.name(id, k.lastCourse);
        for (Presets.Preset p : Presets.of(id)) {
            if (p.code().equals(k.lastCourse)
                    && p.uses().stream().allMatch(u -> u.value().equals(k.lastUses.get(u.key())))) {
                return new Presets.Preset("again", p.name(), p.code(), program, uses, p.load(), p.detergent(), p.softener(),
                        p.note(), p.icon(), false);
            }
        }
        return new Presets.Preset("again", program, k.lastCourse, program, uses, null, null, null, null, "again", false);
    }

    private Kept kept(String id) {
        return kept.computeIfAbsent(id, x -> new Kept());
    }

    /** What the cycle under way, or the last one, has used: the machine's meters now less what they read at its start. */
    private static Machine.Cycle cycle(Machine m, Track t) {
        if (t == null || t.startedAt() == null) {
            return null;
        }
        Machine.Detail d = m.detail();
        Integer wh = d == null || d.energyWh() == null || t.startWh() == null ? null : Math.max(0, d.energyWh() - t.startWh());
        Integer litres = d == null || d.waterLitres() == null || t.startLitres() == null ? null
                : Math.max(0, d.waterLitres() - t.startLitres());
        return new Machine.Cycle(t.startedAt(), t.endedAt(), wh, litres);
    }

    /** Called after a machine's report changed, once "done" has been dealt with. */
    public void listen(Runnable onChange) {
        listeners.add(onChange);
    }

    void changed() {
        List<String> heard = new ArrayList<>();
        synchronized (this) {
            if (!standby.active()) {
                // The other copy hears this too, and deals with it.
                return;
            }
            boolean dirty = false;
            long now = clock.get().toEpochMilli();
            for (Machine m : gateway.machines()) {
                // Off or out of reach says nothing about the cycle: keep what was known until it reports again.
                if (!m.available()) {
                    continue;
                }
                Boolean before = wasBusy.get(m.id());
                // A machine that has run its cycle out goes on calling itself running, sometimes for half an hour:
                // the cycle is over the moment it says so, not when its door is opened.
                boolean under = m.busy() && !ranOut(m);
                wasBusy.put(m.id(), under);
                Kept k = kept(m.id());
                Track t = k.track;
                boolean first = unheard.remove(m.id()), sure = !unsure.remove(m.id());
                if (under && !Boolean.TRUE.equals(before)) {
                    // A cycle seen starting is kept with the meters' readings; one already under way when this app
                    // first looked is kept too, without a start, so its end still counts after a restart.
                    boolean seen = Boolean.FALSE.equals(before) && sure;
                    Machine.Detail d = m.detail();
                    k.track = new Track(seen ? (Long) now : null, null, seen && d != null ? d.energyWh() : null,
                            seen && d != null ? d.waterLitres() : null, m.course());
                    if (!m.id().equals(WASHER)) {
                        // A new load is drying: the filter that was due belonged to the last one.
                        k.due = false;
                    }
                    dirty = true;
                } else if (under && t != null && t.open() && t.course() == null && m.course() != null) {
                    k.track = new Track(t.startedAt(), null, t.startWh(), t.startLitres(), m.course());
                    dirty = true;
                } else if (!under && t != null && t.open()) {
                    k.track = new Track(t.startedAt(), now, t.startWh(), t.startLitres(), t.course());
                    dirty = true;
                }
                dirty |= remember(m, k);
                keepCreaseOn(m, now);
                // The washer can switch itself off at the end without ever saying "finished": a cycle that stops in
                // its last minutes ran to its end. One stopped by hand earlier did not.
                boolean ended = m.state().equals("finished") || m.busy() && !under
                        || !m.busy() && k.nearEnd
                        // Nor does it say so to an app that was gone for those last minutes.
                        || !m.busy() && first && k.finishAt != null && now >= k.finishAt - 2 * 60_000;
                boolean late = first && !m.busy() && k.finishAt != null && now - k.finishAt > LATE_MS;
                dirty |= ending(m, k, under);
                if (Boolean.TRUE.equals(before) && ended) {
                    finished(m, k, t != null && t.course() != null ? t.course() : m.course(), now, late);
                    dirty = true;
                }
                if (leftOver.contains(m.id())) {
                    heard.add(m.id());
                }
            }
            if (follow(now) || dirty) {
                save();
            }
        }
        heard.forEach(id -> next(id, true));
        listeners.forEach(Runnable::run);
    }

    /**
     * Keeps how near its end a running machine is, for an app that starts after that end; true when it changed. The
     * end it works out moves by seconds with every report: only a minute or more is a change.
     */
    private static boolean ending(Machine m, Kept k, boolean under) {
        Integer progress = m.detail() == null ? null : m.detail().progress();
        boolean near = under && (m.minutesLeft() != null && m.minutesLeft() <= 2 || progress != null && progress >= 99);
        Long at = under && m.state().equals("running") ? m.finishAt() : null;
        boolean moved = at == null ? k.finishAt != null : k.finishAt == null || Math.abs(at - k.finishAt) >= 60_000;
        if (near == k.nearEnd && !moved) {
            return false;
        }
        k.nearEnd = near;
        k.finishAt = moved ? at : k.finishAt;
        return true;
    }

    /**
     * Keeps the program a running machine is on, with its settings, so it can be put on again later; true when
     * that changed. A Rinse+Spin (this app adds one after every wash) and a Drum Clean are not a wash to repeat:
     * they leave what was kept alone.
     */
    private boolean remember(Machine m, Kept k) {
        if (!m.busy() || m.course() == null || m.detail() == null
                || m.id().equals(WASHER) && (RINSE_SPIN.equals(m.course()) || DRUM_CLEAN.equals(m.course()))) {
            return false;
        }
        Map<String, String> uses = new LinkedHashMap<>();
        for (Machine.Setting s : m.detail().settings()) {
            // "None" is the machine's word for a setting this program doesn't have.
            // Anti-crease isn't a choice: it is always put on.
            if (SETTING_NAMES.containsKey(s.key()) && !s.key().equals(CREASE) && s.choices().contains(s.value())) {
                uses.put(s.key(), s.value());
            }
        }
        if (m.course().equals(k.lastCourse) && uses.equals(k.lastUses)) {
            return false;
        }
        k.lastCourse = m.course();
        k.lastUses = uses;
        return true;
    }

    /**
     * A cycle ran to its end: count it, note what is due (telling the phone), and add the Rinse+Spin after a wash,
     * unless that end was long ago ({@code late}).
     */
    private void finished(Machine m, Kept k, String course, long now, boolean late) {
        log.info("The {} has finished", m.id());
        k.total++;
        if (!m.id().equals(WASHER)) {
            k.due = true;
            tell("Dryer: clean the filter", "Rinse the lint filter before the next load.", "laundry-filter");
            return;
        }
        if (DRUM_CLEAN.equals(course)) {
            k.since = 0;
            return;
        }
        if (RINSE_SPIN.equals(course)) {
            return;
        }
        k.since++;
        if (k.since >= drumCleanEvery) {
            tell("Washer: Drum Clean due", k.since + " washes since the last one. Run Drum Clean with the drum empty.",
                    "laundry-care");
        }
        if (!rinseAfter) {
            return;
        }
        String spin = spinOf(k, course);
        if (late) {
            log.info("No Rinse+Spin after this wash: it ended a while ago");
        } else if (!m.remoteStart()) {
            log.info("No Rinse+Spin after this wash: Smart Control was off");
        } else if (m.busy()) {
            // It still calls itself running: the program goes on once it lets go, never before.
            follow = new Follow("wait", now, spin);
        } else if (send(WASHER, program(RINSE_SPIN))) {
            log.info("Putting Rinse+Spin on the washer after its wash");
            follow = new Follow("program", now, spin);
        } else {
            log.warn("No Rinse+Spin after this wash: the program could not be sent");
        }
    }

    /**
     * The next step of the Rinse+Spin after a wash, called with the lock held; true when something changed. The
     * start is sent only to a washer that is idle, has taken the program and still has Smart Control on.
     */
    private boolean follow(long now) {
        Follow f = follow;
        if (f == null) {
            return false;
        }
        Machine m = gateway.machines().stream().filter(x -> x.id().equals(WASHER)).findFirst().orElse(null);
        if (m != null && m.available()) {
            if (f.step().equals("wait") && ranOut(m)) {
                if (now - f.since() < LET_GO_MS) {
                    return false;
                }
                // Its wash is over (100%, no stage): a stop only lets go of the ended cycle.
                if (send(WASHER, Map.of("action", "stop"))) {
                    log.info("The washer held the end of its wash; told it to let go");
                    follow = f.at("release", now);
                } else {
                    giveUp("the washer stayed at the end of its wash");
                }
                return true;
            }
            if (f.step().equals("release") && ranOut(m)) {
                if (now - f.since() >= FOLLOW_MS) {
                    giveUp("the washer would not let go of its wash");
                    return true;
                }
                return false;
            }
            if (m.busy()) {
                // The Rinse+Spin is under way, or someone started another program at the washer: either way a
                // cycle is running, and its own end is the news.
                log.info("The washer is running again after its wash ({})", Programs.name(WASHER, m.course()));
                follow = null;
                return true;
            }
            if (m.state().equals("off") || !m.remoteStart()) {
                giveUp("Smart Control went off");
                return true;
            }
            if (now - f.since() >= 2 * FOLLOW_MS) {
                // Only after the app was gone meanwhile: the washer may have been emptied since.
                giveUp("that was too long ago");
                return true;
            }
            if (f.step().equals("wait") || f.step().equals("release")) {
                if (send(WASHER, program(RINSE_SPIN))) {
                    log.info("Putting Rinse+Spin on the washer after its wash");
                    follow = f.at("program", now);
                } else {
                    giveUp("the program could not be sent");
                }
                return true;
            }
            if ((f.step().equals("program") || f.step().equals("spin")) && RINSE_SPIN.equals(m.course())) {
                // Rinse+Spin comes with the machine's own spin, its fastest: after a gentle wash (shoes, wool) it is
                // first turned down to the wash's, and started only once the washer shows it.
                Machine.Setting s = m.setting("spin");
                if (f.step().equals("spin") && (s == null || faster(s.value(), f.spin()))) {
                    return false;
                }
                if (f.spin() != null && s != null && faster(s.value(), f.spin())) {
                    if (!s.choices().contains(f.spin())) {
                        giveUp("the washer has no spin as gentle as the wash's");
                    } else if (send(WASHER, write("washer/vs/0", Map.of(PREFIX + SETTING_NAMES.get("spin"), f.spin())))) {
                        log.info("Turning the Rinse+Spin down to the wash's spin, {}", f.spin());
                        follow = f.at("spin", f.since());
                    } else {
                        giveUp("the spin could not be sent");
                    }
                    return true;
                }
                if (send(WASHER, Map.of("action", "start"))) {
                    follow = f.at("start", f.since());
                } else {
                    giveUp("the start could not be sent");
                }
                return true;
            }
        }
        if (now - f.since() >= FOLLOW_MS) {
            giveUp("the washer did not take it");
            return true;
        }
        return false;
    }

    /**
     * The spin the wash that just ended ran on, as it was kept while it ran; null when it wasn't seen. A wash that
     * held its water or didn't spin at all is followed by the gentlest spin there is: the rinse still drains, and
     * holding the water at the end of the rinse would leave the drum full.
     */
    private static String spinOf(Kept k, String course) {
        String spin = course != null && course.equals(k.lastCourse) ? k.lastUses.get("spin") : null;
        if (spin == null) {
            return null;
        }
        return rpm(spin) > 0 ? spin : GENTLEST_SPIN;
    }

    /** Whether one spin is faster than another; holding the water and no spin count as none. */
    static boolean faster(String spin, String than) {
        return rpm(spin) > rpm(than);
    }

    private static int rpm(String spin) {
        try {
            return Integer.parseInt(spin);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void giveUp(String why) {
        log.warn("No Rinse+Spin after this wash: {}", why);
        follow = null;
    }

    /** The clock's look at a Rinse+Spin that is being put on. */
    void tick() {
        try {
            synchronized (this) {
                if (follow == null || !standby.active() || !follow(clock.get().toEpochMilli())) {
                    return;
                }
                save();
            }
            listeners.forEach(Runnable::run);
        } catch (RuntimeException e) {
            log.warn("Could not look at the washer's Rinse+Spin: {}", e.toString());
        }
    }

    private void tell(String title, String body, String tag) {
        // The ntfy topic is public to anyone who guesses its name, so it never says which machine finished or when.
        if (!push.send(title, body, "/", tag) && !ntfy.send("Home Control", "Open the app to see an alert.", SiteAddress.url())) {
            log.warn("Could not tell the phone: {}", title);
        }
    }

    public void apply(String id, Request r) {
        if (r == null || r.action() == null || !ACTIONS.contains(r.action())) {
            throw new Refused("A machine can be started, paused or stopped, or given a program or a setting");
        }
        if (!standby.active()) {
            throw new IllegalStateException("One moment, the app is updating");
        }
        if (r.action().equals("cleaned") || r.action().equals("rinseAfter")) {
            note(id, r);
            listeners.forEach(Runnable::run);
            return;
        }
        Machine m = gateway.machines().stream().filter(x -> x.id().equals(id)).findFirst().orElse(null);
        if (m == null || !m.available()) {
            throw new IllegalStateException("Can't reach the " + (m == null ? "machine" : m.id()) + " right now");
        }
        boolean held = ranOut(m);
        if (held) {
            // Finished for the owner, but the machine itself still says "running" (the dryer for hours, on its Wrinkle
            // Prevent) and takes nothing but a stop. A washer about to get its Rinse+Spin is left alone.
            if (!LETS_GO.contains(r.action()) || following(m.id())) {
                throw new Refused("The " + m.id() + " is still wrapping up its last cycle. Try again in a minute");
            }
            smartControl(m);
            m = m.asFinished();
        }
        boolean off = m.state().equals("off");
        List<Map<String, Object>> commands = new ArrayList<>();
        // A program or switching on or off starts afresh: what was still waiting for the machine is dropped.
        boolean afresh = false;
        switch (r.action()) {
            case "start" -> {
                if (m.state().equals("running")) {
                    throw new Refused("The " + m.id() + " is already running");
                }
                smartControl(m);
                if (r.value() != null) {
                    // "Finish at": the machine is told how long from now the cycle is to end, then started; it
                    // waits by itself so that it is done at that time.
                    if (m.state().equals("paused")) {
                        throw new Refused("A paused cycle carries on now or not at all");
                    }
                    commands.add(write("operational/state/vs/0", Map.of(PREFIX + "delayEndTime", finishIn(m, r.value()))));
                }
                commands.add(Map.of("action", "start"));
            }
            case "pause" -> {
                if (!m.state().equals("running")) {
                    throw new Refused("The " + m.id() + " isn't running");
                }
                smartControl(m);
                commands.add(Map.of("action", "pause"));
            }
            case "stop" -> {
                if (held) {
                    // Letting go is all there is to it.
                    afresh = true;
                } else if (!m.busy()) {
                    throw new Refused("The " + m.id() + " isn't running");
                } else {
                    smartControl(m);
                    commands.add(Map.of("action", "stop"));
                }
            }
            case "power" -> {
                if (!Options.switched(m.id())) {
                    throw new Refused("The " + m.id() + " is switched on and off at its own button");
                }
                if (r.value() == null || !Set.of("on", "off").contains(r.value())) {
                    throw new Refused("A machine is switched on or off");
                }
                between(m);
                commands.add(power(r.value().equals("on")));
                afresh = true;
            }
            case "program" -> {
                between(m);
                if (!Programs.has(m.id(), r.code())) {
                    throw new Refused("The " + m.id() + " has no such program");
                }
                if (off) {
                    commands.add(switchedOn(m));
                }
                commands.add(program(r.code()));
                creaseOn(m, commands);
                afresh = true;
            }
            case "preset" -> {
                // A shortcut: its program, then each of its settings, one after the other.
                between(m);
                Presets.Preset p = Presets.find(m.id(), r.code());
                if (p == null) {
                    throw new Refused("The " + m.id() + " has no such preset");
                }
                if (off) {
                    commands.add(switchedOn(m));
                }
                commands.add(program(p.code()));
                for (Presets.Use u : p.uses()) {
                    commands.add(write("washer/vs/0", Map.of(PREFIX + SETTING_NAMES.get(u.key()), u.value())));
                }
                creaseOn(m, commands);
                afresh = true;
            }
            case "again" -> {
                // What it last ran, once more: the same program and every setting it ran on.
                between(m);
                Presets.Preset p;
                synchronized (this) {
                    p = again(m.id(), kept(m.id()));
                }
                if (p == null) {
                    throw new Refused("The " + m.id() + " has nothing to repeat yet");
                }
                if (off) {
                    commands.add(switchedOn(m));
                }
                commands.add(program(p.code()));
                for (Presets.Use u : p.uses()) {
                    commands.add(write("washer/vs/0", Map.of(PREFIX + SETTING_NAMES.get(u.key()), u.value())));
                }
                creaseOn(m, commands);
                afresh = true;
            }
            default -> {
                between(m);
                if (r.setting() != null && Options.has(r.setting())) {
                    // An option is the machine's own, whatever is on its dial: both machines take theirs while
                    // switched off too.
                    Machine.Setting o = m.option(r.setting());
                    if (o == null) {
                        throw new Refused("The " + m.id() + " has no such setting");
                    }
                    if (r.value() == null || !o.choices().contains(r.value())) {
                        throw new Refused("The " + m.id() + " can't be set to that");
                    }
                    Map.Entry<String, Map<String, Object>> w = Options.write(o.key(), r.value());
                    commands.add(write(w.getKey(), w.getValue()));
                } else {
                    Machine.Setting s = r.setting() == null ? null : m.setting(r.setting());
                    if (s == null || !SETTING_NAMES.containsKey(s.key())) {
                        throw new Refused("The " + m.id() + " has no such setting");
                    }
                    if (s.key().equals(CREASE) && !"On".equals(r.value())) {
                        throw new Refused("Anti-crease stays on for every load");
                    }
                    if (r.value() == null || !s.choices().contains(r.value())) {
                        throw new Refused("The " + m.id() + " can't be set to that");
                    }
                    if (off) {
                        commands.add(switchedOn(m));
                    }
                    commands.add(write("washer/vs/0", Map.of(PREFIX + SETTING_NAMES.get(s.key()), r.value())));
                }
            }
        }
        take1();
        if (m.busy()) {
            // A cycle is under way (pause, stop, or going on after a pause): nothing was waiting for it, and this
            // can't wait either.
            synchronized (this) {
                drop(m.id());
            }
            gateway.tellMachine(m.id(), json.writeValueAsString(commands.get(0)));
            return;
        }
        synchronized (this) {
            Deque<String> q = waiting.computeIfAbsent(m.id(), x -> new ArrayDeque<>());
            if (afresh) {
                q.clear();
            }
            together(commands).forEach(c -> q.add(json.writeValueAsString(c)));
            askedAt.put(m.id(), clock.get().toEpochMilli());
            leftOver.remove(m.id());
            kept(m.id());
            save();
        }
        if (held) {
            letGo(m.id());
        }
        next(m.id(), false);
    }

    private synchronized boolean following(String id) {
        return id.equals(WASHER) && follow != null;
    }

    /** Tells a machine to let go of its ended cycle, once: a second tap while it does so only changes what follows. */
    private void letGo(String id) {
        long now = clock.get().toEpochMilli();
        synchronized (this) {
            if (now - released.getOrDefault(id, Long.MIN_VALUE / 2) < RELEASE_MS) {
                return;
            }
            released.put(id, now);
            sentAt.put(id, now);
            save();
        }
        try {
            gateway.tellMachine(id, json.writeValueAsString(Map.of("action", "stop")));
            log.info("Told the {} to let go of its ended cycle", id);
        } catch (IllegalStateException e) {
            synchronized (this) {
                released.remove(id);
                drop(id);
            }
            throw e;
        }
    }

    /**
     * Sends the next thing waiting for this machine once its turn has come, and comes back for the rest. A
     * machine that has started a cycle meanwhile, or has gone, gets nothing more. {@code later} is the clock's
     * own call: there is nobody to tell that the house can't be reached.
     */
    synchronized void next(String id, boolean later) {
        Deque<String> q = waiting.get(id);
        // Handed over: what is left is on the disk, and the other copy sends it.
        if (q == null || q.isEmpty() || !standby.active()) {
            return;
        }
        long now = clock.get().toEpochMilli();
        long wait = sentAt.getOrDefault(id, Long.MIN_VALUE / 2) + GAP_MS - now;
        if (wait > 0) {
            again(id, wait);
            return;
        }
        Machine m = gateway.machines().stream().filter(x -> x.id().equals(id)).findFirst().orElse(null);
        if (m != null && ranOut(m) && now - released.getOrDefault(id, Long.MIN_VALUE / 2) < RELEASE_MS) {
            // Told to let go of its ended cycle, and not there yet.
            again(id, GAP_MS);
            return;
        }
        // Everything that waits is for a machine between cycles: one that has started gets nothing more.
        if (m == null || !m.available() || m.busy() || leftOver.contains(id) && now - askedAt.getOrDefault(id, 0L) > OLD_MS) {
            log.info("Dropping what was still to be sent to the {}", id);
            drop(id);
            return;
        }
        try {
            gateway.tellMachine(id, q.peek());
        } catch (IllegalStateException e) {
            if (!standby.active()) {
                // The house changed hands this very moment: it stays on the disk for the other copy.
                return;
            }
            drop(id);
            if (!later) {
                throw e;
            }
            log.warn("Could not send to the {}: {}", id, e.getMessage());
            return;
        }
        q.poll();
        sentAt.put(id, now);
        save();
        if (!q.isEmpty()) {
            again(id, GAP_MS);
        }
    }

    /** Called with the lock held: nothing more goes to this machine. */
    private void drop(String id) {
        leftOver.remove(id);
        Deque<String> q = waiting.remove(id);
        if (q != null && !q.isEmpty()) {
            save();
        }
    }

    /** Called with the lock held: has the clock come back for this machine, once. */
    private void again(String id, long ms) {
        if (timer == null || !timed.add(id)) {
            return;
        }
        timer.schedule(() -> {
            synchronized (this) {
                timed.remove(id);
            }
            try {
                next(id, true);
            } catch (RuntimeException e) {
                log.warn("Could not send to the {}: {}", id, e.toString());
            }
        }, ms, TimeUnit.MILLISECONDS);
    }

    /** What the owner tells the app rather than a machine: the cleaning is done, or the Rinse+Spin rule goes on or off. */
    private synchronized void note(String id, Request r) {
        if (!MACHINES.contains(id)) {
            throw new Refused("There is no such machine");
        }
        if (r.action().equals("cleaned")) {
            Kept k = kept(id);
            k.since = 0;
            k.due = false;
        } else {
            if (!id.equals(WASHER) || r.value() == null || !Set.of("on", "off").contains(r.value())) {
                throw new Refused("Rinse+Spin after each wash is the washer's, and is on or off");
            }
            rinseAfter = r.value().equals("on");
            if (!rinseAfter && follow != null) {
                // Switched off while one was being put on: nothing more is sent, and the wash is simply done.
                follow = null;
            }
        }
        save();
    }

    /**
     * How long from now, as the machines take it ("05:30:00"), until the clock time {@code at} ("18:30", at home) next
     * comes round. Refused when that is sooner than the program on the dial takes.
     */
    String finishIn(Machine m, String at) {
        LocalTime end;
        try {
            end = LocalTime.parse(at);
        } catch (DateTimeParseException e) {
            throw new Refused("A finish time is a time of day, like 18:30");
        }
        ZonedDateTime now = clock.get().atZone(Home.zoneId());
        ZonedDateTime then = now.with(end).withSecond(0).withNano(0);
        if (!then.isAfter(now)) {
            then = then.plusDays(1);
        }
        // To the nearest minute: a few seconds past the minute must not take one off.
        long minutes = (Duration.between(now, then).toSeconds() + 30) / 60;
        Integer takes = m.minutesLeft();
        if (takes != null && minutes < takes) {
            throw new Refused("The " + m.id() + " needs until "
                    + now.plusMinutes(takes).format(DateTimeFormatter.ofPattern("HH:mm")) + " at the earliest");
        }
        return String.format("%02d:%02d:00", minutes / 60, minutes % 60);
    }

    /** Settings that follow each other as one message: the machine takes them all at once. */
    private static List<Map<String, Object>> together(List<Map<String, Object>> commands) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> c : commands) {
            Map<String, Object> last = out.isEmpty() ? null : out.getLast();
            if (last != null && "washer/vs/0".equals(c.get("path")) && "washer/vs/0".equals(last.get("path"))) {
                Map<String, Object> body = new LinkedHashMap<>();
                ((Map<?, ?>) last.get("body")).forEach((k, v) -> body.put((String) k, v));
                ((Map<?, ?>) c.get("body")).forEach((k, v) -> body.put((String) k, v));
                out.set(out.size() - 1, write("washer/vs/0", body));
            } else {
                out.add(c);
            }
        }
        return out;
    }

    /** The dryer's anti-crease, put on after a program and its settings, for a dryer that has it. */
    private static void creaseOn(Machine m, List<Map<String, Object>> commands) {
        if (m.id().equals(DRYER)) {
            commands.add(crease());
        }
    }

    private static Map<String, Object> crease() {
        return write("washer/vs/0", Map.of(PREFIX + SETTING_NAMES.get(CREASE), "On"));
    }

    /**
     * Called with the lock held, on each report: a dryer between cycles that says its anti-crease is off gets it put
     * back on, once per program on its dial (again after {@link #CREASE_AGAIN_MS} if it didn't take), and never while
     * something the page asked for is still on its way to it.
     */
    private void keepCreaseOn(Machine m, long now) {
        Machine.Setting s = m.setting(CREASE);
        if (!m.id().equals(DRYER) || m.busy() || s == null || s.value().equals("On") || !standby.active()) {
            return;
        }
        Deque<String> q = waiting.get(m.id());
        String course = String.valueOf(m.course());
        Long asked = creaseAsked.get(course);
        if (q != null && !q.isEmpty() || now - sentAt.getOrDefault(m.id(), Long.MIN_VALUE / 2) < GAP_MS
                || asked != null && now - asked < CREASE_AGAIN_MS) {
            return;
        }
        creaseAsked.put(course, now);
        sentAt.put(m.id(), now);
        save();
        log.info("Putting the dryer's anti-crease back on");
        send(m.id(), crease());
    }

    /** One word of the machine's own: it puts the program on and sets that program's usual settings. */
    private static Map<String, Object> program(String code) {
        return write("course/vs/0", Map.of(PREFIX + "options", List.of("Course_" + code)));
    }

    private static Map<String, Object> power(boolean on) {
        return write("power/vs/0", Map.of(PREFIX + "power", on ? "On" : "Off"));
    }

    /** Switching this machine on, for one that is off; refused for a machine that only its own button switches on. */
    private static Map<String, Object> switchedOn(Machine m) {
        if (!Options.switched(m.id())) {
            throw new Refused("Switch the " + m.id() + " on at its button first");
        }
        return power(true);
    }

    private static Map<String, Object> write(String path, Map<String, Object> body) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("action", "set");
        command.put("path", path);
        command.put("body", body);
        return command;
    }

    /** Sends by itself, as the Rinse+Spin rule does: a house that can't be reached is an answer, not an error. */
    private boolean send(String id, Map<String, Object> command) {
        try {
            gateway.tellMachine(id, json.writeValueAsString(command));
            return true;
        } catch (IllegalStateException | JacksonException e) {
            log.warn("Could not send to the {}: {}", id, e.getMessage());
            return false;
        }
    }

    /** The machine only does what it is told from afar while Smart Control is on at its own panel. */
    private static void smartControl(Machine m) {
        if (!m.remoteStart()) {
            throw new Refused("Press Smart Control on the " + m.id() + " first");
        }
    }

    /** A program, a setting or the power is only changed between cycles. */
    private static void between(Machine m) {
        if (m.busy()) {
            throw new Refused("The " + m.id() + " is in the middle of a cycle");
        }
    }

    static String name(String id) {
        return id.isEmpty() ? id : Character.toUpperCase(id.charAt(0)) + id.substring(1);
    }

    private synchronized void take1() {
        long now = System.nanoTime();
        tokens = Math.min(BURST, tokens + (now - last) / 1e9 * PER_SECOND);
        last = now;
        if (tokens < 1) {
            throw new Refused("Too many changes at once");
        }
        tokens -= 1;
    }

    /**
     * Called with the lock held (or before anything else runs): what the file says replaces what is in memory.
     * A cycle still open in the file was under way, any other was over.
     */
    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            JsonNode n = json.readTree(Files.readString(file, StandardCharsets.UTF_8));
            kept.clear();
            follow = null;
            wasBusy.clear();
            unheard.clear();
            unsure.clear();
            waiting.clear();
            askedAt.clear();
            leftOver.clear();
            released.clear();
            creaseAsked.clear();
            Long left = whole(n.path("rules"), "at");
            boolean brief = left != null && clock.get().toEpochMilli() - left <= BRIEF_MS;
            for (Map.Entry<String, JsonNode> e : n.properties()) {
                JsonNode t = e.getValue();
                if (e.getKey().equals("rules")) {
                    rinseAfter = t.path("rinseAfter").asBoolean(true);
                    t.path("creaseAsked").properties().forEach(c -> creaseAsked.put(c.getKey(), c.getValue().asLong(0)));
                    Long since = whole(t.path("follow"), "since");
                    if (since != null && t.path("follow").path("step").isString()) {
                        JsonNode spin = t.path("follow").path("spin");
                        follow = new Follow(t.path("follow").path("step").asString(), since,
                                spin.isString() ? spin.asString() : null);
                    }
                    continue;
                }
                Kept k = kept(e.getKey());
                if (t.has("startedAt") || t.has("endedAt")) {
                    k.track = new Track(whole(t, "startedAt"), whole(t, "endedAt"),
                            t.path("startWh").isNumber() ? (Integer) t.path("startWh").asInt() : null,
                            t.path("startLitres").isNumber() ? (Integer) t.path("startLitres").asInt() : null,
                            t.path("course").isString() ? t.path("course").asString() : null);
                }
                unheard.add(e.getKey());
                if (k.track != null) {
                    wasBusy.put(e.getKey(), k.track.open());
                }
                if (!brief) {
                    unsure.add(e.getKey());
                }
                k.nearEnd = t.path("nearEnd").asBoolean(false);
                k.finishAt = whole(t, "finishAt");
                if (whole(t, "released") != null) {
                    released.put(e.getKey(), whole(t, "released"));
                }
                if (whole(t, "askedAt") != null && !t.path("waiting").isEmpty()) {
                    Deque<String> q = new ArrayDeque<>();
                    t.path("waiting").forEach(c -> q.add(c.asString("")));
                    waiting.put(e.getKey(), q);
                    askedAt.put(e.getKey(), whole(t, "askedAt"));
                    leftOver.add(e.getKey());
                }
                JsonNode last = t.path("last");
                if (last.path("course").isString()) {
                    k.lastCourse = last.path("course").asString();
                    Map<String, String> uses = new LinkedHashMap<>();
                    for (Map.Entry<String, JsonNode> u : last.path("uses").properties()) {
                        if (SETTING_NAMES.containsKey(u.getKey()) && u.getValue().isString()) {
                            uses.put(u.getKey(), u.getValue().asString());
                        }
                    }
                    k.lastUses = uses;
                }
                k.total = t.path("total").asInt(0);
                k.since = t.path("since").asInt(0);
                k.due = t.path("due").asBoolean(false);
            }
        } catch (IOException | JacksonException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
        }
    }

    private static Long whole(JsonNode n, String field) {
        return n.path(field).isNumber() ? (Long) n.path(field).asLong() : null;
    }

    /** Called with the lock held. */
    private void save() {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Map<String, Object> out = new LinkedHashMap<>();
            kept.forEach((id, k) -> {
                Map<String, Object> one = new LinkedHashMap<>();
                if (k.track != null) {
                    one.put("startedAt", k.track.startedAt());
                    one.put("endedAt", k.track.endedAt());
                    one.put("startWh", k.track.startWh());
                    one.put("startLitres", k.track.startLitres());
                    one.put("course", k.track.course());
                }
                if (k.lastCourse != null) {
                    Map<String, Object> last = new LinkedHashMap<>();
                    last.put("course", k.lastCourse);
                    last.put("uses", k.lastUses);
                    one.put("last", last);
                }
                one.put("total", k.total);
                one.put("since", k.since);
                one.put("due", k.due);
                if (k.nearEnd) {
                    one.put("nearEnd", true);
                }
                if (k.finishAt != null) {
                    one.put("finishAt", k.finishAt);
                }
                if (released.containsKey(id)) {
                    one.put("released", released.get(id));
                }
                Deque<String> q = waiting.get(id);
                if (q != null && !q.isEmpty()) {
                    one.put("waiting", q);
                    one.put("askedAt", askedAt.get(id));
                }
                out.put(id, one);
            });
            Map<String, Object> rules = new LinkedHashMap<>();
            // When this was written: how long nobody watched the machines, for the app that reads it.
            rules.put("at", clock.get().toEpochMilli());
            rules.put("rinseAfter", rinseAfter);
            if (!creaseAsked.isEmpty()) {
                rules.put("creaseAsked", creaseAsked);
            }
            if (follow != null) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("step", follow.step());
                f.put("since", follow.since());
                if (follow.spin() != null) {
                    f.put("spin", follow.spin());
                }
                rules.put("follow", f);
            }
            out.put("rules", rules);
            Files.writeString(tmp, json.writeValueAsString(out), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the laundry's cycles in {}: {}", file, e.getMessage());
        }
    }
}
