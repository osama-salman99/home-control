package work.osmosis.homecontrol.laundry;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The washer or the dryer as the Pi's laundry bridge last reported it, on {@code laundry/<id>/state}.
 *
 * <p>{@code available} is false while the machine is switched off at its button (it drops off the Wi-Fi then) or
 * the bridge can't reach it. {@code state} is one of {@link #STATES}: off, ready (on, nothing running), running,
 * paused or finished. {@code phase} is what a running cycle is doing (wash, rinse, spin, dry, cool), {@code program}
 * the program's name, {@code minutesLeft} the machine's own estimate, {@code remoteStart} whether Smart Control is
 * switched on at the machine (it must be, before anything sent from the app is accepted), and {@code error} the
 * machine's own fault, if it shows one. {@code finishAt} is when it should be done, worked out when the report
 * came in, so the page can count down without waiting for the next one. {@code detail} is what else the machine
 * says about itself; {@code cycle} what {@link Laundry} has kept about the cycle under way or the last one, and
 * {@code programs} the programs it can be put on with a tap, {@code care} what looking after it is due,
 * {@code rinseAfter} (washer only) whether a Rinse+Spin follows each wash by itself, and {@code power} whether it
 * can be switched on and off from afar, {@code presets} the owner's shortcuts, and {@code again} the program it last ran with the settings it ran on,
 * ready to be put on once more (all added by {@link Laundry}).
 */
public record Machine(String id, boolean available, String state, String phase, String program, Integer minutesLeft,
                      boolean remoteStart, String error, Long finishAt, Detail detail, Cycle cycle,
                      List<Programs.Program> programs, Care care, Boolean rinseAfter, Boolean power,
                      List<Presets.Preset> presets, Presets.Preset again) {

    /**
     * The machine's own details: the program's code ({@code course}, as "1B"), how far along the cycle is in
     * percent, the child lock, the energy (Wh) and water (litres) it has used since it was new, the washes it has
     * counted since its last drum clean ({@code washes}, washer only), the settings of the program on its dial,
     * and the {@code options} the machine keeps whatever the program (see {@link Options}). {@code wrinklePrevent}
     * (dryer): its cycle has ended and it now tumbles the dry load now and then until the door opens, its Wrinkle
     * Prevent; it says so among its loose words ("WrinklePreventRunning_On"), seen on the real dryer 2026-12-12.
     */
    public record Detail(String course, Integer progress, boolean kidsLock, Integer energyWh, Integer waterLitres,
                         Integer washes, List<Setting> settings, List<Setting> options, boolean wrinklePrevent) {

        public Detail(String course, Integer progress, boolean kidsLock, Integer energyWh, Integer waterLitres,
                      Integer washes, List<Setting> settings, List<Setting> options) {
            this(course, progress, kidsLock, energyWh, waterLitres, washes, settings, options, false);
        }

        public Detail(String course, Integer progress, boolean kidsLock, Integer energyWh, Integer waterLitres,
                      Integer washes, List<Setting> settings) {
            this(course, progress, kidsLock, energyWh, waterLitres, washes, settings, List.of());
        }

        public Detail with(List<Setting> settings, List<Setting> options) {
            return new Detail(course, progress, kidsLock, energyWh, waterLitres, washes, settings, options, wrinklePrevent);
        }
    }

    /**
     * Looking after the machine. Washer: {@code count} washes since the last drum clean, one being due every
     * {@code every}. Dryer: the lint filter is {@code due} a clean after every cycle. {@code total} is how many
     * cycles this app has seen the machine finish.
     */
    public record Care(Integer count, Integer every, boolean due, int total) {
    }

    /** One setting of the program: what it is set to, and what it could be set to (as the machine words them). */
    public record Setting(String key, String value, List<String> choices) {
    }

    /**
     * A cycle as this app watched it: when it started and ended, and the energy (Wh) and water (litres) it has
     * used so far. A part that wasn't seen (the cycle began before the app looked) is null.
     */
    public record Cycle(Long startedAt, Long endedAt, Integer energyWh, Integer waterLitres) {
    }

    public static final Set<String> STATES = Set.of("off", "ready", "running", "paused", "finished");
    private static final ObjectMapper JSON = new ObjectMapper();
    /** The machine's name for each setting, and the name it lists that setting's choices under. */
    private static final String[][] SETTINGS = {
            {"temperature", "waterTemperature", "supportedWaterTemperature"},
            {"spin", "spinLevel", "supportedSpinLevel"},
            {"rinses", "rinseCycles", "supportedRinseCycles"},
            {"dryLevel", "dryLevel", "supportedDryLevel"},
            {"dryTime", "dryTime", "supportedDryTime"},
            {"wrinklePrevent", "wrinklePrevent", null}};

    public Machine(String id, boolean available, String state, String phase, String program, Integer minutesLeft,
                   boolean remoteStart, String error, Long finishAt) {
        this(id, available, state, phase, program, minutesLeft, remoteStart, error, finishAt, null, null, null, null, null,
                null, null, null);
    }

    /** Reads the bridge's report; anything it can't read counts as a machine it can't reach. */
    public static Machine parse(String id, byte[] payload, long now) {
        try {
            JsonNode n = JSON.readTree(payload);
            if (!n.path("available").asBoolean(false)) {
                return unreachable(id);
            }
            String state = text(n, "state");
            if (state == null || !STATES.contains(state)) {
                state = "ready";
            }
            Integer left = n.path("minutesLeft").isNumber() ? Math.max(0, Math.min(24 * 60, n.path("minutesLeft").asInt())) : null;
            Long finishAt = left != null && (state.equals("running") || state.equals("paused")) ? now + left * 60_000L : null;
            return new Machine(id, true, state, text(n, "phase"), text(n, "program"), left,
                    n.path("remoteStart").asBoolean(false), text(n, "error"), finishAt, detail(id, n), null, null, null,
                    null, null, null, null);
        } catch (JacksonException e) {
            return unreachable(id);
        }
    }

    public static Machine unreachable(String id) {
        return new Machine(id, false, "off", null, null, null, false, null, null);
    }

    /** Whether the machine says a cycle is under way, paused included. */
    public boolean busy() {
        return available && (state.equals("running") || state.equals("paused"));
    }

    /** The last stretch as both machines word it: running, no stage named, a minute or two on the clock. */
    public boolean lastStretch() {
        return available && state.equals("running") && phase == null && minutesLeft != null && minutesLeft <= 2;
    }

    /**
     * The cycle has run out although the machine still says "running". Both machines end like that, at 100% with
     * no stage and one minute left, and can sit so for half an hour, until their door is opened. The minutes
     * matter: a cycle started straight after still carries the old 100% for a moment. A dryer that says its Wrinkle
     * Prevent is under way has ended its cycle whatever its clock shows.
     */
    public boolean ranOut() {
        return lastStretch() && detail != null && detail.progress() != null && detail.progress() >= 100
                || available && state.equals("running") && detail != null && detail.wrinklePrevent();
    }

    /** As the page sees a machine whose cycle has run out: finished, with no time left to count down. */
    public Machine asFinished() {
        return new Machine(id, available, "finished", null, program, null, remoteStart, error, null, detail, cycle,
                programs, care, rinseAfter, power, presets, again);
    }

    public Machine with(String program, Cycle cycle, List<Programs.Program> programs, Care care, Boolean rinseAfter,
                        Boolean power, List<Presets.Preset> presets, Presets.Preset again) {
        return new Machine(id, available, state, phase, program, minutesLeft, remoteStart, error, finishAt, detail, cycle,
                programs, care, rinseAfter, power, presets, again);
    }

    public Machine with(Detail detail) {
        return new Machine(id, available, state, phase, program, minutesLeft, remoteStart, error, finishAt, detail, cycle,
                programs, care, rinseAfter, power, presets, again);
    }

    /** The code of the program on the dial ("1B"), or null when the machine hasn't said. */
    public String course() {
        return detail == null ? null : detail.course();
    }

    /** The setting with this key, or null when the machine has none. */
    public Setting setting(String key) {
        return detail == null ? null : detail.settings().stream().filter(s -> s.key().equals(key)).findFirst().orElse(null);
    }

    /** The option with this key, or null when the machine has none. */
    public Setting option(String key) {
        return detail == null ? null : detail.options().stream().filter(s -> s.key().equals(key)).findFirst().orElse(null);
    }

    /** The details an older bridge doesn't send are simply not there. */
    private static Detail detail(String id, JsonNode n) {
        JsonNode set = n.path("settings");
        List<Setting> settings = new ArrayList<>();
        for (String[] s : SETTINGS) {
            String value = text(set, s[1]);
            if (value == null) {
                continue;
            }
            List<String> choices = new ArrayList<>();
            if (s[2] == null) {
                choices.addAll(List.of("Off", "On"));
            } else {
                for (JsonNode c : set.path(s[2])) {
                    // "None" is the machine's word for "this program has no such setting": never a choice to offer.
                    if (c.isString() && !c.asString().equals("None") && c.asString().length() <= 20 && choices.size() < 12) {
                        choices.add(c.asString());
                    }
                }
            }
            settings.add(new Setting(s[0], value, List.copyOf(choices)));
        }
        String course = text(n, "course");
        if (course != null && course.contains("Course_")) {
            course = course.substring(course.lastIndexOf("Course_") + "Course_".length());
        }
        Integer progress = whole(n, "progress", 100);
        Integer energy = whole(n, "energyWh", Integer.MAX_VALUE);
        Integer water = whole(n, "water", Integer.MAX_VALUE);
        List<Setting> options = Options.read(id, n);
        if (course == null && progress == null && energy == null && settings.isEmpty() && options.isEmpty()) {
            return null;
        }
        // Among the machine's loose notes: "WashingTimes_12", the washes since its last drum clean, and
        // "WrinklePreventRunning_On", the dryer tumbling an ended load until its door opens.
        Integer washes = null;
        boolean wrinkle = false;
        for (JsonNode o : n.path("options")) {
            if (o.isString() && o.asString().matches("WashingTimes_\\d{1,5}")) {
                washes = Integer.valueOf(o.asString().substring("WashingTimes_".length()));
            }
            wrinkle |= o.isString() && o.asString().equals("WrinklePreventRunning_On");
        }
        // The machine counts its water in thousandths of a litre.
        return new Detail(course, progress, n.path("kidsLock").asBoolean(false), energy,
                water == null ? null : Math.round(water / 1000f), washes, List.copyOf(settings), options, wrinkle);
    }

    private static Integer whole(JsonNode n, String field, int most) {
        return n.path(field).isNumber() ? Math.max(0, Math.min(most, n.path(field).asInt())) : null;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        if (!v.isString()) {
            return null;
        }
        String s = v.asString().strip();
        return s.isEmpty() ? null : s.length() > 60 ? s.substring(0, 60) : s;
    }
}
