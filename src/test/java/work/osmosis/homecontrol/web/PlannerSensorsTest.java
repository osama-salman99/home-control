package work.osmosis.homecontrol.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.home.ExampleHome;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.reflex.FloorPlan.Room;
import work.osmosis.homecontrol.reflex.People;
import work.osmosis.homecontrol.sensor.Reading;

/** What a 3D planner of the home reads of its sensors, in the made-up home with three pretend sensors that are recorded. */
@SpringBootTest(properties = {
        "management.server.port=0",
        "home.gateway=demo",
        "home.alerts.ntfy-url=",
        "home.energy.file=",
        "home.left-on.file=",
        "home.reflex.file=",
        "home.scenes.used-file=",
        "home.sensor.walks-dir=",
        "home.sensor.self-check-file=",
        "home.sensor.reminder-file=",
        "home.sensor.placement-file=",
        "home.lights.history-file=",
        "home.lights.timings-file=",
        "home.sensor.feedback-file=build/planner-sensors-test-feedback.jsonl"
})
@AutoConfigureMockMvc
class PlannerSensorsTest {

    private static final String PLANNER = "https://home.example.test";
    private static final Cookie SIGNED_IN = FakeLogin.owner();
    private static final long DAY = 86_400_000;

    @TempDir
    static Path dir;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) throws IOException {
        Files.writeString(dir.resolve("rooms.json"), "{\"1\": \"LIVING_ROOM\", \"2\": \"BEDROOM\"}");
        registry.add("home.sensor.rooms-file", () -> dir.resolve("rooms.json").toString());
        registry.add("home.sensor.record-dir", () -> dir.resolve("sensor").toString());
        registry.add("osmosis.auth.lookup-url", FakeLogin.shared()::url);
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper json;
    @Autowired
    Placements placements;

    /** A sensor that sees one person at a spot on the floor. */
    private static Reading seeing(Placement from, double x, double z, boolean online) {
        double[] at = from.sees(x, z);
        return new Reading(online, Instant.EPOCH,
                new Reading.Tracker(true, true, false, List.of(new Reading.Target(1, at[0], at[1], 0.4, 0.36))),
                new Reading.Range(true, true, false, 2.0, null, 70, 5, 0.75, List.of(1, 70), List.of(2, 5)),
                new Reading.Air(null, null, null, null));
    }

    @Test
    void someoneTwoSensorsSeeIsOneFigureAndASensorThatIsOffHasNoRange() {
        Placement one = new Placement(1, 2.5, 1.5, 10), two = new Placement(5, 5, 2, 200, 3);
        Map<Integer, Reading> readings = Map.of(1, seeing(one, 3, 3, true), 2, seeing(two, 3.2, 3.2, true), 3, seeing(one, 7, 2, false));
        Map<Integer, Placement> places = Map.of(1, one, 2, two);
        PlannerSensors.Moment m = PlannerSensors.moment(1234, People.seen(readings, places), List.of(1, 2, 3),
                Map.of(1, Room.LIVING_ROOM, 2, Room.BEDROOM), readings, places);
        assertThat(json.readTree(json.writeValueAsString(m))).isEqualTo(json.readTree("""
                {"at": 1234,
                 "people": [{"x": 3.1, "z": 3.1, "room": "LIVING_ROOM", "sensors": [1, 2], "posture": "STANDING"}],
                 "sensors": [
                  {"number": 1, "room": "LIVING_ROOM", "online": true,
                   "place": {"x": 1.0, "z": 2.5, "height": 1.5, "facing": 10.0, "lean": 0.0, "offset": 0.0, "bearing": 1.0},
                   "range": {"gate": 0.75, "moveGates": [1, 70], "stillGates": [2, 5]}},
                  {"number": 2, "room": "BEDROOM", "online": true,
                   "place": {"x": 5.0, "z": 5.0, "height": 2.0, "facing": 200.0, "lean": 3.0, "offset": 0.0, "bearing": 1.0},
                   "range": {"gate": 0.75, "moveGates": [1, 70], "stillGates": [2, 5]}},
                  {"number": 3, "room": null, "online": false, "place": null, "range": null}]}
                """));
    }

    private JsonNode frames(long at, int seconds) throws Exception {
        return json.readTree(mvc.perform(get("/api/planner/sensors/frames?at=" + at + "&seconds=" + seconds).cookie(SIGNED_IN))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    @Test
    void framesAreFiveASecondAndASensorWithNothingRecordedIsOff() throws Exception {
        long at = System.currentTimeMillis() - DAY;
        JsonNode frames = frames(at, 2);
        assertThat(frames.size()).isEqualTo(11);
        for (int i = 0; i < frames.size(); i++) {
            assertThat(frames.get(i).path("at").longValue()).isEqualTo(at + i * 200L);
            assertThat(frames.get(i).path("people").size()).isZero();
            assertThat(frames.get(i).path("sensors").size()).isEqualTo(3);
            for (JsonNode s : frames.get(i).path("sensors")) {
                assertThat(s.path("online").booleanValue()).isFalse();
                assertThat(s.get("range").isNull()).isTrue();
            }
        }
        assertThat(frames(at, 0).size()).isEqualTo(1);
    }

    @Test
    void aPastMomentHasEverySensorsGatesFromItsOwnRecording() throws Exception {
        long until = System.currentTimeMillis() + 15_000;
        JsonNode sensors;
        do {
            Thread.sleep(200);
            sensors = frames(System.currentTimeMillis() - 500, 0).get(0).path("sensors");
        } while (!(sensors.get(0).path("online").booleanValue() && sensors.get(1).path("online").booleanValue()
                && sensors.get(2).path("online").booleanValue()) && System.currentTimeMillis() < until);
        for (JsonNode s : sensors) {
            assertThat(s.path("online").booleanValue()).as("sensor %s", s.path("number")).isTrue();
            assertThat(s.path("range").path("moveGates").size()).isPositive();
            assertThat(s.path("range").path("stillGates").size()).isEqualTo(s.path("range").path("moveGates").size());
        }
        // Only the first pretend sensor's range radar reports its gates.
        assertThat(sensors.get(0).path("range").path("stillGates").get(2).intValue()).isEqualTo(88);
    }

    @Test
    void theLivingRoomsSensorIsWhereItHungThen() throws Exception {
        Placement was = placements.current(), now = new Placement(was.x(), was.z(), was.height(), 100, 2, 0.2, 0.8);
        Placement second = new Placement(5, 5, 2, 200);
        ExampleHome.hanging(Map.of(2, second));
        placements.walked(System.currentTimeMillis(), now, 8, 0.1, Map.of(2, second));
        JsonNode then = frames(System.currentTimeMillis() - DAY, 0).get(0).path("sensors");
        assertThat(json.treeToValue(then.get(0).path("place"), Placement.class)).isEqualTo(was);
        assertThat(json.treeToValue(then.get(1).path("place"), Placement.class)).isEqualTo(second);
        assertThat(then.get(2).get("place").isNull()).isTrue();
        assertThat(json.treeToValue(frames(System.currentTimeMillis(), 0).get(0).path("sensors").get(0).path("place"), Placement.class))
                .isEqualTo(now);
    }

    @Test
    void whatCannotBeAskedForIsRefused() throws Exception {
        long now = System.currentTimeMillis();
        for (String wrong : List.of("at=" + now + "&seconds=31", "at=" + now + "&seconds=-1", "seconds=1", "at=yesterday", "at=0",
                "at=" + Long.MIN_VALUE, "at=" + Long.MAX_VALUE, "at=" + (now + DAY))) {
            assertThat(mvc.perform(get("/api/planner/sensors/frames?" + wrong).cookie(SIGNED_IN)).andReturn().getResponse().getStatus())
                    .as(wrong).isEqualTo(400);
        }
        assertThat(frames(now - DAY, 30).size()).isEqualTo(151);
    }

    @Test
    void onlyTheSharedSiteMayReadThemAndOnlySignedIn() throws Exception {
        for (String path : List.of("/api/planner/sensors/history", "/api/planner/sensors/live",
                "/api/planner/sensors/frames?at=" + (System.currentTimeMillis() - DAY))) {
            MvcResult r = mvc.perform(get(path).cookie(SIGNED_IN).header("Origin", PLANNER))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Access-Control-Allow-Origin", PLANNER))
                    .andExpect(header().string("Access-Control-Allow-Credentials", "true")).andReturn();
            if (r.getRequest().isAsyncStarted()) {
                r.getRequest().getAsyncContext().complete();
            }
            mvc.perform(get(path).cookie(SIGNED_IN).header("Origin", "https://evil.example")).andExpect(status().isForbidden());
            mvc.perform(get(path).header("Origin", PLANNER)).andExpect(status().is3xxRedirection()).andExpect(content().string(""));
            // The browser's preflight carries no cookie and must not be sent to the login.
            mvc.perform(options(path).header("Origin", PLANNER).header("Access-Control-Request-Method", "GET"))
                    .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", PLANNER));
        }
    }

    @Test
    void theStreamSendsTheMomentOnConnectingThenChangesAtMostFiveTimesASecond() throws Exception {
        MvcResult r = mvc.perform(get("/api/planner/sensors/live").cookie(SIGNED_IN)).andExpect(request().asyncStarted()).andReturn();
        String first = r.getResponse().getContentAsString();
        assertThat(first).startsWith("event:home\n");
        JsonNode m = json.readTree(first.lines().filter(l -> l.startsWith("data:")).findFirst().orElseThrow().substring(5));
        assertThat(m.propertyNames()).containsExactlyInAnyOrder("at", "people", "sensors");
        assertThat(m.path("sensors").size()).isEqualTo(3);
        Thread.sleep(2000);
        List<String> sent = r.getResponse().getContentAsString().lines().filter(l -> l.startsWith("data:"))
                .map(l -> l.substring(l.indexOf("\"people\""))).toList();
        r.getRequest().getAsyncContext().complete();
        // Ten in two seconds, with the first and some room for a busy build machine's clock.
        assertThat(sent.size()).isBetween(2, 14);
        for (int i = 1; i < sent.size(); i++) {
            assertThat(sent.get(i)).as("an event that repeats the one before").isNotEqualTo(sent.get(i - 1));
        }
    }

    /** The page's own stream, from the same sensors: after what each sensor sees, who is at home by all of them together. */
    @Test
    void thePagesStreamSaysWhoIsAtHomeAfterWhatEachSensorSees() throws Exception {
        MvcResult r = mvc.perform(get("/api/sensors/live").cookie(SIGNED_IN)).andExpect(request().asyncStarted()).andReturn();
        long until = System.currentTimeMillis() + 15_000;
        JsonNode people;
        do {
            Thread.sleep(200);
            List<String> lines = r.getResponse().getContentAsString().lines().toList();
            assertThat(lines.getFirst()).isEqualTo("event:seen");
            assertThat(lines).contains("event:people");
            people = json.readTree(lines.get(lines.lastIndexOf("event:people") + 1).substring(5));
        } while (people.isEmpty() && System.currentTimeMillis() < until);
        r.getRequest().getAsyncContext().complete();
        assertThat(people.isArray()).isTrue();
        assertThat(people).isNotEmpty();
        for (JsonNode p : people) {
            assertThat(p.propertyNames()).containsExactlyInAnyOrder("id", "x", "z", "room", "held", "sensors", "posture");
            assertThat(p.path("id").intValue()).isPositive();
            assertThat(p.path("sensors")).isNotEmpty();
        }
    }

    /** A past moment of the whole home, as the page's timeline reads it: what each sensor saw, and who was there. */
    @Test
    void aPastMomentOfTheHomeSaysWhoWasThereBesideWhatEachSensorSaw() throws Exception {
        long until = System.currentTimeMillis() + 15_000;
        JsonNode frames;
        do {
            Thread.sleep(200);
            frames = json.readTree(mvc.perform(get("/api/sensors/history/frames?at=" + (System.currentTimeMillis() - 1500) + "&seconds=1")
                    .cookie(SIGNED_IN)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        } while ((frames.isEmpty() || frames.get(0).path("people").isEmpty()) && System.currentTimeMillis() < until);
        assertThat(frames).isNotEmpty();
        for (JsonNode f : frames) {
            assertThat(f.propertyNames()).containsExactlyInAnyOrder("at", "sensors", "people");
            assertThat(f.path("sensors")).isNotEmpty();
        }
        JsonNode who = frames.get(0).path("people");
        assertThat(who).isNotEmpty();
        assertThat(who.get(0).propertyNames()).containsExactlyInAnyOrder("id", "x", "z", "room", "held", "sensors", "posture");
        assertThat(json.readTree(mvc.perform(get("/api/sensors/history/frames?at=" + (System.currentTimeMillis() - 30 * DAY)).cookie(SIGNED_IN))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).findValues("people"))
                .as("nobody is made up where nothing was recorded").allMatch(JsonNode::isEmpty);
    }
}
