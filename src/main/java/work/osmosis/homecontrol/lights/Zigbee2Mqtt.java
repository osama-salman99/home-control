package work.osmosis.homecontrol.lights;

import work.osmosis.homecontrol.Numbers;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * What Zigbee2MQTT has said, put together into a {@link House}, and the messages it understands. It knows
 * nothing about how the messages travel, so the real gateway and the demo one share it, and the tests can
 * feed it what Zigbee2MQTT really sends.
 *
 * <p>Topics are given without the base topic: {@code bridge/devices}, {@code Kitchen 1},
 * {@code Kitchen 1/availability}. A name with a slash in it cannot be told apart from those, so such
 * bulbs and rooms are left out.
 */
public final class Zigbee2Mqtt {

    /** What a message changed. */
    public enum Heard {
        /** Nothing the page shows. */
        NOTHING,
        /** A bulb's state, or a room. */
        CHANGED,
        /** The list of bulbs: each new one has to be asked how it is, since bulbs do not repeat it. */
        BULBS
    }

    private record Bulb(String name, String ieee, String vendor, String model, boolean canDim, boolean canWarmth,
            boolean canColour, int warmthMin, int warmthMax) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Asks Zigbee2MQTT for its network map: it then asks every bulb which others it hears, and how well. */
    public static final String NETWORK_MAP = "bridge/request/networkmap";
    static final String NETWORK_MAP_REPLY = "bridge/response/networkmap";

    /** The map without routes, which takes the bulbs less work and holds all the signal needs. */
    public static String askNetworkMap() {
        return "{\"type\":\"raw\",\"routes\":false}";
    }

    /** Whether a network map has been read yet. */
    public synchronized boolean knowsTheMesh() {
        return mesh != null;
    }

    private final Map<String, Bulb> bulbs = new LinkedHashMap<>();
    private final Map<String, List<String>> rooms = new LinkedHashMap<>();
    private final Map<String, JsonNode> states = new HashMap<>();
    private final Map<String, Boolean> online = new HashMap<>();
    /**
     * Bulbs that did not answer when asked how they are, right after a change: cut at the wall, most likely. Zigbee2MQTT
     * itself pings one bulb at a time, each with two 10 s tries, so a room of five took it two minutes to call off, and
     * the page would show the room on all that while, which misleads. Its own word on a bulb, when
     * it comes, replaces this.
     */
    private final Set<String> quiet = new HashSet<>();
    /** Bulbs being asked how they are, and when the asking started; a failure is only believed while they are. */
    private final Map<String, Instant> checking = new HashMap<>();
    /** Zigbee2MQTT's log line when a bulb did not answer a command: {@code Publish 'get' 'state' to 'Kitchen 1' failed}. */
    private static final Pattern FAILED = Pattern.compile("Publish '(?:get|set)' '([^']*)' to '([^']+)' failed");
    /** The bulb settings {@link #executeIfOff} writes: a bulb that refuses one still takes every order. */
    private static final Set<String> SETTINGS = Set.of("color_options", "level_config");
    /** The ieee address of each bulb, which is how a room lists its members. */
    private List<JsonNode> rawGroups = List.of();
    private Boolean bridgeOnline;
    /** The last network map, kept across reconnects: which bulb hears which changes far slower than that. */
    private Mesh mesh;

    public synchronized Heard accept(String topic, byte[] payload) {
        String text = new String(payload, StandardCharsets.UTF_8).trim();
        if (topic.equals("bridge/state")) {
            String state = text.startsWith("{") ? read(text).path("state").asString("") : text;
            bridgeOnline = "online".equals(state);
            return Heard.CHANGED;
        }
        if (topic.equals("bridge/devices")) {
            readBulbs(read(text));
            readRooms();
            return Heard.BULBS;
        }
        if (topic.equals("bridge/groups")) {
            List<JsonNode> groups = new ArrayList<>();
            read(text).forEach(groups::add);
            rawGroups = groups;
            readRooms();
            return Heard.CHANGED;
        }
        if (topic.equals(NETWORK_MAP_REPLY)) {
            JsonNode reply = read(text);
            if (!"ok".equals(reply.path("status").asString("")) || !"raw".equals(reply.path("data").path("type").asString(""))) {
                return Heard.NOTHING;
            }
            Mesh read = Mesh.read(reply.path("data").path("value"));
            if (read == null) {
                return Heard.NOTHING;
            }
            mesh = read;
            return Heard.CHANGED;
        }
        if (topic.equals("bridge/logging")) {
            if (!text.contains("failed")) {
                // Most of what it logs is every message it sends.
                return Heard.NOTHING;
            }
            Matcher m = FAILED.matcher(read(text).path("message").asString(""));
            if (!m.find() || SETTINGS.contains(m.group(1))) {
                return Heard.NOTHING;
            }
            String name = m.group(2);
            Instant since = checking.get(name);
            if (since == null || !bulbs.containsKey(name) || Boolean.FALSE.equals(online.get(name))) {
                return Heard.NOTHING;
            }
            checking.put(name, FAILED_AT);
            return quiet.add(name) ? Heard.CHANGED : Heard.NOTHING;
        }
        if (topic.startsWith("bridge/") || topic.contains("/") && !topic.endsWith("/availability")) {
            return Heard.NOTHING;
        }
        if (topic.endsWith("/availability")) {
            String name = topic.substring(0, topic.length() - "/availability".length());
            String state = text.startsWith("{") ? read(text).path("state").asString("") : text;
            online.put(name, "online".equals(state));
            quiet.remove(name);
            checking.remove(name);
            return bulbs.containsKey(name) ? Heard.CHANGED : Heard.NOTHING;
        }
        if (text.isEmpty()) {
            return Heard.NOTHING;
        }
        JsonNode state = read(text);
        if (!state.isObject()) {
            return Heard.NOTHING;
        }
        // A bulb reports only what changed; keep what it said before for the rest.
        JsonNode before = states.get(topic);
        if (before instanceof ObjectNode merged) {
            merged.setAll((ObjectNode) state);
        } else {
            states.put(topic, state);
        }
        return bulbs.containsKey(topic) ? Heard.CHANGED : Heard.NOTHING;
    }

    /** Whether Zigbee2MQTT says it is running; null until it has said either way. */
    public synchronized Boolean bridgeOnline() {
        return bridgeOnline;
    }

    /** Forgets what the bulbs said, when the connection drops and they may have changed meanwhile. */
    public synchronized void forgetStates() {
        states.clear();
        online.clear();
        quiet.clear();
        checking.clear();
        bridgeOnline = null;
    }

    /** Marks a check that failed, until it is over. */
    private static final Instant FAILED_AT = Instant.EPOCH;

    /**
     * The bulbs a change to {@code name} reaches that are worth asking whether they answer: all of a room's, or the
     * bulb itself, leaving out those Zigbee2MQTT already calls offline.
     */
    public synchronized List<String> toCheck(String name) {
        List<String> names = rooms.containsKey(name) ? rooms.get(name) : bulbs.containsKey(name) ? List.of(name) : List.of();
        return names.stream().filter(n -> !Boolean.FALSE.equals(online.get(n))).toList();
    }

    /** {@code name} is about to be asked how it is; a failure Zigbee2MQTT reports from now on counts against it. */
    public synchronized void checking(String name, Instant now) {
        checking.put(name, now);
    }

    /**
     * The asking is over: a bulb Zigbee2MQTT reported no failure for has answered, so it is no longer quiet.
     * Returns whether it is still quiet, so the caller knows to ask again later.
     */
    public synchronized boolean checked(String name) {
        Instant since = checking.remove(name);
        if (since == null) {
            // Zigbee2MQTT gave its own word meanwhile.
            return false;
        }
        if (FAILED_AT.equals(since)) {
            return true;
        }
        quiet.remove(name);
        return false;
    }

    /** Whether {@code name} is a bulb Zigbee2MQTT knows, not a room. */
    public synchronized boolean isBulb(String name) {
        return bulbs.containsKey(name);
    }

    /** Whether Zigbee2MQTT calls {@code name} offline. */
    synchronized boolean isAway(String name) {
        return Boolean.FALSE.equals(online.get(name));
    }

    /** The bulbs of room {@code name}; empty for a bulb or an unknown name. */
    public synchronized List<String> members(String name) {
        return rooms.getOrDefault(name, List.of());
    }

    /** The bulb a Zigbee2MQTT log line says a message could not reach, or null for any other line. */
    public static String failedBulb(byte[] payload) {
        String text = new String(payload, StandardCharsets.UTF_8);
        if (!text.contains("failed")) {
            return null;
        }
        Matcher m = FAILED.matcher(read(text.trim()).path("message").asString(""));
        return m.find() && !SETTINGS.contains(m.group(1)) ? m.group(2) : null;
    }

    /** Whether the page shows {@code name} as not answering on this app's own check. */
    public synchronized boolean isQuiet(String name) {
        return quiet.contains(name);
    }

    public synchronized List<String> bulbNames() {
        return List.copyOf(bulbs.keySet());
    }

    public synchronized House house(Link link, Instant since) {
        List<Light> lights = new ArrayList<>();
        Set<String> cut = new HashSet<>();
        online.forEach((name, up) -> {
            if (Boolean.FALSE.equals(up)) {
                cut.add(name);
            }
        });
        cut.addAll(quiet);
        Map<String, Mesh.Signal> signals = mesh == null ? Map.of() : mesh.signals(cut);
        for (Bulb b : bulbs.values()) {
            JsonNode s = states.get(b.name());
            Boolean on = null;
            Integer brightness = null, warmth = null;
            String mode = null, shade = null;
            Double x = null, y = null;
            if (s != null) {
                String st = s.path("state").asString("");
                on = st.equalsIgnoreCase("ON") ? Boolean.TRUE : st.equalsIgnoreCase("OFF") ? Boolean.FALSE : null;
                brightness = Numbers.intOf(s.path("brightness"));
                warmth = Numbers.intOf(s.path("color_temp"));
                mode = s.path("color_mode").isString() ? s.path("color_mode").asString() : null;
                JsonNode c = s.path("color");
                if (Numbers.doubleOf(c.path("x")) != null && Numbers.doubleOf(c.path("y")) != null) {
                    x = Numbers.doubleOf(c.path("x"));
                    y = Numbers.doubleOf(c.path("y"));
                }
                if (!"color_temp".equals(mode) && x != null) {
                    shade = Colours.fromBulb(x, y, Colours.gamut(b.vendor()));
                } else if (warmth != null) {
                    shade = Colours.fromMired(warmth);
                }
            }
            Mesh.Signal signal = cut.contains(b.name()) ? null : signals.get(b.name());
            lights.add(new Light(b.name(), b.vendor(), b.model(), b.canDim(), b.canWarmth(), b.canColour(),
                    b.warmthMin(), b.warmthMax(), on, brightness, warmth, mode, shade, x, y,
                    quiet.contains(b.name()) ? Boolean.FALSE : online.get(b.name()),
                    signal == null ? null : signal.bars(), signal == null ? null : signal.via()));
        }
        List<Room> list = new ArrayList<>();
        rooms.forEach((name, members) -> list.add(new Room(name, List.copyOf(members))));
        return new House(link, since, List.copyOf(list), List.copyOf(lights));
    }

    /**
     * The gamut a colour for {@code name} is fitted to: the bulb's own, or for a room its first bulb's (each room
     * holds one make of bulb).
     */
    public synchronized Colours.Gamut gamut(String name) {
        Bulb b = bulbs.get(name);
        if (b == null && rooms.containsKey(name) && !rooms.get(name).isEmpty()) {
            b = bulbs.get(rooms.get(name).get(0));
        }
        return Colours.gamut(b == null ? null : b.vendor());
    }

    /**
     * The messages for {@code name}'s change, sent one right after the other. Zigbee2MQTT sends a message's parts in
     * turn and, after each part sent to a room, waits 200 ms for it to settle before the next (after a part sent to
     * one bulb, for the bulb's answer, about 50 ms): a room's level and warmth together reached the bulbs 200 ms
     * apart. While every bulb there is already on, the colour goes as a message of its own beside the level, so
     * both leave at once. A bulb being switched on keeps the one message: Zigbee2MQTT then sends the switch first,
     * while a colour sent apart could overtake it in the mesh and reach a bulb still off, which some bulbs ignore.
     */
    public synchronized List<String> payloads(String name, Change change) {
        Colours.Gamut g = gamut(name);
        boolean shade = change.warmth() != null || change.colour() != null;
        boolean level = change.on() != null || change.brightness() != null;
        if (!shade || !level || Boolean.FALSE.equals(change.on()) || !allOn(name)) {
            return List.of(payload(change, g));
        }
        return List.of(payload(new Change(change.on(), change.brightness(), null, null, change.transition()), g),
                payload(new Change(null, null, change.warmth(), change.colour(), change.transition()), g));
    }

    /**
     * What goes ahead of {@code change}, by the name it goes to, when the change switches on bulbs that are off: their
     * new colour or warmth, and the lowest level, set while they are still off. A bulb switched on fades up from the
     * colour and level it had when it went off: a theme picked while the room was dark first lit it in the old theme,
     * then turned it to the new one, and the Innr bulbs keep their old level while off, so they came on at it and
     * then moved. The bulbs take these while off once told to (see {@link #executeIfOff}), so the switch-on that
     * follows fades from dark straight into the new theme.
     *
     * <p>Each part goes as its own message: Zigbee2MQTT waits 200 ms after each part sent to a room, and separate
     * messages do not wait for each other. The settings go to the whole room when all of it is off, else to each
     * bulb that is off, so the lit ones are left alone. Empty when nothing goes first: the change switches nothing
     * on, every bulb it reaches is already on, or there is neither a colour to set nor a level to lower.
     * {@code switching} names the bulbs just sent a switch-on that Zigbee2MQTT may not show yet: they count as on.
     *
     * <p>A setting every dark bulb already holds is not sent again: the warmth when each says it is at it, the level
     * when each is at the lowest or already near the level asked for ({@link #near}: it then comes on at its own
     * level and moves the little that is left within the fade, which is not seen). Each step sent is waited for before the switch-on goes ({@link MqttGateway#FIRST_STEPS_MS}), a
     * quarter to half a second in which the room stays dark, so a room left ready ({@link #readySteps}) lights with
     * its first message.
     */
    public synchronized Map<String, List<String>> firstSteps(String name, Change change, Predicate<String> switching) {
        boolean switchesOn = Boolean.TRUE.equals(change.on()) || change.on() == null && change.brightness() != null;
        if (!switchesOn) {
            return Map.of();
        }
        List<String> names = rooms.containsKey(name) ? rooms.get(name) : bulbs.containsKey(name) ? List.of(name) : List.of();
        // A bulb just told to switch on may still say off: setting its colour at once would show while it fades up.
        List<String> dark = names.stream().filter(n -> isOff(n) && !switching.test(n)).toList();
        if (dark.isEmpty()) {
            return Map.of();
        }
        boolean shade = change.colour() != null
                || change.warmth() != null && !dark.stream().allMatch(n -> holdsWarmth(n, change.warmth()));
        // Only when the change gives the level: a plain switch-on brings back the level the bulb had.
        boolean level = change.brightness() != null && dark.stream().anyMatch(n -> {
            Integer b = Numbers.intOf(states.get(n).path("brightness"));
            return b == null || b > LOWEST && !near(b, change.brightness());
        });
        if (!shade && !level) {
            return Map.of();
        }
        List<String> targets = dark.size() == names.size() ? List.of(name) : dark;
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String t : targets) {
            List<String> messages = new ArrayList<>();
            if (level) {
                messages.add("{\"state\":null,\"brightness\":1,\"transition\":0}");
            }
            if (shade) {
                ObjectNode p = JSON.createObjectNode();
                if (change.colour() != null) {
                    double[] xy = Colours.toBulb(change.colour(), gamut(t));
                    p.putObject("color").put("x", Math.round(xy[0] * 10000) / 10000.0)
                            .put("y", Math.round(xy[1] * 10000) / 10000.0);
                } else {
                    p.put("color_temp", change.warmth());
                }
                // At once: the bulb is dark, and the switch-on that follows is the fade.
                p.put("transition", 0);
                messages.add(p.toString());
            }
            out.put(t, List.copyOf(messages));
        }
        return out;
    }

    /**
     * What to send {@code room} so that its bulbs, all dark, hold this level and warmth and a switch-on to them needs
     * no first steps: the level and the warmth, each as its own message and only when a bulb does not hold it yet.
     * Empty when the room is not known, when any of its bulbs is not known to be off (a lit bulb would jump), or when
     * all of them hold both already.
     */
    public synchronized List<String> readySteps(String room, int brightness, int warmth) {
        List<String> names = rooms.get(room);
        if (names == null || names.isEmpty() || !names.stream().allMatch(this::isOff)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        if (names.stream().anyMatch(n -> {
            Integer b = Numbers.intOf(states.get(n).path("brightness"));
            return b == null || !near(b, brightness);
        })) {
            out.add("{\"state\":null,\"brightness\":" + brightness + ",\"transition\":0}");
        }
        if (!names.stream().allMatch(n -> holdsWarmth(n, warmth))) {
            out.add("{\"color_temp\":" + warmth + ",\"transition\":0}");
        }
        return out;
    }

    /**
     * Whether a bulb left at {@code held} can come on at it on its way to {@code asked} without the move being seen:
     * within a quarter of the level asked for.
     */
    static boolean near(int held, int asked) {
        return Math.abs(held - asked) * 4 <= asked;
    }

    /**
     * Whether every bulb {@code name} reaches holds the warmth {@code change} asks for. The change then goes without
     * it: Zigbee2MQTT sends a room its level and its warmth as two radio messages 200 ms apart, and the second would
     * reach the bulbs in the middle of the fade, at the moment the end of it is slowed down ({@link #settles}).
     */
    public synchronized boolean holdsShade(String name, Change change) {
        List<String> names = rooms.containsKey(name) ? rooms.get(name) : bulbs.containsKey(name) ? List.of(name) : List.of();
        return change.warmth() != null && change.colour() == null && !names.isEmpty()
                && names.stream().allMatch(n -> holdsWarmth(n, change.warmth()));
    }

    /**
     * How far from its limit a bulb asked for more than it can may say it is, in mireds: the Hue bulbs answer 447 to
     * their own limit of 455. Asked for the night's 500 they never said 500, and got their warmth again before every switch-on.
     */
    static final int LIMIT_OFF_BY = 10;

    /**
     * Whether {@code bulb} says it shows white at this warmth, or at its own limit when asked for more than it can:
     * what it will come on in, while it is off.
     */
    private boolean holdsWarmth(String bulb, int warmth) {
        JsonNode s = states.get(bulb);
        if (s == null || Numbers.intOf(s.path("color_temp")) == null) {
            return false;
        }
        String mode = s.path("color_mode").asString("");
        if (!mode.isEmpty() && !mode.equals("color_temp")) {
            return false;
        }
        int held = Numbers.intOf(s.path("color_temp"));
        Bulb b = bulbs.get(bulb);
        return held == warmth || b != null && (warmth > b.warmthMax() && held >= b.warmthMax() - LIMIT_OFF_BY
                || warmth < b.warmthMin() && held <= b.warmthMin() + LIMIT_OFF_BY);
    }

    /**
     * The level a bulb off is left at to fade up from. Zigbee2MQTT sends 2 for 1 to the Innr bulbs, which take 1 as
     * off; a Hue bulb faded off says 1.
     */
    static final int LOWEST = 2;

    /** Whether {@code change} brings up a room of which a bulb is dark, {@code switching} naming those already told to come on. */
    public synchronized boolean lightsUp(String room, Change change, Predicate<String> switching) {
        return !Boolean.FALSE.equals(change.on()) && change.brightness() != null
                && rooms.getOrDefault(room, List.of()).stream().anyMatch(n -> isOff(n) && !switching.test(n));
    }

    /** The level a room is on its way to, once more, with the time the rest of the way takes. It switches nothing on. */
    static String settles(int brightness) {
        return "{\"state\":null,\"brightness\":" + brightness + ",\"transition\":" + Lights.SETTLES + "}";
    }

    private boolean isOff(String bulb) {
        JsonNode s = states.get(bulb);
        return s != null && s.path("state").asString("").equalsIgnoreCase("OFF");
    }

    /**
     * The message that tells {@code bulb} to take colour and level changes while it is off, or null when Zigbee2MQTT
     * says it already does, or the bulb has not said how it is yet. Bulbs leave this off by default and ignore such a
     * change; it is kept in the bulb, so it is sent once and only again after a reset. Without it,
     * {@link #firstSteps} changes nothing and the switch-on still brings the right theme, only through the old one.
     */
    public synchronized String executeIfOff(String bulb) {
        Bulb b = bulbs.get(bulb);
        JsonNode s = states.get(bulb);
        if (b == null || s == null) {
            return null;
        }
        ObjectNode p = JSON.createObjectNode();
        if ((b.canColour() || b.canWarmth()) && !s.path("color_options").path("execute_if_off").asBoolean(false)) {
            p.putObject("color_options").put("execute_if_off", true);
        }
        if (b.canDim() && !s.path("level_config").path("execute_if_off").asBoolean(false)) {
            p.putObject("level_config").put("execute_if_off", true);
        }
        return p.isEmpty() ? null : p.toString();
    }

    private boolean allOn(String name) {
        List<String> names = rooms.containsKey(name) ? rooms.get(name) : List.of(name);
        if (names.isEmpty()) {
            return false;
        }
        for (String n : names) {
            JsonNode s = states.get(n);
            if (s == null || !s.path("state").asString("").equalsIgnoreCase("ON")) {
                return false;
            }
        }
        return true;
    }

    /**
     * The message Zigbee2MQTT takes on {@code <name>/set} for this change. A colour goes as the colour point fitted
     * to the bulb's own LEDs (see {@link Colours}), not as a #rrggbb Zigbee2MQTT would convert without knowing them.
     */
    public static String payload(Change change, Colours.Gamut gamut) {
        ObjectNode p = JSON.createObjectNode();
        if (change.on() != null) {
            p.put("state", change.on() ? "ON" : "OFF");
        }
        if (change.brightness() != null) {
            p.put("brightness", change.brightness());
        }
        if (change.warmth() != null) {
            p.put("color_temp", change.warmth());
        }
        if (change.colour() != null) {
            double[] xy = Colours.toBulb(change.colour(), gamut);
            p.putObject("color").put("x", Math.round(xy[0] * 10000) / 10000.0).put("y", Math.round(xy[1] * 10000) / 10000.0);
        }
        // Never a jump, whatever made the change: see Lights.FADE. Only a room coming on starts faster than that.
        Double asked = change.transition();
        p.put("transition", asked == null ? Lights.FADE : asked == Lights.RISE ? Lights.RISE : Math.max(Lights.FADE, asked));
        return p.toString();
    }

    /** What to send on {@code <name>/get} so a bulb says how it is. */
    /**
     * What to ask a bulb after {@code change}: whether it is on, and what the change set (its level, warmth or
     * colour), each a read the bulb answers.
     */
    public static String ask(Change change) {
        ObjectNode p = JSON.createObjectNode();
        p.put("state", "");
        if (change.brightness() != null || Boolean.TRUE.equals(change.on())) {
            p.put("brightness", "");
        }
        if (change.warmth() != null) {
            p.put("color_temp", "");
        }
        if (change.colour() != null) {
            p.put("color", "");
        }
        return p.toString();
    }

    public static String askAll() {
        return "{\"state\":\"\",\"brightness\":\"\",\"color_temp\":\"\",\"color\":\"\"}";
    }

    private void readBulbs(JsonNode devices) {
        Map<String, Bulb> found = new LinkedHashMap<>();
        for (JsonNode d : devices) {
            String name = d.path("friendly_name").asString("");
            if (name.isEmpty() || name.contains("/") || d.path("disabled").asBoolean(false)
                    || "Coordinator".equals(d.path("type").asString(""))) {
                continue;
            }
            JsonNode def = d.path("definition");
            JsonNode light = null;
            for (JsonNode e : def.path("exposes")) {
                if ("light".equals(e.path("type").asString(""))) {
                    light = e;
                    break;
                }
            }
            if (light == null) {
                continue;
            }
            boolean dim = false, warm = false, colour = false;
            int min = 153, max = 500;
            for (JsonNode f : light.path("features")) {
                switch (f.path("name").asString("")) {
                    case "brightness" -> dim = true;
                    case "color_temp" -> {
                        warm = true;
                        min = f.path("value_min").asInt(min);
                        max = f.path("value_max").asInt(max);
                    }
                    case "color_xy", "color_hs" -> colour = true;
                    default -> { }
                }
            }
            found.put(name, new Bulb(name, d.path("ieee_address").asString(""), def.path("vendor").asString(""),
                    def.path("model").asString(""), dim, warm, colour, min, max));
        }
        List<Map.Entry<String, Bulb>> sorted = new ArrayList<>(found.entrySet());
        sorted.sort(Map.Entry.comparingByKey(Comparator.naturalOrder()));
        bulbs.clear();
        sorted.forEach(e -> bulbs.put(e.getKey(), e.getValue()));
    }

    private void readRooms() {
        Map<String, String> byIeee = new HashMap<>();
        bulbs.values().forEach(b -> byIeee.put(b.ieee(), b.name()));
        rooms.clear();
        for (JsonNode g : rawGroups) {
            String name = g.path("friendly_name").asString("");
            if (name.isEmpty() || name.contains("/") || bulbs.containsKey(name)) {
                continue;
            }
            List<String> members = new ArrayList<>();
            for (JsonNode m : g.path("members")) {
                String bulb = byIeee.get(m.path("ieee_address").asString(""));
                if (bulb != null && !members.contains(bulb)) {
                    members.add(bulb);
                }
            }
            members.sort(Comparator.naturalOrder());
            rooms.put(name, members);
        }
    }

    private static JsonNode read(String text) {
        try {
            return JSON.readTree(text);
        } catch (JacksonException e) {
            return JSON.missingNode();
        }
    }
}
