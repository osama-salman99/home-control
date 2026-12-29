package work.osmosis.homecontrol.lights;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;

/**
 * Every change passes through here before it reaches the house: the bulb or room must be one the house
 * reported, each value must be in range, and there is a cap on how many changes go out a second. The owner, the
 * rules and the page share one cap; each guest has one of their own, so no guest can use up the owner's. Each change
 * that goes out is kept in the lights' history ({@link LightLog}) with what made it.
 *
 * <p>In a room that follows the sensors, only they and the page's own switch turn a light on or off. A scene, a
 * colour or a warmth picked there on the page changes the bulbs that are lit; a dark bulb keeps it ({@link Held})
 * and comes on in it the next time anything switches it on.
 */
@Service
public class Lights implements Handover {

    /** What the page asks for. Null fields are left as they are. */
    public record Request(String target, String kind, Boolean on, Integer brightness, Integer warmth,
            String colour, Double transition) {
    }

    /** A change that was refused, with the reason the page shows. */
    public static class Refused extends RuntimeException {
        private final boolean tooFast;

        Refused(String reason, boolean tooFast) {
            super(reason);
            this.tooFast = tooFast;
        }

        public boolean tooFast() {
            return tooFast;
        }
    }

    /**
     * Seconds every change fades over, at the least: no light ever jumps from one state to the next, and half a
     * second is enough to read as a fade without feeling slow. A change may ask for a slower fade, as the daylight
     * levels do; never a quicker one.
     */
    public static final double FADE = 0.5;
    /**
     * A dark room comes on quickly at first and slows down at the end: it rises this fast (seconds for the whole way), and after
     * {@link #RISES_MS} the rest of the way takes {@link #SETTLES}. A bulb only knows an even fade, so these are two messages;
     * without the second one it is an even fade, a tenth of a second shorter than any other.
     */
    static final double RISE = 0.4, SETTLES = 0.5;
    static final long RISES_MS = 200;
    /** Seconds the slowest fade may last. */
    static final double MAX_FADE = 60;
    private static final Pattern HEX = Pattern.compile("#[0-9a-fA-F]{6}");

    private static final Logger log = LoggerFactory.getLogger(Lights.class);

    /*
     * The last pick wins. A colour scene goes bulb by bulb, and over weak links those messages can take several
     * seconds to land; a white scene picked meanwhile goes to the room as one message and lands at once, so the
     * colour messages still on their way could arrive after it and leave some bulbs on the scene before, as if the
     * lights kept changing by themselves. So each bulb's last order is kept for a few seconds, and
     * a bulb still not showing it then is sent it again, twice at most, and only for ten seconds after its fade, so a
     * switch or the bulb maker's app used later is never fought. What it reports back still counts as ours. A copy
     * that hands the house over leaves these orders on the disk, and the next one checks them for what is left of
     * those seconds.
     */
    /** How long after an order a bulb is first checked, the gap between tries, the last check, and how many tries. */
    static final long SETTLE_FROM = 4000, SETTLE_GAP = 3000, SETTLE_UNTIL = 10_000;
    /**
     * A bulb on when it was told off, or off when told on, is told again this soon after its fade: on and off go to a
     * room in one message that lands at once, so a bulb showing the other one by then got an older order late (a
     * room just switched off would otherwise light up again by itself for a few seconds).
     */
    static final long SETTLE_SWITCH_FROM = 1000;
    static final int SETTLE_TRIES = 2;

    /**
     * What one bulb was last told, and when: {@code at} is when its fade ends, so a slow fade (the daylight levels
     * take half a minute) is never cut short. {@code tries} counts how often it has been told again since.
     */
    record Want(Boolean on, Integer brightness, Integer warmth, String colour, long at, long tried, int tries) {

        /** {@code change} on top of what was wanted before, when that is recent enough to still count. */
        static Want after(Want before, Change change, long sent) {
            long now = sent + Math.round((change.transition() == null ? FADE : change.transition()) * 1000);
            if (Boolean.FALSE.equals(change.on())) {
                return new Want(false, null, null, null, now, now, 0);
            }
            Want b = before != null && sent - before.at() <= SETTLE_UNTIL ? before
                    : new Want(null, null, null, null, now, now, 0);
            boolean white = change.warmth() != null, colour = change.colour() != null;
            return new Want(change.on() != null ? change.on() : b.on(),
                    change.brightness() != null ? change.brightness() : b.brightness(),
                    white ? change.warmth() : colour ? null : b.warmth(),
                    colour ? change.colour() : white ? null : b.colour(), now, now, 0);
        }

        Want triedAt(long now) {
            return new Want(on, brightness, warmth, colour, at, now, tries + 1);
        }

        Change change() {
            return Boolean.FALSE.equals(on) ? new Change(false, null, null, null, FADE)
                    : new Change(on, brightness, warmth, colour, FADE);
        }

        /** {@code l} as it is once it has done this. */
        Light on(Light l) {
            Light told = on == null ? l : l.lit(on);
            if (!Boolean.TRUE.equals(told.on())) {
                return told;
            }
            return told.at(brightness != null && l.canDim() ? brightness : l.brightness(),
                    warmth != null && l.canWarmth() ? (Integer) Math.max(l.warmthMin(), Math.min(l.warmthMax(), warmth)) : l.warmth());
        }

        /** Whether {@code l} shows it, as far as its report can tell. */
        boolean shownBy(Light l) {
            if (l.on() == null) {
                return true;
            }
            if (!l.on()) {
                return !Boolean.TRUE.equals(on);
            }
            if (Boolean.FALSE.equals(on)) {
                return false;
            }
            if (brightness != null && l.canDim() && (l.brightness() == null || Math.abs(l.brightness() - brightness) > 3)) {
                return false;
            }
            if (warmth != null && l.canWarmth()) {
                int want = Math.max(l.warmthMin(), Math.min(l.warmthMax(), warmth));
                if (!"color_temp".equals(l.mode()) || l.warmth() == null || Math.abs(l.warmth() - want) > 4) {
                    return false;
                }
            }
            if (colour != null && l.canColour()) {
                if ("color_temp".equals(l.mode()) || l.x() == null || l.y() == null) {
                    return false;
                }
                double[] xy = Colours.toBulb(colour, Colours.gamut(l.vendor()));
                return Math.hypot(l.x() - xy[0], l.y() - xy[1]) <= 0.02;
            }
            return true;
        }
    }

    private final Map<String, Want> wants = new ConcurrentHashMap<>();
    /** The order each bulb last showed it had taken. */
    private final Map<String, Want> answered = new ConcurrentHashMap<>();
    /** The time, in ms since 1970; the tests have their own. */
    private volatile LongSupplier clock = System::currentTimeMillis;

    /** For the tests: the time by {@code clock}. */
    public Lights by(LongSupplier clock) {
        this.clock = clock;
        return this;
    }

    private ScheduledExecutorService settler;
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Where the last orders are left for the next copy; nowhere unless given. */
    private volatile Path wantsFile;

    @Autowired(required = false)
    void setWantsFile(@Value("${home.lights.wants-file:}") String file) {
        this.wantsFile = file.isBlank() ? null : Path.of(file);
    }

    @Override
    public void release() {
        Path file = wantsFile;
        if (file == null) {
            return;
        }
        long now = clock.getAsLong();
        Map<String, Want> left = new LinkedHashMap<>(wants);
        left.values().removeIf(w -> now - w.at() > SETTLE_UNTIL);
        try {
            if (file.toAbsolutePath().getParent() != null) {
                Files.createDirectories(file.toAbsolutePath().getParent());
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, JSON.writeValueAsString(left), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not leave the lights' last orders in {}: {}", file, e.getMessage());
        }
        wants.clear();
    }

    @Override
    public void take() {
        wants.clear();
        Path file = wantsFile;
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            wants.putAll(JSON.readValue(Files.readString(file, StandardCharsets.UTF_8), new TypeReference<Map<String, Want>>() {
            }));
            long now = clock.getAsLong();
            wants.values().removeIf(w -> now - w.at() > SETTLE_UNTIL);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read the lights' last orders in {}: {}", file, e.getMessage());
        }
    }

    private final LightGateway gateway;
    private final LightLog history;
    /** Guests' allowances kept at once; past this, those that have filled up again are forgotten. */
    static final int MAX_GUEST_BUCKETS = 100;

    private final int burst;
    private final double perSecond;
    /** The owner's, the page's and the rules' allowance, as it always was. */
    private final Bucket shared;
    /** Each guest's own, by name. */
    private final Map<String, Bucket> guests = new ConcurrentHashMap<>();

    @Autowired
    public Lights(LightGateway gateway, LightLog history, @Value("${home.rate.burst:30}") int burst,
                  @Value("${home.rate.per-second:10}") double perSecond) {
        this.gateway = gateway;
        this.history = history;
        this.burst = burst;
        this.perSecond = perSecond;
        this.shared = new Bucket(burst, perSecond);
        gateway.listen(() -> {
            if (!wants.isEmpty()) {
                answers(gateway.house());
            }
        });
    }

    /** Where resends are noted beside each order's timings; none in tests unless given. */
    private volatile LightTimings timings;

    @Autowired(required = false)
    void setTimings(LightTimings timings) {
        this.timings = timings;
    }

    /** With no history kept. */
    public Lights(LightGateway gateway, int burst, double perSecond) {
        this(gateway, null, burst, perSecond);
    }

    /** What the dark bulbs keep for when they come on; in memory only unless given. */
    private volatile Held held = new Held();
    /** Whether a room's lights follow the sensors; none does until the rule says. */
    private volatile Predicate<String> followed = room -> false;
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    @Autowired(required = false)
    void setHeld(Held held) {
        this.held = held;
    }

    /** The rule says which rooms it switches by the sensors. */
    public void followedBy(Predicate<String> followed) {
        this.followed = followed;
    }

    /** Called after a dark bulb starts or stops keeping a look: nothing at the house changed, and the page should still hear. */
    public void listen(Runnable onChange) {
        listeners.add(onChange);
    }

    /**
     * Whether {@code target} (a room or a bulb) is in a room the sensors switch and {@code source} is someone at the
     * page: a look they pick there lights nothing.
     */
    private boolean looksOnly(LightLog.Source source, House house, String target) {
        if (source == null || !"page".equals(source.kind())) {
            return false;
        }
        String room = house.room(target) != null ? target
                : house.rooms().stream().filter(x -> x.lights().contains(target)).map(Room::name).findFirst().orElse(null);
        return room != null && followed.test(room);
    }

    /** Whether {@code bulb} is lit: as it was last told until it has answered, then as it says. */
    private boolean lit(House house, String bulb, long now) {
        answers(house);
        Want w = open(bulb, now);
        if (w != null && w.on() != null) {
            return w.on();
        }
        Light l = house.light(bulb);
        return l != null && Boolean.TRUE.equals(l.on());
    }

    /** What each dark bulb keeps now. A bulb lit since by anything else (a remote, the maker's app) keeps nothing more. */
    private Map<String, Held.Look> heldNow(House house, long now) {
        if (held.isEmpty()) {
            return Map.of();
        }
        Map<String, Held.Look> all = held.all(now);
        List<String> lit = all.keySet().stream().filter(n -> lit(house, n, now)).toList();
        if (!lit.isEmpty()) {
            held.drop(lit);
            lit.forEach(all::remove);
        }
        return all;
    }

    /** Whether any bulb of {@code room}, dark, keeps a look picked for when it comes on. */
    public boolean holds(String room) {
        House house = gateway.house();
        Room r = house.room(room);
        return r != null && !held.isEmpty() && heldNow(house, clock.getAsLong()).keySet().stream().anyMatch(r.lights()::contains);
    }

    /**
     * The level and warmth {@code room}'s bulbs all keep, when that is one white look: what it can be left ready in.
     * Null when they keep nothing, colours, or different looks.
     */
    public int[] heldWhite(String room) {
        House house = gateway.house();
        Room r = house.room(room);
        if (r == null || held.isEmpty()) {
            return null;
        }
        Map<String, Held.Look> all = heldNow(house, clock.getAsLong());
        Held.Look first = null;
        for (String n : Scenes.present(house, r.lights())) {
            Held.Look l = all.get(n);
            if (l == null || l.colour() != null || l.brightness() == null || l.warmth() == null
                    || first != null && !(first.brightness().equals(l.brightness()) && first.warmth().equals(l.warmth()))) {
                return null;
            }
            first = l;
        }
        return first == null ? null : new int[] {first.brightness(), first.warmth()};
    }

    private void keep(Map<String, Held.Look> looks, House house) {
        if (looks.isEmpty()) {
            return;
        }
        held.keep(looks);
        // A room whose bulbs all keep one white look is left holding it, so its switch-on is one message.
        for (Room room : house.rooms()) {
            if (room.lights().stream().anyMatch(looks::containsKey)) {
                int[] white = heldWhite(room.name());
                if (white != null) {
                    try {
                        ready(room.name(), white[0], white[1]);
                    } catch (RuntimeException e) {
                        log.debug("Could not leave the {} ready: {}", room.name().toLowerCase(Locale.ROOT), e.getMessage());
                    }
                }
            }
        }
        listeners.forEach(Runnable::run);
    }

    /** {@code targets} (rooms, bulbs) were switched on or given a look of their own: what their bulbs kept is used up. */
    private void used(Collection<String> targets, House house) {
        if (held.isEmpty()) {
            return;
        }
        List<String> bulbs = new ArrayList<>();
        for (String t : targets) {
            Room room = house.room(t);
            bulbs.addAll(room != null ? room.lights() : List.of(t));
        }
        if (held.drop(bulbs)) {
            listeners.forEach(Runnable::run);
        }
    }

    /** The house as it stands: each bulb as it was last told until it has answered, then as it says ({@link #asTold}). */
    public House house() {
        return asTold(gateway.house(), clock.getAsLong());
    }

    /**
     * {@code house} with every bulb that has not answered its last order yet as that order leaves it. A bulb takes up to a
     * second to answer, and whoever goes by what it said before decides on the past: a kitchen walked into 0.1 s after its
     * "off" was taken to be lit still, and stayed dark (2026-12-29). Once a bulb has answered, or has not for
     * {@link #SETTLE_UNTIL}, or is away, it is as it says.
     */
    private House asTold(House house, long now) {
        if (wants.isEmpty()) {
            return house;
        }
        answers(house);
        return new House(house.link(), house.linkSince(), house.rooms(), house.lights().stream().map(l -> {
            Want w = open(l.name(), now);
            return w == null || Boolean.FALSE.equals(l.online()) ? l : w.on(l);
        }).toList());
    }

    /** What {@code bulb} was told and has not answered yet; null when there is nothing. */
    private Want open(String bulb, long now) {
        Want w = wants.get(bulb);
        return w == null || now - w.at() > SETTLE_UNTIL || w.equals(answered.get(bulb)) ? null : w;
    }

    /** Notes which bulbs show what they were last told: from then on they are as they say, whoever changes them. */
    private void answers(House house) {
        for (Light l : house.lights()) {
            Want w = wants.get(l.name());
            if (w != null && l.on() != null && w.shownBy(l)) {
                answered.put(l.name(), w);
            }
        }
    }

    @PostConstruct
    void startSettling() {
        // Started again within those few seconds; a copy that waits beside another reads them when it takes the house.
        take();
        settler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "lights-settle");
            t.setDaemon(true);
            return t;
        });
        settler.scheduleWithFixedDelay(() -> {
            try {
                settle(clock.getAsLong());
            } catch (RuntimeException e) {
                log.debug("Checking the bulbs kept their last order: {}", e.getMessage());
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stopSettling() {
        if (settler != null) {
            settler.shutdownNow();
        }
    }

    /** Remembers that {@code target} (a bulb, or a room's bulbs) was just told {@code change}. */
    private void wanted(House house, String target, Change change, long now) {
        Room room = house.room(target);
        for (String n : room != null ? room.lights() : List.of(target)) {
            wants.compute(n, (k, before) -> Want.after(before, change, now));
            answered.remove(n);
        }
    }

    /** Sends each bulb its last order again if, a few seconds on, it still shows something else. Returns their names. */
    List<String> settle(long now) {
        List<String> again = new ArrayList<>();
        if (wants.isEmpty()) {
            return again;
        }
        House house = gateway.house();
        for (Map.Entry<String, Want> e : wants.entrySet()) {
            Want w = e.getValue();
            long age = now - w.at();
            if (age > SETTLE_UNTIL) {
                wants.remove(e.getKey(), w);
                continue;
            }
            if (house.link() != Link.CONNECTED || age < SETTLE_SWITCH_FROM || w.tries() >= SETTLE_TRIES
                    || (w.tries() > 0 && now - w.tried() < SETTLE_GAP)) {
                continue;
            }
            Light l = house.light(e.getKey());
            if (l == null || Boolean.FALSE.equals(l.online()) || w.shownBy(l)) {
                continue;
            }
            boolean switchedWrong = w.on() != null && l.on() != null && !w.on().equals(l.on());
            // A bulb a message could not reach gets its newest order from the gateway once it answers.
            if ((age < SETTLE_FROM && !switchedWrong) || gateway.busy(e.getKey())
                    || !wants.replace(e.getKey(), w, w.triedAt(now))) {
                continue;
            }
            gateway.send(e.getKey(), w.change());
            again.add(e.getKey());
        }
        if (!again.isEmpty()) {
            if (history != null) {
                history.again(again);
            }
            log.info("Sent {} again: still showing an older order", again);
            LightTimings t = timings;
            if (t != null) {
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("at", System.currentTimeMillis());
                line.put("again", List.copyOf(again));
                t.record(line);
            }
        }
        return again;
    }

    /**
     * What the page shows: the house, the scene each room is showing (rooms showing none are left out), and the look
     * each dark bulb keeps for when it comes on (most keep none).
     */
    public record View(Link link, Instant linkSince, List<Room> rooms, List<Light> lights, Map<String, String> showing,
            Map<String, Held.Look> held) {

        /** With no bulb keeping a look. */
        public View(Link link, Instant linkSince, List<Room> rooms, List<Light> lights, Map<String, String> showing) {
            this(link, linkSince, rooms, lights, showing, Map.of());
        }
    }

    /** A scene for a room, a bulb or everything. */
    public record SceneRequest(String target, String kind, String scene) {
    }

    public View view() {
        House house = gateway.house();
        Map<String, String> showing = new LinkedHashMap<>();
        for (Room room : house.rooms()) {
            String id = Scenes.showing(house, room.lights());
            if (id != null) {
                showing.put(room.name(), id);
            }
        }
        long now = clock.getAsLong();
        return new View(house.link(), house.linkSince(), house.rooms(), asTold(house, now).lights(), showing, heldNow(house, now));
    }

    /**
     * Whether {@code room}'s lights were last set by hand: the newest change in the history that reached the room
     * came from the Home Control page or from a light itself (a remote, the bulb maker's app), not from a rule. The
     * rules leave such a room as it is until they switch it off, so a scene picked on the page is not swept away by
     * the level for now. A bulb going quiet or answering again says nothing either way.
     */
    public boolean setByHand(String room) {
        LightLog.Event e = lastChange(room);
        return e != null && (byHand(e)
                || ("sensor".equals(e.source()) && e.detail() != null && (e.detail().endsWith(BACK) || e.detail().endsWith(PICKED))));
    }

    /** Whether somebody changed {@code room}'s lights themselves, on the page or at a light, since {@code since}. */
    public boolean handled(String room, Instant since) {
        LightLog.Event e = lastChange(room);
        return e != null && byHand(e) && e.at() >= since.toEpochMilli();
    }

    private static boolean byHand(LightLog.Event e) {
        return "page".equals(e.source()) || "outside".equals(e.source());
    }

    /** The newest change in the history that reached the room, whoever made it; null for none. */
    private LightLog.Event lastChange(String room) {
        if (history == null) {
            return null;
        }
        Room r = gateway.house().room(room);
        Set<String> bulbs = r == null ? Set.of() : Set.copyOf(r.lights());
        for (LightLog.Event e : history.between(0, Long.MAX_VALUE)) {
            if ("light".equals(e.source()) || !reaches(e, room, bulbs)) {
                continue;
            }
            return e;
        }
        return null;
    }

    /** When {@code room}'s lights were last changed by anyone or any rule, as the history has it (ms since 1970); 0 for never. */
    public long changedAt(String room) {
        if (history == null) {
            return 0;
        }
        Room r = gateway.house().room(room);
        Set<String> bulbs = r == null ? Set.of() : Set.copyOf(r.lights());
        return history.between(0, Long.MAX_VALUE).stream().filter(e -> !"light".equals(e.source()) && reaches(e, room, bulbs))
                .mapToLong(LightLog.Event::at).findFirst().orElse(0);
    }

    /** How bright each lit bulb of {@code room} that can dim is, by its name. */
    public Map<String, Integer> levels(String room) {
        House house = gateway.house();
        Room r = house.room(room);
        Map<String, Integer> out = new LinkedHashMap<>();
        for (String n : r == null ? List.<String>of() : r.lights()) {
            Light l = house.light(n);
            if (l != null && l.canDim() && Boolean.TRUE.equals(l.on()) && l.brightness() != null) {
                out.put(n, l.brightness());
            }
        }
        return out;
    }

    /**
     * One step of a long dim: takes the bulbs of {@code room} that are still lit to {@code levels} over {@code fade} seconds.
     * No line is kept in the history, so it still says how the room was set before; nor is it taken for a change by hand.
     */
    public void dim(String room, Map<String, Integer> levels, double fade) {
        House house = connected();
        Set<String> lit = levels(room).keySet();
        Map<String, Integer> to = new LinkedHashMap<>(levels);
        to.keySet().retainAll(lit);
        if (to.isEmpty()) {
            return;
        }
        Map<String, Change> out = new LinkedHashMap<>();
        Room r = house.room(room);
        // One message when the whole room goes to one level, so its bulbs dim together.
        boolean one = to.values().stream().distinct().count() == 1 && to.keySet().containsAll(r.lights());
        if (one) {
            out.put(room, check(new Request(room, "room", null, to.values().iterator().next(), null, null, fade)));
        } else {
            to.forEach((n, b) -> out.put(n, check(new Request(n, "light", null, b, null, null, fade))));
        }
        take(out.size(), null);
        if (history != null) {
            history.again(to.keySet(), fade);
        }
        long now = clock.getAsLong();
        out.forEach((t, c) -> {
            gateway.send(t, c);
            wanted(house, t, c, now);
        });
    }

    /** How the history says the rule put back a look picked by hand: that still counts as set by hand. */
    public static final String BACK = "back to how you had it";
    /** How the history says the rule lit a room in a look picked on the page while it was dark: set by hand as well. */
    public static final String PICKED = "as you picked it";

    /** What a room looked like: a scene, or each lit bulb's own setting. */
    public record Look(String scene, List<Bulb> bulbs) {
    }

    /** One lit bulb: its brightness, and its white (warmth) or its colour. */
    public record Bulb(String name, Integer brightness, Integer warmth, String colour) {
    }

    /** What {@code room} shows now, or null when none of its bulbs is known to be on. */
    public Look look(String room) {
        House house = gateway.house();
        Room r = house.room(room);
        if (r == null) {
            return null;
        }
        List<Bulb> bulbs = new ArrayList<>();
        for (String n : r.lights()) {
            Light l = house.light(n);
            if (l == null || !Boolean.TRUE.equals(l.on())) {
                continue;
            }
            boolean white = "color_temp".equals(l.mode()) || l.x() == null || l.y() == null;
            bulbs.add(new Bulb(n, l.brightness(), white ? l.warmth() : null, white ? null : Colours.fromBulb(l.x(), l.y(), Colours.gamut(l.vendor()))));
        }
        return bulbs.isEmpty() ? null : new Look(Scenes.showing(house, r.lights()), bulbs);
    }

    /** Puts {@code room} back to {@code look}: the scene again, or each bulb as it was. Returns the names it went to. */
    public List<String> restore(String room, Look look, LightLog.Source source) {
        // The scene itself while it was at its own brightness, so its colours come back exactly; a scene dimmed
        // on the page goes back bulb by bulb, at the brightness it had.
        Scenes.Scene scene = look.scene() == null ? null : Scenes.find(look.scene());
        if (scene != null && look.bulbs().stream().allMatch(b -> b.brightness() != null
                && Math.abs(b.brightness() - scene.brightness()) <= 3)) {
            return scene(new SceneRequest(room, "room", look.scene()), source);
        }
        List<String> sent = new ArrayList<>();
        for (Bulb b : look.bulbs()) {
            sent.addAll(apply(new Request(b.name(), "light", true, b.brightness(), b.warmth(), b.colour(), null), source));
        }
        return sent;
    }

    /**
     * The level and warmth {@link #restore} would send {@code room} as one message to bring {@code look} back: a
     * white scene still at its own brightness. Null for any other look (a colour scene, a scene dimmed since, bulbs
     * each set on their own).
     */
    public static int[] white(Look look) {
        Scenes.Scene scene = look == null || look.scene() == null ? null : Scenes.find(look.scene());
        if (scene == null || !scene.colours().isEmpty() || scene.warmth() == null
                || !look.bulbs().stream().allMatch(b -> b.brightness() != null
                        && Math.abs(b.brightness() - scene.brightness()) <= 3)) {
            return null;
        }
        return new int[] {scene.brightness(), scene.warmth()};
    }

    /**
     * Leaves {@code room}, all dark, holding the level and warmth it is to come on in, so that switching it on to
     * them is one message with nothing to wait for first. Nothing lights, no line is kept in the history, and what
     * the bulbs say back is not taken for a change by hand. True when something was sent.
     */
    public boolean ready(String room, int brightness, int warmth) {
        House house = gateway.house();
        Room r = house.room(room);
        if (house.link() != Link.CONNECTED || r == null) {
            return false;
        }
        Change fitted = fit(new Change(null, brightness, warmth, null, 0.0), house, room);
        if (!gateway.ready(room, fitted.brightness(), fitted.warmth())) {
            return false;
        }
        if (history != null) {
            history.again(r.lights());
        }
        return true;
    }

    /** Whether a line of the history reached {@code room}, whose bulbs are {@code bulbs}. */
    static boolean reaches(LightLog.Event e, String room, Set<String> bulbs) {
        if (e.lights() != null) {
            return e.lights().stream().anyMatch(bulbs::contains);
        }
        return switch (e.kind() == null ? "" : e.kind()) {
            case "all" -> true;
            case "room" -> room.equals(e.target());
            case "light" -> bulbs.contains(e.target());
            default -> false;
        };
    }

    /**
     * Checks the request and sends it, kept in the history as made by {@code source}; returns the names it went to.
     * A warmth or a colour picked on the page for a room the sensors switch goes to its lit bulbs only: the dark ones
     * keep it. A bulb switched on while it keeps a look comes on in that look.
     */
    public List<String> apply(Request r, LightLog.Source source) {
        House house = connected();
        Change change = check(r);
        List<String> targets = targets(house, r.target(), r.kind());
        long now = clock.getAsLong();
        boolean page = source != null && "page".equals(source.kind());
        boolean look = (change.warmth() != null || change.colour() != null) && !Boolean.FALSE.equals(change.on());
        // The page's dimmer lights a dark bulb as well: that is how the bulbs take a level. A rule's new level for a
        // lit room switches nothing on here.
        boolean lights = Boolean.TRUE.equals(change.on()) || page && change.on() == null && change.brightness() != null;
        Map<String, Held.Look> kept = lights || look ? heldNow(house, now) : Map.of();
        Map<String, Change> out = new LinkedHashMap<>();
        Map<String, Held.Look> wait = new LinkedHashMap<>();
        // What the bulbs that kept a look come on in, for the history: one look for them all is worth naming.
        Set<String> scenes = new HashSet<>();
        Set<Change> looks = new HashSet<>();
        boolean allKept = !kept.isEmpty();
        for (String t : targets) {
            Room room = house.room(t);
            List<String> bulbs = Scenes.present(house, room != null ? room.lights() : List.of(t));
            List<String> dark = look && looksOnly(source, house, t) ? bulbs.stream().filter(n -> !lit(house, n, now)).toList() : List.of();
            if (!dark.isEmpty()) {
                // Only the sensors switch this room: its lit bulbs change, its dark ones keep the look for later.
                for (String n : bulbs) {
                    if (dark.contains(n)) {
                        wait.put(n, new Held.Look(change.brightness(), fit(change, house, n).warmth(), change.colour(), null, now));
                    } else {
                        out.put(n, fit(change, house, n));
                    }
                }
                allKept = false;
            } else if (lights && !(page && look) && bulbs.stream().anyMatch(kept::containsKey)) {
                // Coming on: each bulb in the look it kept. The page's own dimmer still sets the level.
                Map<String, Change> each = new LinkedHashMap<>();
                for (String n : bulbs) {
                    Held.Look h = kept.get(n);
                    allKept &= h != null;
                    if (h == null) {
                        each.put(n, change);
                        continue;
                    }
                    scenes.add(String.valueOf(h.scene()));
                    boolean had = h.warmth() != null || h.colour() != null;
                    Change c = new Change(true, page && change.brightness() != null || h.brightness() == null ? change.brightness() : h.brightness(),
                            had ? h.warmth() : change.warmth(), had ? h.colour() : change.colour(), change.transition());
                    each.put(n, c);
                    looks.add(c);
                }
                // One message for the room when its bulbs all come on the same, so they light together.
                if (room != null && each.values().stream().distinct().count() == 1) {
                    out.put(t, fit(each.values().iterator().next(), house, t));
                } else {
                    each.forEach((n, c) -> out.put(n, fit(c, house, n)));
                }
            } else {
                allKept = false;
                out.put(t, fit(change, house, t));
            }
        }
        take(Math.max(1, out.size()), source);
        out.forEach((t, c) -> {
            gateway.send(t, c);
            wanted(house, t, c, now);
        });
        if (lights || page && look) {
            used(out.keySet(), house);
        }
        keep(wait, house);
        if (!out.isEmpty()) {
            // Every bulb lit in what it kept: the history says that look, by its scene's name when it is one.
            Scenes.Scene scene = allKept && scenes.size() == 1 ? Scenes.find(scenes.iterator().next()) : null;
            Change shown = scene != null ? new Change(true, page && change.brightness() != null ? change.brightness() : scene.brightness(), null, null, change.transition())
                    : allKept && looks.size() == 1 ? looks.iterator().next() : change;
            kept(source, r.target(), r.kind(), shown, scene == null ? null : scene.id(), house, List.copyOf(out.keySet()));
        }
        return List.copyOf(out.keySet());
    }

    private void kept(LightLog.Source source, String target, String kind, Change change, String scene, House house,
                      List<String> targets) {
        if (history == null) {
            return;
        }
        Set<String> bulbs = new java.util.LinkedHashSet<>();
        for (String t : targets) {
            Room room = house.room(t);
            bulbs.addAll(room != null ? room.lights() : List.of(t));
        }
        history.sent(source, target, kind, change, scene, bulbs);
    }

    /**
     * Sets a scene. A white one goes to each room as one message; a colour one goes bulb by bulb, since
     * each bulb gets its own colour from the palette. Picked on the page for a room the sensors switch, it goes to
     * the lit bulbs only and the dark ones keep their part of it.
     */
    public List<String> scene(SceneRequest r, LightLog.Source source) {
        House house = connected();
        Scenes.Scene scene = r.scene() == null ? null : Scenes.find(r.scene());
        if (scene == null) {
            throw new Refused("There is no scene called that", false);
        }
        long now = clock.getAsLong();
        Map<String, Change> out = new LinkedHashMap<>();
        Map<String, Held.Look> wait = new LinkedHashMap<>();
        for (String t : targets(house, r.target(), r.kind())) {
            Room room = house.room(t);
            List<String> members = Scenes.present(house, room != null ? room.lights() : List.of(t));
            List<String> dark = looksOnly(source, house, t) ? members.stream().filter(n -> !lit(house, n, now)).toList() : List.of();
            if (scene.colours().isEmpty() && dark.isEmpty()) {
                out.put(t, fit(new Change(true, scene.brightness(), scene.warmth(), null, FADE), house, t));
                continue;
            }
            for (int i = 0; i < members.size(); i++) {
                String n = members.get(i);
                String colour = scene.colours().isEmpty() ? null : scene.colourFor(i, members.size());
                Change c = fit(new Change(true, scene.brightness(), colour == null ? scene.warmth() : null, colour, FADE), house, n);
                if (dark.contains(n)) {
                    wait.put(n, new Held.Look(c.brightness(), c.warmth(), c.colour(), scene.id(), now));
                } else {
                    out.put(n, c);
                }
            }
        }
        take(Math.max(1, out.size()), source);
        out.forEach((t, c) -> {
            gateway.send(t, c);
            wanted(house, t, c, now);
        });
        used(out.keySet(), house);
        keep(wait, house);
        if (!out.isEmpty()) {
            kept(source, r.target(), r.kind(), new Change(true, scene.brightness(), null, null, FADE), scene.id(), house,
                    List.copyOf(out.keySet()));
        }
        return List.copyOf(out.keySet());
    }

    private House connected() {
        House house = gateway.house();
        if (house.link() != Link.CONNECTED) {
            throw new Refused("The house is not connected right now", false);
        }
        return house;
    }

    private static List<String> targets(House house, String target, String kind) {
        return switch (kind == null ? "" : kind) {
            case "light" -> {
                if (house.light(target) == null) {
                    throw new Refused("There is no light called that", false);
                }
                yield List.of(target);
            }
            case "room" -> {
                if (house.room(target) == null) {
                    throw new Refused("There is no room called that", false);
                }
                yield List.of(target);
            }
            // Every room, so one message per room instead of one per bulb; bulbs in no room go on their own.
            case "all" -> {
                List<String> all = new ArrayList<>();
                Set<String> covered = new HashSet<>();
                for (Room room : house.rooms()) {
                    all.add(room.name());
                    covered.addAll(room.lights());
                }
                house.lights().stream().map(Light::name).filter(n -> !covered.contains(n)).forEach(all::add);
                yield all;
            }
            default -> throw new Refused("Say whether it is a light, a room or everything", false);
        };
    }

    /**
     * The warmth brought inside what the bulbs can do. Bulbs differ (one make goes warmer than another), so the
     * same setting goes to every room and each room gets as close as it can.
     */
    static Change fit(Change change, House house, String target) {
        if (change.warmth() == null) {
            return change;
        }
        Room room = house.room(target);
        List<String> names = room != null ? room.lights() : List.of(target);
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (String n : names) {
            Light l = house.light(n);
            if (l != null && l.canWarmth()) {
                min = Math.min(min, l.warmthMin());
                max = Math.max(max, l.warmthMax());
            }
        }
        if (min > max) {
            return change;
        }
        int warmth = Math.max(min, Math.min(max, change.warmth()));
        return new Change(change.on(), change.brightness(), warmth, change.colour(), change.transition());
    }

    static Change check(Request r) {
        if (r.brightness() != null && (r.brightness() < 1 || r.brightness() > 254)) {
            throw new Refused("Brightness goes from 1 to 254", false);
        }
        // Only a sanity check: each bulb's own range is applied when it is sent, in fit().
        if (r.warmth() != null && (r.warmth() < 100 || r.warmth() > 1000)) {
            throw new Refused("Warmth goes from 1000 K to 10000 K", false);
        }
        if (r.colour() != null && !HEX.matcher(r.colour()).matches()) {
            throw new Refused("A colour looks like #ffaa00", false);
        }
        // Up to a minute: the evening's dim fades over 30 s, which a 10 s limit refused.
        if (r.transition() != null && (r.transition().isNaN() || r.transition() < 0 || r.transition() > MAX_FADE)) {
            throw new Refused("A fade lasts up to a minute", false);
        }
        if (r.warmth() != null && r.colour() != null) {
            throw new Refused("Choose a warmth or a colour, not both", false);
        }
        if (r.on() == null && r.brightness() == null && r.warmth() == null && r.colour() == null) {
            throw new Refused("Nothing to change", false);
        }
        String colour = r.colour() == null ? null : r.colour().toLowerCase(Locale.ROOT);
        return new Change(r.on(), r.brightness(), r.warmth(), colour,
                r.transition() == null ? FADE : Math.max(FADE, r.transition()));
    }

    /** Takes {@code n} changes from the allowance of whoever made them: a guest's own, or the shared one. */
    private void take(int n, LightLog.Source source) {
        String guest = source == null ? null : source.user();
        if (guest == null) {
            shared.take(n);
            return;
        }
        if (guests.size() >= MAX_GUEST_BUCKETS) {
            guests.values().removeIf(Bucket::full);
        }
        guests.computeIfAbsent(guest, g -> new Bucket(burst, perSecond)).take(n);
    }

    /** A token bucket: up to {@code burst} at once, refilled at {@code perSecond}. */
    private static final class Bucket {
        private final int burst;
        private final double perSecond;
        private double tokens;
        private long last = System.nanoTime();

        Bucket(int burst, double perSecond) {
            this.burst = burst;
            this.perSecond = perSecond;
            this.tokens = burst;
        }

        synchronized void take(int n) {
            refill();
            if (tokens < n) {
                throw new Refused("Too many changes at once; try again in a moment", true);
            }
            tokens -= n;
        }

        synchronized boolean full() {
            refill();
            return tokens >= burst;
        }

        private void refill() {
            long now = System.nanoTime();
            tokens = Math.min(burst, tokens + (now - last) / 1e9 * perSecond);
            last = now;
        }
    }
}
