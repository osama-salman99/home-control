package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.lights.House;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.LightLog;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.sensor.Feed;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.Reading;

/** The two feeds next to each other: the lights go by one, the other is worked out and written down and switches nothing. */
class SideBySideTest {

    static final int LIVING = RoomSensorsTest.LIVING, COOKING = RoomSensorsTest.COOKING, SLEEPING = RoomSensorsTest.SLEEPING;
    static final double[] COUNTER = {2.0, 7.6};
    /** Seconds after a start before anything is said of an empty room. */
    static final int START = 70;

    final ReflexTest.HandClock clock = new ReflexTest.HandClock();
    final long began = clock.now.toEpochMilli();
    final ReflexTest.FakeLights bulbs = new ReflexTest.FakeLights() {
        @Override
        public House house() {
            House h = super.house();
            List<Room> rooms = new ArrayList<>(h.rooms());
            rooms.add(new Room("Bedroom", List.of("Bedroom 1")));
            List<Light> all = new ArrayList<>(h.lights());
            all.add(light("Bedroom 1"));
            return new House(h.link(), h.linkSince(), rooms, all);
        }
    };
    ReflexTest.HandTimer timer = new ReflexTest.HandTimer(clock);
    /** Every sensor as the feed the app goes by has it, and as the other feed has it. */
    final Map<Integer, ReflexTest.FakeSensor> driving = new TreeMap<>(), other = new TreeMap<>();
    /** What the other feed said, a look every fifth of a second, as its recordings keep it. */
    final Map<Integer, List<History.Frame>> recorded = new TreeMap<>();
    final ObjectMapper json = new ObjectMapper();
    Path dir, file;
    Lights lights;
    Presence first, second;
    Reflex rule;
    SideBySide side;

    @BeforeEach
    void start(@TempDir Path dir) {
        this.dir = dir;
        file = dir.resolve("side-by-side.jsonl");
        bulbs.tracks = true;
        for (int n : RoomSensorsTest.PLACES.keySet()) {
            driving.put(n, new ReflexTest.FakeSensor());
            other.put(n, new ReflexTest.FakeSensor());
            recorded.put(n, new ArrayList<>());
        }
        app(true);
        for (Map<Integer, ReflexTest.FakeSensor> feed : List.of(driving, other)) {
            feed.values().forEach(r -> r.sees(false));
        }
    }

    @AfterEach
    void stop() {
        timer.shutdownNow();
    }

    /** The app as it starts: the lights rule on the feed that drives, the other feed beside it, going on from its recordings or from nothing. */
    void app(boolean fromRecordings) {
        lights = new Lights(bulbs, new LightLog(bulbs, dir.resolve("lights.jsonl"), clock::instant), 1000, 10).by(() -> clock.now.toEpochMilli());
        first = presence(driving);
        second = presence(other);
        rule = new Reflex(first, lights, json, dir.resolve("reflex.json").toString(), timer, clock);
        rule.levelBy(room -> new Reflex.Level(200, 370, "as it is now"));
        StillThere still = new StillThere(second, new PastRooms.Records() {
            @Override
            public List<History.Frame> sampled(int number, long at, int count, long step) {
                List<History.Frame> out = new ArrayList<>(), all = fromRecordings ? recorded.get(number) : List.of();
                for (int i = 0; i < count; i++) {
                    long t = at + i * step;
                    int k = (int) Math.floorDiv(t - began, History.FRAME_MS);
                    out.add(new History.Frame(t, k < 0 || all.isEmpty() ? null : all.get(Math.min(k, all.size() - 1)).reading()));
                }
                return out;
            }

            @Override
            public Placement placement(int number, long at) {
                return RoomSensorsTest.PLACES.get(number);
            }

            @Override
            public List<Integer> numbers() {
                return List.copyOf(other.keySet());
            }

            @Override
            public Integer in(FloorPlan.Room room) {
                return sensorIn(room);
            }
        }, null, Standby.alone(), () -> clock.now.toEpochMilli(), "the readings feed");
        side = new SideBySide(first, second, still, Feed.VALUES, file, Standby.alone(), () -> clock.now.toEpochMilli());
        side.begin(clock.now.toEpochMilli());
        side.goOn(clock.now.toEpochMilli());
    }

    Presence presence(Map<Integer, ReflexTest.FakeSensor> radars) {
        return new Presence(new Presence.Eyes() {
            @Override
            public List<Integer> numbers() {
                return List.copyOf(radars.keySet());
            }

            @Override
            public Reading reading(int number) {
                return SideBySideTest.this.reading(radars, number);
            }

            @Override
            public Placement placement(int number) {
                return RoomSensorsTest.PLACES.get(number);
            }

            @Override
            public Integer in(FloorPlan.Room room) {
                return sensorIn(room);
            }

            @Override
            public void watch(IntConsumer onReading) {
                radars.forEach((n, r) -> r.watch(() -> onReading.accept(n)));
            }
        }, null, clock);
    }

    Reading reading(Map<Integer, ReflexTest.FakeSensor> radars, int n) {
        Reading r = radars.get(n).sensor();
        return r == null || r.heardAt() == null ? r : new Reading(r.online(), clock.now, r.tracker(), r.range(), r.air());
    }

    static Integer sensorIn(FloorPlan.Room room) {
        return switch (room) {
            case LIVING_ROOM -> LIVING;
            case KITCHEN -> COOKING;
            case BEDROOM -> SLEEPING;
            default -> null;
        };
    }

    /** A fifth of a second in which every sensor says, by both feeds, what it says now. */
    void tick() {
        for (Map<Integer, ReflexTest.FakeSensor> feed : List.of(driving, other)) {
            feed.values().forEach(r -> List.copyOf(r.watchers).forEach(Runnable::run));
        }
        recorded.forEach((n, l) -> l.add(new History.Frame(clock.now.toEpochMilli(), reading(other, n))));
        clock.now = clock.now.plusMillis(History.FRAME_MS);
        timer.fireDue();
    }

    void sees(Map<Integer, ReflexTest.FakeSensor> feed, int sensor, double x, double z) {
        double[] t = ReflexTest.tracker(RoomSensorsTest.PLACES.get(sensor), new double[] {x, z});
        ReflexTest.FakeSensor r = feed.get(sensor);
        r.say("sensor/ld2450_target-1_x/state", (int) Math.round(-t[0] * 1000));
        r.say("sensor/ld2450_target-1_y/state", (int) Math.round(t[1] * 1000));
        r.sensor.accept("binary_sensor/ld2450_presence/state", "ON".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** The tracker loses whoever it had, as it does when they keep still. */
    @SafeVarargs
    final void lost(int sensor, Map<Integer, ReflexTest.FakeSensor>... feeds) {
        for (Map<Integer, ReflexTest.FakeSensor> feed : feeds) {
            ReflexTest.FakeSensor r = feed.get(sensor);
            r.say("sensor/ld2450_target-1_x/state", 0);
            r.say("sensor/ld2450_target-1_y/state", 0);
            r.sensor.accept("binary_sensor/ld2450_presence/state", "OFF".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    /** Someone walks at a metre a second, seen by one sensor, as these feeds have it. */
    @SafeVarargs
    final void walks(int sensor, double[] from, double[] to, Map<Integer, ReflexTest.FakeSensor>... feeds) {
        int steps = (int) Math.ceil(Math.hypot(to[0] - from[0], to[1] - from[1]) / 0.2);
        for (int i = 1; i <= steps; i++) {
            for (Map<Integer, ReflexTest.FakeSensor> feed : feeds) {
                sees(feed, sensor, from[0] + (to[0] - from[0]) * i / steps, from[1] + (to[1] - from[1]) * i / steps);
            }
            tick();
        }
    }

    void idles(double seconds) {
        for (int i = 0; i < seconds * 5; i++) {
            tick();
        }
    }

    List<String> switchedOn() {
        List<String> rooms = new ArrayList<>();
        for (int i = 0; i < bulbs.sent.size(); i++) {
            if (Boolean.TRUE.equals(bulbs.changes.get(i).on())) {
                rooms.add(bulbs.sent.get(i));
            }
        }
        return rooms;
    }

    List<JsonNode> lines() throws Exception {
        side.write();
        List<JsonNode> out = new ArrayList<>();
        for (String l : Files.readAllLines(file)) {
            out.add(json.readTree(l));
        }
        return out;
    }

    /** The kitchen as a feed has it in a line of the file: the middle one of the three rooms. */
    static char kitchen(JsonNode line, String feed) {
        return line.path(feed).asString().charAt(1);
    }

    @Test
    void whatOnlyTheOtherFeedSeesSwitchesNothingAndIsWrittenDown() throws Exception {
        idles(START);
        walks(COOKING, new double[] {2.0, 6.4}, COUNTER, other);
        assertThat(bulbs.sent).as("the other feed has no way to the lights").isEmpty();
        assertThat(rule.state().rooms().get("Kitchen").present()).isFalse();
        assertThat(first.now().rooms().get(FloorPlan.Room.KITCHEN).is()).isNotEqualTo(Presence.Is.SOMEONE);
        assertThat(side.beside().rooms().get(FloorPlan.Room.KITCHEN).is()).isEqualTo(Presence.Is.SOMEONE);
        JsonNode apart = lines().getLast();
        assertThat(apart.path("drives").asString()).isEqualTo("values");
        assertThat(kitchen(apart, "values")).isEqualTo('n');
        assertThat(kitchen(apart, "readings")).isEqualTo('S');
        assertThat(apart.path("people").path("values").asInt()).isZero();
        assertThat(apart.path("people").path("readings").asInt()).isEqualTo(1);
        assertThat(apart.path("at").asLong()).isBetween(began, clock.now.toEpochMilli());

        // The feed the app goes by sees them as well: now the light comes on, and the file says the two agree.
        walks(COOKING, new double[] {2.0, 6.4}, COUNTER, driving);
        assertThat(switchedOn()).containsExactly("Kitchen");
        JsonNode agreed = lines().getLast();
        assertThat(kitchen(agreed, "values")).isEqualTo('S');
        assertThat(kitchen(agreed, "readings")).isEqualTo('S');
    }

    /** Nothing changing writes nothing: a line only when what either feed says of the rooms or the people changes. */
    @Test
    void aQuietHomeWritesNoLines() throws Exception {
        idles(START);
        int before = lines().size();
        idles(30);
        assertThat(lines()).hasSize(before);
    }

    /** Months of lines must not fill the disk: a full file is put aside once and a new one begun. */
    @Test
    void aFullFileIsPutAsideAndANewOneBegun() throws Exception {
        idles(START);
        int before = lines().size();
        side.most = 10;
        walks(COOKING, new double[] {2.0, 6.4}, COUNTER, other);
        assertThat(lines()).as("only what came since").isNotEmpty().hasSizeLessThan(before + 20);
        assertThat(Files.readAllLines(file.resolveSibling("side-by-side.jsonl.1"))).hasSize(before);
        assertThat(lines().getLast().path("readings").asString().charAt(1)).isEqualTo('S');
    }

    @Test
    void someoneSayingWhereTheyAreIsToldToBothFeeds() throws Exception {
        idles(START);
        rule.told(FloorPlan.Room.KITCHEN);
        assertThat(first.now().rooms().get(FloorPlan.Room.KITCHEN).is()).isEqualTo(Presence.Is.SOMEONE);
        assertThat(side.beside().rooms().get(FloorPlan.Room.KITCHEN).is()).isEqualTo(Presence.Is.SOMEONE);
    }

    /**
     * A restart loses nothing of the other feed: it goes on from its own recordings, so someone who walked in and is
     * no longer seen, keeping still, is still there, and the lines written before stay in the file.
     */
    @Test
    void aRestartGoesOnWithTheOtherFeedFromItsOwnRecordings() throws Exception {
        idles(START);
        walks(COOKING, new double[] {2.0, 6.4}, COUNTER, driving, other);
        lost(COOKING, driving, other);
        idles(4);
        assertThat(side.beside().rooms().get(FloorPlan.Room.KITCHEN).is()).isEqualTo(Presence.Is.SOMEONE);
        assertThat(side.beside().rooms().get(FloorPlan.Room.KITCHEN).seen()).isFalse();
        int before = lines().size();

        for (Map<Integer, ReflexTest.FakeSensor> feed : List.of(driving, other)) {
            feed.values().forEach(r -> r.watchers.clear());
        }
        timer.shutdownNow();
        timer = new ReflexTest.HandTimer(clock);
        app(true);
        idles(1);
        assertThat(side.beside().rooms().get(FloorPlan.Room.KITCHEN).is()).isEqualTo(Presence.Is.SOMEONE);
        List<JsonNode> after = lines();
        assertThat(after.size()).isGreaterThan(before);
        assertThat(after.get(before).path("began").asBoolean()).as("the file says where a new start begins").isTrue();
        assertThat(after.get(before).path("drives").asString()).isEqualTo("values");
        assertThat(kitchen(after.getLast(), "readings")).isEqualTo('s');

        // With no recordings to go on from, nobody is seen and nothing says anyone came: that is what they are for.
        for (Map<Integer, ReflexTest.FakeSensor> feed : List.of(driving, other)) {
            feed.values().forEach(r -> r.watchers.clear());
        }
        timer.shutdownNow();
        timer = new ReflexTest.HandTimer(clock);
        app(false);
        idles(1);
        assertThat(side.beside().rooms().get(FloorPlan.Room.KITCHEN).is()).isNotEqualTo(Presence.Is.SOMEONE);
    }
}
