package work.osmosis.homecontrol.reflex;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import com.fasterxml.jackson.annotation.JsonIgnore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.lights.LightLog;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.sensor.Reading;

/**
 * Moments when it is known whether someone was in the living room, the kitchen or the bedroom: what a model of the sensors
 * learns from, and what the lights rule is scored against. Nothing is stored here; each look works them
 * out again from two files that are kept anyway, so the past counts too.
 *
 * <ul>
 * <li>What a person said ({@link Strength#SAID}): the "Where are you?" buttons and the spots marked as "I'm here",
 * read from the feedback file. Naming a room says the other rooms were empty, as the lights rule takes it.
 * <li>What a person did ({@link Strength#STRONG}): a room the rule switched off that was switched on again by hand
 * (the page, or at the light) within {@link #BACK_ON}. The rule took it to be empty and someone was there.
 * <li>Less sure ({@link Strength#WEAK}): the whole home switched on within {@link #BACK_ON} of the rule switching a
 * room off (a scene can be picked from anywhere), and a room switched off by hand within {@link #OFF_SOON} of the
 * rule switching it on (the rule saw someone who was not there, or they wanted it dark).
 * </ul>
 * A correction counts once: after a change by hand, the next one in that room needs the rule to act again first.
 */
@Service
public class Labels {

    private static final Logger log = LoggerFactory.getLogger(Labels.class);

    /** How sure a label is: said by a person, shown by what they did, or only likely. */
    public enum Strength { SAID, STRONG, WEAK }

    /**
     * At {@code at} (ms since 1970), whether someone was in {@code room}, how sure that is, and why it is known;
     * {@code rule} is what the lights rule took the room to be then (the way it last switched it), null if it never had;
     * {@code asked} is an answer to the phone's question at a random moment, a fair sample of the day; {@code reading} is the followed sensor's, kept with an answer.
     */
    public record Label(long at, String room, boolean present, Strength strength, String why, Boolean rule,
                        boolean asked, @JsonIgnore Reading reading) {
        Label(long at, String room, boolean present, Strength strength, String why) {
            this(at, room, present, strength, why, null, false, null);
        }

        Label(long at, String room, boolean present, Strength strength, String why, Reading reading) {
            this(at, room, present, strength, why, null, false, reading);
        }

        Label(long at, String room, boolean present, Strength strength, String why, Boolean rule, Reading reading) {
            this(at, room, present, strength, why, rule, false, reading);
        }

        Label withRule(Boolean rule) {
            return new Label(at, room, present, strength, why, rule, asked, reading);
        }
    }

    /** What the page shows: how many of each strength, and the latest few. */
    public record Summary(int said, int strong, int weak, List<Label> latest) {
    }

    static final String BEDROOM = "Bedroom";
    /** The rooms something is known of: every one with a sensor, whether or not its lights follow the rule. */
    static final List<String> ROOMS = List.of(Reflex.ROOM, Reflex.KITCHEN, BEDROOM);
    static final long BACK_ON = 120_000, OFF_SOON = 60_000;
    /** How far from the moment it is about an answer may be noted and still say what the rule had then. */
    static final long LIVE = 10_000;
    static final int LATEST = 20;
    /** How the rule's switches after an answer begin ({@code Reflex.Zone.told}). */
    static final String TOLD = "you said";

    private final LightLog history;
    private final Lights lights;
    private final Path feedback;
    private final ObjectMapper json;

    @Autowired
    public Labels(LightLog history, Lights lights, ObjectMapper json,
                  @Value("${home.sensor.feedback-file:data/feedback.jsonl}") String feedback) {
        this.json = json;
        this.history = history;
        this.lights = lights;
        this.feedback = feedback.isBlank() ? null : Path.of(feedback);
    }

    /** Every label, oldest first. */
    public List<Label> all() {
        Map<String, List<String>> rooms = new HashMap<>();
        for (Room r : lights.view().rooms()) {
            rooms.put(r.name(), r.lights());
        }
        List<LightLog.Event> events = history.all();
        List<Label> out = new ArrayList<>(answers(readFeedback(), json));
        out.addAll(fromLights(events, rooms));
        out.sort(Comparator.comparingLong(Label::at));
        return withRule(out, events, rooms);
    }

    /**
     * Each label with what the rule took its room to be at that moment: as kept with an answer, else the way it
     * last switched the room.
     */
    static List<Label> withRule(List<Label> labels, List<LightLog.Event> events, Map<String, List<String>> rooms) {
        Map<String, TreeMap<Long, Boolean>> rule = new HashMap<>();
        for (LightLog.Event e : events) {
            if ("sensor".equals(e.source()) && e.on() != null) {
                for (String room : rooms(e, rooms)) {
                    rule.computeIfAbsent(room, r -> new TreeMap<>()).put(e.at(), e.on());
                }
            }
        }
        List<Label> out = new ArrayList<>(labels.size());
        for (Label l : labels) {
            Map.Entry<Long, Boolean> last = rule.getOrDefault(l.room(), new TreeMap<>()).floorEntry(l.at());
            out.add(l.rule() != null ? l : l.withRule(last == null ? null : last.getValue()));
        }
        return out;
    }

    public Summary summary() {
        List<Label> all = all();
        int said = 0, strong = 0, weak = 0;
        for (Label l : all) {
            switch (l.strength()) {
                case SAID -> said++;
                case STRONG -> strong++;
                case WEAK -> weak++;
            }
        }
        return new Summary(said, strong, weak, all.subList(Math.max(0, all.size() - LATEST), all.size()).reversed());
    }

    private List<JsonNode> readFeedback() {
        List<JsonNode> out = new ArrayList<>();
        if (feedback == null || !Files.exists(feedback)) {
            return out;
        }
        try {
            for (String line : Files.readAllLines(feedback, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    out.add(json.readTree(line));
                } catch (RuntimeException bad) {
                    // A half-written last line after a crash: the others still count.
                }
            }
        } catch (IOException e) {
            log.warn("Could not read the answers in {}: {}", feedback, e.getMessage());
        }
        return out;
    }

    /** The answers and marks given on the page, one label per room each says something about, with the sensor as it was. */
    static List<Label> answers(List<JsonNode> lines, ObjectMapper json) {
        List<Label> out = new ArrayList<>();
        for (JsonNode n : lines) {
            String said = n.path("said").asString("");
            long at;
            try {
                at = Instant.parse(n.path("at").asString("")).toEpochMilli();
            } catch (RuntimeException bad) {
                continue;
            }
            Reading reading = null;
            if (n.path("sensor").isObject()) {
                try {
                    reading = json.treeToValue(n.path("sensor"), Reading.class);
                } catch (RuntimeException bad) {
                    // An older shape of reading: the label still counts, the recording may have the moment.
                }
            }
            boolean asked = n.has("asked");
            // A spot marked for a moment scrolled back to keeps the rule as it was when it was marked, not then: the
            // lights' history says what the rule had the room as then (withRule).
            boolean then = !n.has("noted") || Math.abs(noted(n) - at) <= LIVE;
            String in;
            boolean others;
            switch (said) {
                // Older answers came from two buttons, "I'm in the living room" and "I'm not": they say nothing of the other rooms.
                case "here" -> { in = Reflex.ROOM; others = false; }
                case "away" -> {
                    out.add(new Label(at, Reflex.ROOM, false, Strength.SAID, "you said you were not in it", then ? ruleThen(n, Reflex.ROOM) : null, asked, reading));
                    continue;
                }
                case "living room" -> { in = Reflex.ROOM; others = true; }
                case "kitchen" -> { in = Reflex.KITCHEN; others = true; }
                case "bedroom" -> { in = BEDROOM; others = true; }
                case "not in any" -> { in = null; others = true; }
                case "spot" -> {
                    JsonNode s = n.path("spot");
                    if (!s.has("x") || !s.has("z")) {
                        continue;
                    }
                    FloorPlan.Room r = FloorPlan.room(new double[] {s.path("x").asDouble(), s.path("z").asDouble()});
                    if (r == FloorPlan.Room.NONE) {
                        continue;
                    }
                    in = r == FloorPlan.Room.LIVING_ROOM ? Reflex.ROOM : r == FloorPlan.Room.KITCHEN ? Reflex.KITCHEN : BEDROOM;
                    others = true;
                }
                default -> {
                    continue;
                }
            }
            for (String room : ROOMS) {
                if (room.equals(in)) {
                    out.add(new Label(at, room, true, Strength.SAID, said.equals("spot") ? "you marked a spot in it" : "you said you were in it", then ? ruleThen(n, room) : null, asked, reading));
                } else if (others) {
                    out.add(new Label(at, room, false, Strength.SAID, said.equals("spot") ? "you marked a spot elsewhere" : "you said you were elsewhere", then ? ruleThen(n, room) : null, asked, reading));
                }
            }
        }
        return out;
    }

    private static long noted(JsonNode n) {
        try {
            return Instant.parse(n.path("noted").asString("")).toEpochMilli();
        } catch (RuntimeException bad) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * What the sensors took {@code room} to be when an answer was given, as kept with it: someone or nobody as the
     * one view of where people are had it (kept since 27 December 2026); where that could not tell, or was not kept
     * yet, what the rule held the room at: each room's own view since
     * the kitchen joined, before that one view, of the living room; null for a room the rule did not follow then. Someone is there as far as the rule goes while it
     * holds the room lit: someone seen in it, the wait after they left still running, or the room kept on for someone
     * sitting still. Read as only the first, some misses scored against it would be the rule holding the light on
     * for someone who was there.
     */
    static Boolean ruleThen(JsonNode line, String room) {
        JsonNode r = line.path("reflex");
        JsonNode own = r.path("rooms").path(room);
        // Since the lights go by one view of where people are, that view is kept with the answer: it is what is
        // scored, whether the room's lights follow it or not.
        String is = own.path("is").asString("");
        if (is.equals("SOMEONE") || is.equals("NOBODY")) {
            return is.equals("SOMEONE");
        }
        if (own.path("present").isBoolean()) {
            JsonNode follows = r.path("auto").path(room);
            if (is.isEmpty() && follows.isBoolean() && !follows.asBoolean()) {
                // Kept before that view was: a room the rule did not follow says nothing.
                return null;
            }
            return own.path("present").asBoolean() || own.path("waiting").asBoolean(false) || own.path("keptOn").isString();
        }
        return room.equals(Reflex.ROOM) && !r.path("rooms").isObject() && r.path("present").isBoolean()
                ? r.path("present").asBoolean() || r.path("keptOn").isString() : null;
    }

    /** The corrections in the lights' history, oldest first, given which bulbs each room has. */
    static List<Label> fromLights(List<LightLog.Event> events, Map<String, List<String>> rooms) {
        List<Label> out = new ArrayList<>();
        Map<String, LightLog.Event> rule = new HashMap<>();
        for (LightLog.Event e : events) {
            if (e.on() == null) {
                continue;
            }
            List<String> touched = rooms(e, rooms);
            if ("sensor".equals(e.source())) {
                if (e.detail() != null && e.detail().startsWith(TOLD)) {
                    // The rule following what a person said, not its own view: no correction is read against it.
                    touched.forEach(rule::remove);
                } else {
                    touched.forEach(r -> rule.put(r, e));
                }
                continue;
            }
            if (!"page".equals(e.source()) && !"outside".equals(e.source())) {
                continue;
            }
            boolean whole = "all".equals(e.kind());
            for (String room : touched) {
                LightLog.Event r = rule.remove(room);
                if (r == null) {
                    continue;
                }
                long after = e.at() - r.at();
                if (e.on() && !r.on() && after <= BACK_ON) {
                    out.add(new Label(r.at(), room, true, whole ? Strength.WEAK : Strength.STRONG,
                            (whole ? "the whole home" : "it") + " was switched on " + after / 1000 + " s after the rule switched it off"));
                } else if (!e.on() && r.on() && after <= OFF_SOON && !whole) {
                    out.add(new Label(r.at(), room, false, Strength.WEAK,
                            "it was switched off " + after / 1000 + " s after the rule switched it on"));
                }
            }
        }
        return out;
    }

    /** The rooms a change was for: a room, the whole home, or bulbs. */
    private static List<String> rooms(LightLog.Event e, Map<String, List<String>> rooms) {
        List<String> out = new ArrayList<>();
        for (String room : ROOMS) {
            List<String> bulbs = rooms.getOrDefault(room, List.of());
            boolean hit = "all".equals(e.kind())
                    || ("room".equals(e.kind()) && room.equals(e.target()))
                    || (e.target() != null && !"room".equals(e.kind()) && bulbs.contains(e.target()))
                    || (e.lights() != null && e.lights().stream().anyMatch(bulbs::contains));
            if (hit) {
                out.add(room);
            }
        }
        return out;
    }
}
