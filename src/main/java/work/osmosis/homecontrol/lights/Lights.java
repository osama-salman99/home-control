package work.osmosis.homecontrol.lights;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Every change passes through here before it reaches the house: the bulb or room must be one the house
 * reported, each value must be in range, and there is a cap on how many changes go out a second. The owner, the
 * rules and the page share one cap; each guest has one of their own, so no guest can use up the owner's. Each change
 * that goes out is kept in the lights' history ({@link LightLog}) with what made it.
 */
@Service
public class Lights {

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
     * switch or the bulb maker's app used later is never fought. What it reports back still counts as ours.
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
    private ScheduledExecutorService settler;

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

    public House house() {
        return gateway.house();
    }

    @PostConstruct
    void startSettling() {
        settler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "lights-settle");
            t.setDaemon(true);
            return t;
        });
        settler.scheduleWithFixedDelay(() -> {
            try {
                settle(System.currentTimeMillis());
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

    /** What the page shows: the house, and the scene each room is showing (rooms showing none are left out). */
    public record View(Link link, Instant linkSince, List<Room> rooms, List<Light> lights, Map<String, String> showing) {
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
        return new View(house.link(), house.linkSince(), house.rooms(), house.lights(), showing);
    }

    /**
     * Whether {@code room}'s lights were last set by hand: the newest change in the history that reached the room
     * came from the Home Control page or from a light itself (a remote, the bulb maker's app), not from a rule. The
     * rules leave such a room as it is until they switch it off, so a scene picked on the page is not swept away by
     * the level for now. A bulb going quiet or answering again says nothing either way.
     */
    public boolean setByHand(String room) {
        if (history == null) {
            return false;
        }
        Room r = gateway.house().room(room);
        Set<String> bulbs = r == null ? Set.of() : Set.copyOf(r.lights());
        for (LightLog.Event e : history.between(0, Long.MAX_VALUE)) {
            if ("light".equals(e.source()) || !reaches(e, room, bulbs)) {
                continue;
            }
            return "page".equals(e.source()) || "outside".equals(e.source())
                    || ("sensor".equals(e.source()) && e.detail() != null && e.detail().endsWith(BACK));
        }
        return false;
    }

    /** How the history says the rule put back a look picked by hand: that still counts as set by hand. */
    public static final String BACK = "back to how you had it";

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

    /** Checks the request and sends it, kept in the history as made by {@code source}; returns the names it went to. */
    public List<String> apply(Request r, LightLog.Source source) {
        House house = connected();
        Change change = check(r);
        List<String> targets = targets(house, r.target(), r.kind());
        take(targets.size(), source);
        long now = System.currentTimeMillis();
        for (String t : targets) {
            Change fitted = fit(change, house, t);
            gateway.send(t, fitted);
            wanted(house, t, fitted, now);
        }
        kept(source, r.target(), r.kind(), change, null, house, targets);
        return targets;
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
     * each bulb gets its own colour from the palette.
     */
    public List<String> scene(SceneRequest r, LightLog.Source source) {
        House house = connected();
        Scenes.Scene scene = r.scene() == null ? null : Scenes.find(r.scene());
        if (scene == null) {
            throw new Refused("There is no scene called that", false);
        }
        Map<String, Change> out = new LinkedHashMap<>();
        for (String t : targets(house, r.target(), r.kind())) {
            Room room = house.room(t);
            List<String> members = Scenes.present(house, room != null ? room.lights() : List.of(t));
            if (scene.colours().isEmpty()) {
                out.put(t, fit(new Change(true, scene.brightness(), scene.warmth(), null, FADE), house, t));
            } else {
                for (int i = 0; i < members.size(); i++) {
                    out.put(members.get(i), new Change(true, scene.brightness(), null, scene.colourFor(i, members.size()), FADE));
                }
            }
        }
        take(out.size(), source);
        long now = System.currentTimeMillis();
        out.forEach((t, c) -> {
            gateway.send(t, c);
            wanted(house, t, c, now);
        });
        kept(source, r.target(), r.kind(), new Change(true, scene.brightness(), null, null, FADE), scene.id(), house,
                List.copyOf(out.keySet()));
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
