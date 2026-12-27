package work.osmosis.homecontrol.sensor;

import work.osmosis.homecontrol.home.Home;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.notify.WhereAsk;
import work.osmosis.homecontrol.lights.House;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.LightGateway;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.reflex.FloorPlan;
import work.osmosis.homecontrol.reflex.PastPeople;
import work.osmosis.homecontrol.reflex.People;
import work.osmosis.homecontrol.reflex.Presence;
import work.osmosis.homecontrol.reflex.Reflex;

/**
 * What the owner says against what the sensor sees. The page's four buttons (the living room, the kitchen, the
 * bedroom, or none of them) each add one line to a file next to the jar: the time, what was said, the sensor's
 * full reading and summary at that moment, which area the floor plan puts each tracked person in and where the
 * sensor stood, what the lights rule took each room to be, and each room's lights. That sensor is the living room's;
 * newer lines also say what every sensor of the home made of the moment ({@code home}): each one's room and whether
 * it answers and holds someone, what each tracker saw, and the people on the floor all of them together come to. Read later, the lines show where
 * the sensor and the lights rule are right and where they need tuning. The word is then given to the rule, which
 * takes it as read: the named room's lights come on and the others go off at once ({@link Reflex#told}). Older
 * lines, from an earlier pair of buttons ("I'm in the living room" and "I'm not"), say "here" or "away".
 *
 * <p>A floor planner on another site ({@code home.sensor.shared-with}) adds a third kind of line, a mark: where the
 * owner says they really were, in floor metres as the planner draws the home, for a moment of their choosing (now, or one they scrolled back to). The
 * line carries the sensor's reading at that moment, live or from the recording, what every sensor of the home made of
 * it ({@code home}, as above, in newer lines), and (in newer lines) the people
 * the planner showed then with where it drew the sensor, so the marks and the readings can be fitted to each other
 * later. The marks are the only lines read back, for the planner to draw them.
 */
@Service
public class Feedback {

    /** What the page asks: which area the owner is in right now, or none (another room, or out of the house). */
    public record Request(FloorPlan.Room room) {
    }

    /** What the page gets back: when the note was taken and what it says. */
    public record Note(Instant at, String said) {
    }

    /**
     * What the planner asks: where the owner was, in floor metres, and the moment (ms since 1970; now when left out).
     * It may add what it showed at that moment: each person the sensor placed ({@code seen}) and where it drew the
     * sensor standing ({@code placement}), so the line says both where the owner was and where the sensor put them.
     */
    public record Spot(Double x, Double z, Long at, List<Seen> seen, Drawn placement) {
        public Spot(Double x, Double z, Long at) {
            this(x, z, at, null, null);
        }
    }

    /**
     * One person as the planner drew them: the tracker's slot, its reading (metres right of and ahead of the sensor)
     * and the floor spot the planner turned that into. The page says which sensor placed them; the planner, which
     * knows only the living room's, leaves it out.
     */
    public record Seen(Integer n, Double sensorX, Double sensorY, Double x, Double z, Integer sensor) {
    }

    /** Where the planner drew the sensor: floor metres, height in metres, facing in degrees. */
    public record Drawn(Double x, Double z, Double height, Double facing) {
    }

    /** A mark as kept and given back: the moment it is for (ms since 1970) and the floor spot. */
    public record Mark(long at, double x, double z) {
    }

    /** A note that was refused, with the reason the page shows. */
    public static class Refused extends RuntimeException {
        Refused(String reason) {
            super(reason);
        }
    }

    /** What each answer is written down as. */
    static final Map<FloorPlan.Room, String> SAID = Map.of(FloorPlan.Room.LIVING_ROOM, "living room",
            FloorPlan.Room.KITCHEN, "kitchen", FloorPlan.Room.BEDROOM, "bedroom", FloorPlan.Room.NONE, "not in any");
    /** A tap or two a second is a person; more is something running away. */
    static final int BURST = 5;
    static final double PER_SECOND = 1;
    /** How far past the plan's outer size a mark may land: a finger is not that precise. */
    static final double PAST = 0.5;
    /** A mark for a moment further back than the recording is kept, or ahead of the clock, is a mistake. */
    static final Duration MARK_BACK = Duration.ofDays(8), MARK_AHEAD = Duration.ofSeconds(10);
    /** A tracker follows at most three people; room for a handful of sensors. */
    static final int MAX_SEEN = 15;
    /** A mark within this of now takes the live reading rather than the recording. */
    static final long LIVE_MS = 2000;

    private final Sensors sensors;
    private final Presence presence;
    private final Reflex reflex;
    private final LightGateway lights;
    private final History history;
    private final ObjectMapper json;
    private final Path file;
    /** The phone's question now and then; none in tests. */
    private final WhereAsk asks;
    /** What every sensor of the home makes of this moment, for the line; nothing in tests of one sensor. */
    private final Supplier<Map<String, Object>> home;
    /** The same for a past moment (ms since 1970), from the recordings. */
    private final LongFunction<Map<String, Object>> homeThen;
    private double tokens = BURST;
    private long last = System.nanoTime();

    Feedback(Sensors sensors, Presence presence, Reflex reflex, LightGateway lights, History history, ObjectMapper json, String file) {
        this(sensors, presence, reflex, lights, history, json, file, null, Map::of, at -> Map.of());
    }

    @Autowired
    public Feedback(Sensors sensors, Presence presence, Reflex reflex, LightGateway lights, History history, ObjectMapper json,
                    @Value("${home.sensor.feedback-file:data/feedback.jsonl}") String file, WhereAsk asks,
                    MoreSensors more, HomePresence home, People people, Recordings recordings, PastPeople pastPeople) {
        this(sensors, presence, reflex, lights, history, json, file, asks, () -> home(home.sensors(), more.live(), people.now()), at -> {
            Map<Integer, Reading> then = recordings.at(at);
            return home(home.sensors(then), then.entrySet().stream()
                    .map(e -> new MoreSensors.Live(e.getKey(), MoreSensors.Seen.of(e.getValue()))).toList(), pastPeople.at(at, then));
        });
    }

    private static Map<String, Object> home(List<HomePresence.Status> sensors, List<MoreSensors.Live> seen, List<People.Person> people) {
        Map<String, Object> home = new LinkedHashMap<>();
        home.put("sensors", sensors);
        home.put("seen", seen);
        home.put("people", people);
        return home;
    }

    Feedback(Sensors sensors, Presence presence, Reflex reflex, LightGateway lights, History history, ObjectMapper json, String file, WhereAsk asks,
             Supplier<Map<String, Object>> home, LongFunction<Map<String, Object>> homeThen) {
        this.asks = asks;
        this.home = home;
        this.homeThen = homeThen;
        this.sensors = sensors;
        this.presence = presence;
        this.reflex = reflex;
        this.lights = lights;
        this.history = history;
        this.json = json;
        this.file = Path.of(file);
    }

    /** Keeps where the owner says they are, with what the sensor saw and the rule thought, then gives the rule their word. */
    public synchronized Note note(Request r) {
        if (r.room() == null) {
            throw new Refused("Say where you are");
        }
        take();
        Instant now = Instant.now();
        String said = SAID.get(r.room());
        Reading reading = sensors.reading();
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("at", now);
        line.put("said", said);
        line.put("summary", sensors.summary());
        line.put("sensor", reading);
        line.put("areas", presence.areas(reading));
        line.put("placement", presence.placement());
        line.put("reflex", reflex.state());
        line.put("lights", lit());
        everySensor(line, home.get());
        asked(line);
        reflex.told(r.room());
        keep(line);
        return new Note(now, said);
    }

    /** Keeps where the owner says they were, with what the sensor saw at that moment. */
    public synchronized Mark spot(Spot s) {
        if (s.x() == null || s.z() == null) {
            throw new Refused("Say where you are");
        }
        Home.Plan plan = Home.get().plan();
        if (plan == null) {
            throw new Refused("There is no floor plan to mark a spot on");
        }
        if (s.x() < 0 || s.x() > plan.width() + PAST || s.z() < 0 || s.z() > plan.depth() + PAST) {
            throw new Refused("That spot is outside the flat");
        }
        Instant now = Instant.now();
        Instant at = s.at() == null ? now : Instant.ofEpochMilli(s.at());
        if (at.isAfter(now.plus(MARK_AHEAD)) || at.isBefore(now.minus(MARK_BACK))) {
            throw new Refused("That moment is outside the week the sensor keeps");
        }
        List<Seen> seen = s.seen() == null ? List.of() : s.seen();
        if (seen.size() > MAX_SEEN || seen.stream().anyMatch(p -> p == null || !finite(p.sensorX(), p.sensorY(), p.x(), p.z()))) {
            throw new Refused("The sensor's people don't look right");
        }
        Drawn drawn = s.placement();
        if (drawn != null && !finite(drawn.x(), drawn.z(), drawn.height(), drawn.facing())) {
            throw new Refused("The sensor's place doesn't look right");
        }
        take();
        boolean live = Math.abs(Duration.between(at, now).toMillis()) < LIVE_MS;
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("at", at);
        line.put("noted", now);
        line.put("said", "spot");
        line.put("spot", Map.of("x", s.x(), "z", s.z()));
        if (s.seen() != null) {
            line.put("shown", seen);
        }
        if (drawn != null) {
            line.put("drawnFrom", drawn);
        }
        if (live) {
            line.put("summary", sensors.summary());
            line.put("sensor", sensors.reading());
            asked(line);
        } else {
            List<History.Frame> frames = history.frames(at.toEpochMilli(), 0);
            line.put("sensor", frames.isEmpty() ? null : frames.get(0).reading());
        }
        everySensor(line, live ? home.get() : homeThen.apply(at.toEpochMilli()));
        line.put("reflex", reflex.state());
        line.put("lights", lit());
        keep(line);
        return new Mark(at.toEpochMilli(), s.x(), s.z());
    }

    private static void everySensor(Map<String, Object> line, Map<String, Object> home) {
        if (!home.isEmpty()) {
            line.put("home", home);
        }
    }

    /**
     * An answer for now: when the phone had asked, if this answers it ({@link WhereAsk}). Those answers are a fair
     * sample of the day; the others come mostly when the lights were wrong.
     */
    private void asked(Map<String, Object> line) {
        Instant q = asks == null ? null : asks.answered();
        if (q != null) {
            line.put("asked", q);
        }
    }

    private static boolean finite(Double... v) {
        for (Double d : v) {
            if (d == null || !Double.isFinite(d) || Math.abs(d) > 100) {
                return false;
            }
        }
        return true;
    }

    private void keep(Map<String, Object> line) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, json.writeValueAsString(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not keep the note", e);
        }
    }

    /** Each room's lights as last heard, by room name: whether any is on, how many are, out of how many. */
    private Map<String, Object> lit() {
        House house = lights.house();
        Map<String, Object> rooms = new LinkedHashMap<>();
        for (Room room : house.rooms()) {
            int on = 0;
            for (String name : room.lights()) {
                Light l = house.light(name);
                if (l != null && l.on()) {
                    on++;
                }
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("on", on > 0);
            m.put("lit", on);
            m.put("of", room.lights().size());
            rooms.put(room.name(), m);
        }
        return rooms;
    }

    private void take() {
        long now = System.nanoTime();
        tokens = Math.min(BURST, tokens + (now - last) / 1e9 * PER_SECOND);
        last = now;
        if (tokens < 1) {
            throw new Refused("That is a lot of notes at once; give it a moment");
        }
        tokens -= 1;
    }
}
