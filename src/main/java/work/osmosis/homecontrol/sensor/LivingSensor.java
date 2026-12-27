package work.osmosis.homecontrol.sensor;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The radar sensor as heard on the hub: ESPHome publishes one value per topic
 * ({@code sensor/<name>/state}, {@code binary_sensor/<name>/state}), and this keeps the latest of each.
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

    private final Supplier<Instant> clock;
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

    public LivingSensor() {
        this(Instant::now);
    }

    LivingSensor(Supplier<Instant> clock) {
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

    private boolean flag(String name, boolean on) {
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
                new Reading.Air(co2, temperature, humidity, light));
    }

    private static List<Integer> gates(Integer[] g, boolean live) {
        return Collections.unmodifiableList(Arrays.asList(live ? g.clone() : new Integer[GATES]));
    }
}
