package work.osmosis.homecontrol.sensor;

import work.osmosis.homecontrol.Numbers;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The radar sensor as heard on the hub: ESPHome publishes one value per topic
 * ({@code sensor/<name>/state}, {@code binary_sensor/<name>/state}), and this keeps the latest of each.
 *
 * <p>The two radars are the exception, from a sensor whose firmware sends them so: each reading of the tracker (all
 * three people and its flags) comes as one message, {@code sensor/ld2450_frame/state}, each of the range radar (its
 * flags, distances and every gate) as {@code sensor/ld2412_frame/state}, both with the sensor's own clock, and each
 * is taken in one step. Sent one by one, a person's x and y arrive up to 20 ms apart, and whoever looked in between
 * saw them at one reading's x and the one before's y, over a metre off at worst; the gates came each in its own
 * second. While a radar's whole readings come, its values one by one are passed over.
 *
 * <p>That is the {@link Feed#READINGS} feed. One made for {@link Feed#VALUES} takes the values one by one and nothing
 * else, as if the sensor sent no whole readings: the same sensor heard both ways gives the two feeds.
 *
 * <p>Only the readings named here are kept. The sensor also publishes its address, its radars' Bluetooth
 * addresses and its firmware; those are ignored, so they never reach the page.
 */
public final class LivingSensor {

    public static final int GATES = 14;
    /** How many people the tracker follows at most. */
    public static final int TARGETS = 3;
    private static final Pattern TARGET = Pattern.compile("ld2450_target-([1-3])_(x|y|speed|resolution)");
    private static final Pattern GATE = Pattern.compile("ld2412_g(\\d\\d)_(move|still)_energy");
    /** Further than either radar reaches; anything beyond is a misreading. */
    private static final double FAR = 12;
    /** A radar's whole reading, as the sensor's firmware names them: the tracker's and the range radar's. */
    private static final String TRACKER_WHOLE = "ld2450_frame", RANGE_WHOLE = "ld2412_frame";
    private static final String TRACKER_TOPIC = "sensor/" + TRACKER_WHOLE + "/state", RANGE_TOPIC = "sensor/" + RANGE_WHOLE + "/state";
    /** A whole reading is a short line; anything longer is not one. */
    private static final int WHOLE_MAX = 400;
    /**
     * How long after a radar's whole reading its values one by one are passed over. The firmware sends one at least
     * every second; past this it stopped (stock firmware put back), and the values one by one count again.
     */
    static final long WHOLE_MS = 5_000;
    /** Flags in a whole reading: the radar sees someone, someone moving, someone still. */
    private static final int SOMEONE = 1, MOVING = 2, STILL = 4;
    /** Over how long the sensor's clock is held against ours: its crystal drifts a few milliseconds a minute. */
    static final long CLOCK_WINDOW_MS = 30_000;
    /** A reading that took less than this longer than the quickest was on time: Wi-Fi alone varies that much. */
    static final long ON_TIME_MS = 20;
    /**
     * The sensor's clock this far off where it was: it restarted, or its count started over. Nothing comes this late:
     * the connection to the hub is given up sooner.
     */
    static final long CLOCK_JUMP_MS = 10_000;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Supplier<Instant> clock;
    private final Feed feed;
    private boolean heard;
    private boolean online;
    private Instant heardAt;
    private boolean trackerPresence, trackerMoving, trackerStill;
    /** Per slot: x, y, speed, resolution, in metres and metres a second. */
    private final Double[][] targets = new Double[TARGETS][4];
    private boolean rangePresence, rangeMoving, rangeStill;
    private Double movingDistance, stillDistance;
    private Integer moveEnergy, stillEnergy;
    private double gate = 0.75;
    private final Integer[] move = new Integer[GATES];
    private final Integer[] still = new Integer[GATES];
    private Double co2, temperature, humidity, light;
    /** When the tracker's and the range radar's last whole reading came; null while the sensor sends none. */
    private Instant trackerWholeAt, rangeWholeAt;
    /**
     * Our clock minus the sensor's own, in milliseconds, at its smallest in this stretch of {@link #CLOCK_WINDOW_MS}
     * and in the one before: the quickest a reading got here. A reading with more than that was that much late.
     */
    private long gapNow = Long.MAX_VALUE, gapBefore = Long.MAX_VALUE, gapSince;
    private Double late;
    /** When the tracker measured its last whole reading, on our clock; null while it sends none. */
    private Instant measuredAt;

    public LivingSensor() {
        this(Feed.READINGS);
    }

    public LivingSensor(Feed feed) {
        this(feed, Instant::now);
    }

    LivingSensor(Supplier<Instant> clock) {
        this(Feed.READINGS, clock);
    }

    LivingSensor(Feed feed, Supplier<Instant> clock) {
        this.feed = feed;
        this.clock = clock;
    }

    /** Takes one message, its topic without the sensor's prefix; true if it changed anything kept. */
    public synchronized boolean accept(String topic, byte[] payload) {
        return accept(topic, payload, false);
    }

    /**
     * As above; {@code kept} when the hub is replaying what it stored (on connecting), not passing on something just
     * said. A stored value is the last one known, so it is taken, but it is no sign the sensor is there now: the hub
     * stores the "offline" notice too, and replays it first.
     */
    public synchronized boolean accept(String topic, byte[] payload, boolean kept) {
        if (payload.length > WHOLE_MAX) {
            return false;
        }
        if (feed == Feed.VALUES && (topic.equals(TRACKER_TOPIC) || topic.equals(RANGE_TOPIC))) {
            // No part of this feed: not even a sign that the sensor was heard.
            return false;
        }
        String value = new String(payload, StandardCharsets.UTF_8).trim();
        boolean wasHeard = heard, wasLive = heard && online;
        boolean changed = topic.equals("status") ? status(value) : reading(topic, value);
        if (changed || topic.startsWith("sensor/") || topic.startsWith("binary_sensor/")) {
            heard = true;
            heardAt = clock.get();
            if (!topic.equals("status") && !kept) {
                online = true;
            }
        }
        // Heard from again after being taken for offline is news, even when no value changed.
        return changed || wasHeard && wasLive != online;
    }

    private boolean status(String value) {
        boolean next = value.equals("online");
        boolean was = heard && online;
        online = next;
        heard = true;
        return was != next;
    }

    private boolean reading(String topic, String value) {
        String[] parts = topic.split("/");
        if (parts.length != 3 || !parts[2].equals("state")) {
            return false;
        }
        String kind = parts[0], name = parts[1];
        if (kind.equals("binary_sensor")) {
            return flag(name, value.equals("ON"));
        }
        if (kind.equals("select")) {
            if (!name.equals("ld2412_distance_resolution")) {
                return false;
            }
            Double size = number(value.replace("m", ""));
            if (size == null || size <= 0 || size > 1) {
                return false;
            }
            boolean changed = size != gate;
            gate = size;
            return changed;
        }
        if (!kind.equals("sensor")) {
            return false;
        }
        if (name.equals(TRACKER_WHOLE)) {
            return tracker(value);
        }
        if (name.equals(RANGE_WHOLE)) {
            return range(value);
        }
        if (whole(name.startsWith("ld2450_") ? trackerWholeAt : name.startsWith("ld2412_") ? rangeWholeAt : null)) {
            // Part of a reading that comes whole.
            return false;
        }
        Double v = number(value);
        Matcher t = TARGET.matcher(name);
        if (t.matches()) {
            int slot = Integer.parseInt(t.group(1)) - 1;
            int field = switch (t.group(2)) {
                case "x" -> 0;
                case "y" -> 1;
                case "speed" -> 2;
                default -> 3;
            };
            Double metres = v == null ? null : v / 1000;
            // The tracker counts x the other way round from how it looks facing the way the sensor faces.
            if (metres != null && field == 0) {
                metres = -metres;
            }
            if (metres != null && Math.abs(metres) > FAR) {
                metres = null;
            }
            return put(targets[slot], field, metres);
        }
        Matcher g = GATE.matcher(name);
        if (g.matches()) {
            int i = Integer.parseInt(g.group(1));
            if (i >= GATES) {
                return false;
            }
            return put(g.group(2).equals("move") ? move : still, i, percent(v));
        }
        return switch (name) {
            case "ld2412_moving_distance" -> { Double d = centimetres(v); boolean c = !same(movingDistance, d); movingDistance = d; yield c; }
            case "ld2412_still_distance" -> { Double d = centimetres(v); boolean c = !same(stillDistance, d); stillDistance = d; yield c; }
            case "ld2412_move_energy" -> { Integer e = percent(v); boolean c = !same(moveEnergy, e); moveEnergy = e; yield c; }
            case "ld2412_still_energy" -> { Integer e = percent(v); boolean c = !same(stillEnergy, e); stillEnergy = e; yield c; }
            case "co2" -> { boolean c = !same(co2, v); co2 = v; yield c; }
            case "scd40_temperature" -> { boolean c = !same(temperature, v); temperature = v; yield c; }
            case "scd40_humidity" -> { boolean c = !same(humidity, v); humidity = v; yield c; }
            case "ltr390_light" -> { boolean c = !same(light, v); light = v; yield c; }
            default -> false;
        };
    }

    /** Whether a radar's readings come whole just now, given when its last one came. */
    private boolean whole(Instant last) {
        return last != null && clock.get().toEpochMilli() - last.toEpochMilli() < WHOLE_MS;
    }

    /**
     * The tracker's whole reading: {@code {"ms": the sensor's clock, "p": flags, "t": [three people, each [x, y, speed,
     * resolution] or null]}}, in the units of the values one by one (mm, mm/s). All of it is taken or none: a line
     * that is not exactly this changes nothing.
     */
    private boolean tracker(String value) {
        JsonNode f = parsed(value);
        if (f == null || !f.path("p").isIntegralNumber() || Numbers.intOf(f.path("p")) == null || !f.path("t").isArray() || f.path("t").size() != TARGETS) {
            return false;
        }
        Double[][] next = new Double[TARGETS][4];
        for (int i = 0; i < TARGETS; i++) {
            JsonNode one = f.path("t").get(i);
            if (one.isNull()) {
                continue;
            }
            if (!numbers(one, 4)) {
                return false;
            }
            for (int k = 0; k < 4; k++) {
                Double v = number(one.get(k));
                Double metres = v == null ? null : v / 1000;
                // The tracker counts x the other way round from how it looks facing the way the sensor faces.
                if (metres != null && k == 0) {
                    metres = -metres;
                }
                next[i][k] = metres != null && Math.abs(metres) > FAR ? null : metres;
            }
        }
        boolean changed = false;
        for (int i = 0; i < TARGETS; i++) {
            for (int k = 0; k < 4; k++) {
                changed |= put(targets[i], k, next[i][k]);
            }
        }
        int p = Numbers.intOf(f.path("p"));
        changed |= trackerPresence != ((p & SOMEONE) != 0) || trackerMoving != ((p & MOVING) != 0) || trackerStill != ((p & STILL) != 0);
        trackerPresence = (p & SOMEONE) != 0;
        trackerMoving = (p & MOVING) != 0;
        trackerStill = (p & STILL) != 0;
        trackerWholeAt = clock.get();
        Long over = over(f.path("ms"), trackerWholeAt.toEpochMilli());
        late = late(over);
        Instant measured = over == null ? trackerWholeAt : trackerWholeAt.minusMillis(over);
        // Never before the reading before it: the sensor's clock is held against ours anew every so often.
        measuredAt = measuredAt != null && measured.isBefore(measuredAt) && !measuredAt.isAfter(trackerWholeAt) ? measuredAt : measured;
        return changed;
    }

    /**
     * The range radar's whole reading: {@code {"ms": the sensor's clock, "p": flags, "d": [moving, still distance],
     * "e": [moving, still energy], "m": [each gate's moving energy], "s": [each gate's still energy]}}, in the units
     * of the values one by one (cm, percent), null for a value it has not got. All of it is taken or none.
     */
    private boolean range(String value) {
        JsonNode f = parsed(value);
        if (f == null || !f.path("p").isIntegralNumber() || Numbers.intOf(f.path("p")) == null || !numbers(f.path("d"), 2) || !numbers(f.path("e"), 2)
                || !numbers(f.path("m"), GATES) || !numbers(f.path("s"), GATES)) {
            return false;
        }
        Double far = centimetres(number(f.path("d").get(0))), near = centimetres(number(f.path("d").get(1)));
        Integer stirs = percent(number(f.path("e").get(0))), rests = percent(number(f.path("e").get(1)));
        boolean changed = !same(movingDistance, far) || !same(stillDistance, near) || !same(moveEnergy, stirs) || !same(stillEnergy, rests);
        movingDistance = far;
        stillDistance = near;
        moveEnergy = stirs;
        stillEnergy = rests;
        for (int i = 0; i < GATES; i++) {
            changed |= put(move, i, percent(number(f.path("m").get(i))));
            changed |= put(still, i, percent(number(f.path("s").get(i))));
        }
        int p = Numbers.intOf(f.path("p"));
        changed |= rangePresence != ((p & SOMEONE) != 0) || rangeMoving != ((p & MOVING) != 0) || rangeStill != ((p & STILL) != 0);
        rangePresence = (p & SOMEONE) != 0;
        rangeMoving = (p & MOVING) != 0;
        rangeStill = (p & STILL) != 0;
        rangeWholeAt = clock.get();
        // Both radars go by the one clock of the sensor, so this one's readings help hold it against ours too.
        over(f.path("ms"), rangeWholeAt.toEpochMilli());
        return changed;
    }

    private static JsonNode parsed(String value) {
        try {
            JsonNode f = JSON.readTree(value);
            return f != null && f.isObject() ? f : null;
        } catch (JacksonException e) {
            return null;
        }
    }

    /** Whether this is a list of exactly so many numbers, any of them null. */
    private static boolean numbers(JsonNode list, int count) {
        if (!list.isArray() || list.size() != count) {
            return false;
        }
        for (JsonNode n : list) {
            if (!n.isNumber() && !n.isNull()) {
                return false;
            }
        }
        return true;
    }

    private static Double number(JsonNode n) {
        return Numbers.doubleOf(n);
    }

    /**
     * How many milliseconds longer this reading took to get here than the quickest lately, from the sensor's own clock
     * ({@code ms} since it started). Its clock is not ours, so only the difference between readings counts. Null
     * when the reading tells no time.
     */
    private Long over(JsonNode ms, long now) {
        Long sent = ms.isIntegralNumber() ? Numbers.longOf(ms) : null;
        if (sent == null || sent < 0) {
            return null;
        }
        long gap = now - sent, quickest = Math.min(gapNow, gapBefore);
        if (quickest == Long.MAX_VALUE || Math.abs(gap - quickest) > CLOCK_JUMP_MS) {
            gapNow = gap;
            gapBefore = Long.MAX_VALUE;
            gapSince = now;
        } else if (now - gapSince >= CLOCK_WINDOW_MS) {
            gapBefore = gapNow;
            gapNow = gap;
            gapSince = now;
        } else {
            gapNow = Math.min(gapNow, gap);
        }
        return gap - Math.min(gapNow, gapBefore);
    }

    /**
     * That as the recordings keep it, to the hundredth of a second and 0 when on time: they keep every change, and
     * the exact value would change with every reading.
     */
    private static Double late(Long over) {
        return over == null ? null : over < ON_TIME_MS ? 0.0 : (double) (over / 10 * 10);
    }

    private boolean flag(String name, boolean on) {
        if (whole(name.startsWith("ld2450_") ? trackerWholeAt : rangeWholeAt)) {
            // Part of a reading that comes whole.
            return false;
        }
        boolean was;
        switch (name) {
            case "ld2450_presence" -> { was = trackerPresence; trackerPresence = on; }
            case "ld2450_moving_target" -> { was = trackerMoving; trackerMoving = on; }
            case "ld2450_still_target" -> { was = trackerStill; trackerStill = on; }
            case "ld2412_presence" -> { was = rangePresence; rangePresence = on; }
            case "ld2412_moving_target" -> { was = rangeMoving; rangeMoving = on; }
            case "ld2412_still_target" -> { was = rangeStill; rangeStill = on; }
            default -> { return false; }
        }
        return was != on;
    }

    private static <T> boolean put(T[] array, int i, T value) {
        boolean changed = !same(array[i], value);
        array[i] = value;
        return changed;
    }

    private static boolean same(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }

    /** ESPHome says "nan" for nothing; anything else unreadable counts as nothing too. */
    private static Double number(String s) {
        try {
            double d = Double.parseDouble(s);
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer percent(Double v) {
        return v == null ? null : (int) Math.max(0, Math.min(100, Math.round(v)));
    }

    /** The range radar says 0 cm when it has nothing. */
    private static Double centimetres(Double v) {
        return v == null || v <= 0 || v / 100 > FAR ? null : v / 100;
    }

    /** The message hub can't be heard, so nothing the sensor last said is current. */
    public synchronized void offline() {
        online = false;
    }

    /** Null until the sensor has said anything at all. */
    public synchronized Reading reading() {
        if (!heard) {
            return null;
        }
        List<Reading.Target> list = new ArrayList<>();
        for (int i = 0; i < TARGETS; i++) {
            Double[] t = targets[i];
            if (t[0] != null && t[1] != null && (t[0] != 0 || t[1] != 0)) {
                list.add(new Reading.Target(i + 1, t[0], t[1], t[2] == null ? 0 : t[2], t[3]));
            }
        }
        boolean live = online;
        return new Reading(live, heardAt,
                Reading.Tracker.heard(live && trackerPresence, live && trackerMoving, live && trackerStill,
                        live ? List.copyOf(list) : List.of()),
                new Reading.Range(live && rangePresence, live && rangeMoving, live && rangeStill,
                        live ? movingDistance : null, live ? stillDistance : null, live ? moveEnergy : null,
                        live ? stillEnergy : null, gate, gates(move, live), gates(still, live)),
                new Reading.Air(co2, temperature, humidity, light),
                live && whole(trackerWholeAt) ? late : null, live && whole(trackerWholeAt) ? measuredAt : heardAt);
    }

    private static List<Integer> gates(Integer[] g, boolean live) {
        return Collections.unmodifiableList(Arrays.asList(live ? g.clone() : new Integer[GATES]));
    }
}
