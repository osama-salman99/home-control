package work.osmosis.homecontrol.sensor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.lights.Change;
import work.osmosis.homecontrol.lights.House;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.LightGateway;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Link;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.reflex.FloorPlan;
import work.osmosis.homecontrol.reflex.Presence;
import work.osmosis.homecontrol.reflex.Reflex;

class FeedbackTest {

    /** The living room with one bulb on and one off. */
    static class FakeLights implements LightGateway {
        @Override
        public House house() {
            return new House(Link.CONNECTED, Instant.EPOCH,
                    List.of(new Room("Living room", List.of("Living room 1", "Living room 2"))),
                    List.of(light("Living room 1", true), light("Living room 2", false)));
        }

        static Light light(String name, boolean on) {
            return new Light(name, "", "", true, true, true, 153, 556, on, 100, 370, "color_temp", "#ffffff", null, null, true);
        }

        @Override
        public void send(String name, Change change) {
        }

        @Override
        public void listen(Runnable onChange) {
        }
    }

    static class FakeSensor implements SensorGateway {
        final LivingSensor sensor = new LivingSensor();
        /** The bedroom's, number 2. */
        final LivingSensor second = new LivingSensor();

        @Override
        public List<Integer> more() {
            return List.of(2);
        }

        @Override
        public Reading more(int number) {
            return second.reading();
        }

        @Override
        public Reading sensor() {
            return sensor.reading();
        }

        @Override
        public void watch(Runnable onReading) {
        }
    }

    final ObjectMapper json = new ObjectMapper();
    final FakeLights bulbs = new FakeLights();
    final FakeSensor radar = new FakeSensor();
    final Sensors sensors = new Sensors(radar);
    final Presence presence = new Presence(sensors, new Placements(json, ""));
    final Reflex reflex = new Reflex(presence, new Lights(bulbs, 30, 10), json, "");
    final History history = new History("", 7);

    @Test
    void anAnswerToThePhonesQuestionIsMarkedWithWhenItAsked(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("feedback.jsonl");
        work.osmosis.homecontrol.notify.WhereAsk asks = org.mockito.Mockito.mock(work.osmosis.homecontrol.notify.WhereAsk.class);
        Instant q = Instant.parse("2026-11-05T09:00:00Z");
        org.mockito.Mockito.when(asks.answered()).thenReturn(q, (Instant) null);
        Feedback feedback = new Feedback(sensors, presence, reflex, bulbs, history, json, file.toString(), asks,
                () -> Map.of("sensors", List.of(Map.of("number", 2, "room", "KITCHEN", "present", true))), at -> Map.of());

        feedback.note(new Feedback.Request(FloorPlan.Room.KITCHEN));
        feedback.note(new Feedback.Request(FloorPlan.Room.LIVING_ROOM));

        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertThat(Instant.parse(json.readTree(lines.get(0)).path("asked").asString())).isEqualTo(q);
        assertThat(json.readTree(lines.get(1)).has("asked")).as("given without being asked").isFalse();
        // What the home's other sensors made of the moment goes in the line too.
        assertThat(json.readTree(lines.get(0)).path("home").path("sensors").get(0).path("room").asString()).isEqualTo("KITCHEN");
    }

    @Test
    void aMarkIsKeptWithTheLiveReadingAndGivenBack(@TempDir Path dir) throws Exception {
        radar.sensor.accept("binary_sensor/ld2450_presence/state", "ON".getBytes(StandardCharsets.UTF_8));
        Path file = dir.resolve("feedback.jsonl");
        Feedback feedback = new Feedback(sensors, presence, reflex, bulbs, history, json, file.toString());

        Feedback.Mark mark = feedback.spot(new Feedback.Spot(2.0, 3.0, null));

        JsonNode line = json.readTree(Files.readAllLines(file, StandardCharsets.UTF_8).get(0));
        assertThat(line.path("said").asString()).isEqualTo("spot");
        assertThat(line.path("spot").path("x").asDouble()).isEqualTo(2.0);
        assertThat(line.path("spot").path("z").asDouble()).isEqualTo(3.0);
        assertThat(Instant.parse(line.path("at").asString()).toEpochMilli()).isEqualTo(mark.at());
        assertThat(line.path("sensor").path("tracker").path("presence").asBoolean()).isTrue();
    }

    @Test
    void aMarkForAnEarlierMomentTakesTheRecordingNotTheLiveReading(@TempDir Path dir) throws Exception {
        radar.sensor.accept("binary_sensor/ld2450_presence/state", "ON".getBytes(StandardCharsets.UTF_8));
        Path file = dir.resolve("feedback.jsonl");
        Feedback feedback = new Feedback(sensors, presence, reflex, bulbs, history, json, file.toString());
        long earlier = System.currentTimeMillis() - 600_000;

        Feedback.Mark mark = feedback.spot(new Feedback.Spot(1.0, 1.0, earlier));

        assertThat(mark.at()).isEqualTo(earlier);
        JsonNode line = json.readTree(Files.readAllLines(file, StandardCharsets.UTF_8).get(0));
        assertThat(Instant.parse(line.path("at").asString()).toEpochMilli()).isEqualTo(earlier);
        // Nothing is recorded here, so the moment's reading is unknown rather than borrowed from now.
        assertThat(line.path("sensor").isNull()).isTrue();
        assertThat(line.has("noted")).isTrue();
    }

    /** As the app puts it together, with the bedroom's sensor seeing someone 2 m ahead of it, live or in its recording. */
    private JsonNode homeOfAMark(Path dir, Long at) throws Exception {
        Path placed = dir.resolve("placement.json"), rooms = dir.resolve("rooms.json"), file = dir.resolve("feedback.jsonl");
        Files.writeString(placed, "{\"placement\":{\"x\":1,\"z\":2.5,\"height\":1,\"facing\":0},\"since\":0,"
                + "\"others\":{\"2\":{\"x\":7,\"z\":1,\"height\":1,\"facing\":90}}}");
        Files.writeString(rooms, "{\"1\":\"LIVING_ROOM\",\"2\":\"BEDROOM\"}");
        String recorded = dir.resolve("sensor").toString();
        MoreSensors more = new MoreSensors(radar, sensors, history, rooms.toString(), "", 1, 7, work.osmosis.homecontrol.handover.Standby.alone());
        Placements placements = new Placements(json, placed.toString());
        Recordings recordings = new Recordings(radar, history, recorded, 7);
        Feedback feedback = new Feedback(sensors, presence, reflex, bulbs, history, json, file.toString(), null, more, new HomePresence(more),
                new work.osmosis.homecontrol.reflex.People(more, placements), recordings,
                new work.osmosis.homecontrol.reflex.PastPeople(recordings, more, placements));
        feedback.spot(new Feedback.Spot(7.0, 3.0, at));
        return json.readTree(Files.readAllLines(file, StandardCharsets.UTF_8).get(0)).path("home");
    }

    private static void someoneAhead(LivingSensor s) {
        LivingSensorTest.say(s, "status", "online");
        LivingSensorTest.say(s, "sensor/ld2450_target-1_x/state", "0");
        LivingSensorTest.say(s, "sensor/ld2450_target-1_y/state", "2000");
        LivingSensorTest.say(s, "binary_sensor/ld2450_presence/state", "ON");
    }

    private static void seesSomeoneInTheBedroom(JsonNode home) {
        JsonNode bedroom = home.path("sensors").valueStream().filter(s -> s.path("number").asInt() == 2).findFirst().orElseThrow();
        assertThat(bedroom.path("room").asString()).isEqualTo("BEDROOM");
        assertThat(bedroom.path("online").asBoolean()).isTrue();
        assertThat(bedroom.path("present").asBoolean()).isTrue();
        assertThat(home.path("seen").valueStream().map(s -> s.path("number").asInt()).toList()).containsExactly(1, 2);
        assertThat(home.path("seen").get(1).path("seen").path("people").get(0).path("y").asDouble()).isEqualTo(2.0);
        assertThat(home.path("people").size()).isEqualTo(1);
        assertThat(home.path("people").get(0).path("room").asString()).isEqualTo("BEDROOM");
        assertThat(home.path("people").get(0).path("z").asDouble()).isEqualTo(3.0);
        assertThat(home.path("people").get(0).path("sensors").get(0).asInt()).isEqualTo(2);
    }

    @Test
    void aMarkSaysWhatEverySensorSees(@TempDir Path dir) throws Exception {
        someoneAhead(radar.second);
        seesSomeoneInTheBedroom(homeOfAMark(dir, null));
    }

    @Test
    void aMarkForAnEarlierMomentSaysWhatEverySensorSawThen(@TempDir Path dir) throws Exception {
        LivingSensor then = new LivingSensor();
        someoneAhead(then);
        long at = System.currentTimeMillis() - 600_000;
        Path day = dir.resolve("sensor-2").resolve(Instant.ofEpochMilli(at).toString().substring(0, 10));
        Files.createDirectories(day);
        new SensorLog.Writer(Files.newOutputStream(day.resolve(at + ".rec")), at, SensorLog.flatten(then.reading())).close();
        // Now the bedroom is empty: what is kept is what was seen then.
        LivingSensorTest.say(radar.second, "status", "online");
        seesSomeoneInTheBedroom(homeOfAMark(dir, at));
    }

    /** Twenty minutes after the tracker lost them, only what went before tells that someone lies there. */
    @Test
    void whoWasAsleepAtAnEarlierMomentIsKnownFromWhatWentBefore(@TempDir Path dir) throws Exception {
        long end = System.currentTimeMillis() - 60_000;
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(end - 1_200_000);
        LivingSensor then = new LivingSensor(() -> Instant.ofEpochMilli(clock.get()));
        Recorder recorder = new Recorder(then::reading, dir.resolve("sensor-2"), java.time.Duration.ofDays(7), () -> Instant.ofEpochMilli(clock.get()));
        someoneAhead(then);
        for (int i = 0; clock.get() < end; i++) {
            LivingSensorTest.say(then, "sensor/ld2450_target-1_y/state", i < 60 ? i % 2 == 0 ? "2000" : "2020" : "unknown");
            LivingSensorTest.say(then, "sensor/ld2412_g02_still_energy/state", i % 2 == 0 ? "60" : "61");
            recorder.capture();
            clock.addAndGet(500);
        }
        recorder.stop();
        Files.writeString(dir.resolve("placement.json"), "{\"placement\":{\"x\":1,\"z\":2.5,\"height\":1,\"facing\":0},\"since\":0,"
                + "\"others\":{\"2\":{\"x\":7,\"z\":1,\"height\":1,\"facing\":90}}}");
        MoreSensors more = new MoreSensors(radar, sensors, history, "", "", 1, 7, work.osmosis.homecontrol.handover.Standby.alone());
        work.osmosis.homecontrol.reflex.PastPeople past = new work.osmosis.homecontrol.reflex.PastPeople(
                new Recordings(radar, history, dir.resolve("sensor").toString(), 7), more, new Placements(json, dir.resolve("placement.json").toString()));
        assertThat(past.at(end - 1000)).singleElement().satisfies(p -> {
            assertThat(p.held()).isTrue();
            assertThat(p.room()).isEqualTo(FloorPlan.Room.BEDROOM);
            assertThat(p.posture()).isEqualTo(work.osmosis.homecontrol.reflex.People.Posture.LYING);
        });
        assertThat(past.frames(end - 1000, 0)).hasSize(1);
        assertThat(past.frames(end - 3000, 2)).hasSize(11).allSatisfy(m -> assertThat(m.people()).hasSize(1));
    }

    @Test
    void aMarkKeepsWhereThePlannerShowedTheSensorsPeople(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("feedback.jsonl");
        Feedback feedback = new Feedback(sensors, presence, reflex, bulbs, history, json, file.toString());
        feedback.spot(new Feedback.Spot(3.5, 4.0, null, List.of(new Feedback.Seen(1, -0.5, 3.0, 3.6, 3.8, 2)),
                new Feedback.Drawn(2.5, 0.5, 0.8, 80.0)));
        JsonNode line = json.readTree(Files.readAllLines(file, StandardCharsets.UTF_8).get(0));
        assertThat(line.path("spot").path("x").asDouble()).isEqualTo(3.5);
        assertThat(line.path("shown").get(0).path("n").asInt()).isEqualTo(1);
        assertThat(line.path("shown").get(0).path("sensorX").asDouble()).isEqualTo(-0.5);
        assertThat(line.path("shown").get(0).path("x").asDouble()).isEqualTo(3.6);
        assertThat(line.path("shown").get(0).path("z").asDouble()).isEqualTo(3.8);
        assertThat(line.path("drawnFrom").path("facing").asDouble()).isEqualTo(80.0);

        // Nobody placed is kept as nobody, not left out.
        feedback.spot(new Feedback.Spot(3.0, 4.0, null, List.of(), null));
        JsonNode empty = json.readTree(Files.readAllLines(file, StandardCharsets.UTF_8).get(1));
        assertThat(empty.path("shown").isArray()).isTrue();
        assertThat(empty.path("shown").size()).isZero();
        assertThat(empty.has("drawnFrom")).isFalse();

        assertThatThrownBy(() -> feedback.spot(new Feedback.Spot(3.0, 4.0, null,
                List.of(new Feedback.Seen(1, Double.NaN, 1.0, 1.0, 1.0, null)), null))).isInstanceOf(Feedback.Refused.class);
        Feedback.Seen one = new Feedback.Seen(1, 0.0, 1.0, 1.0, 1.0, null);
        assertThatThrownBy(() -> feedback.spot(new Feedback.Spot(3.0, 4.0, null, java.util.Collections.nCopies(16, one), null)))
                .isInstanceOf(Feedback.Refused.class);
    }

    @Test
    void aMarkOutsideTheFlatOrTheKeptWeekIsRefused(@TempDir Path dir) {
        Feedback feedback = new Feedback(sensors, presence, reflex, bulbs, history, json, dir.resolve("f.jsonl").toString());
        assertThatThrownBy(() -> feedback.spot(new Feedback.Spot(11.0, 1.0, null))).isInstanceOf(Feedback.Refused.class)
                .hasMessageContaining("outside the flat");
        assertThatThrownBy(() -> feedback.spot(new Feedback.Spot(1.0, null, null))).isInstanceOf(Feedback.Refused.class);
        long future = System.currentTimeMillis() + 60_000, longAgo = System.currentTimeMillis() - 9L * 86_400_000;
        assertThatThrownBy(() -> feedback.spot(new Feedback.Spot(1.0, 1.0, future))).isInstanceOf(Feedback.Refused.class)
                .hasMessageContaining("outside the week");
        assertThatThrownBy(() -> feedback.spot(new Feedback.Spot(1.0, 1.0, longAgo))).isInstanceOf(Feedback.Refused.class);
        assertThat(dir.resolve("f.jsonl")).doesNotExist();
    }

    @Test
    void eachTapAddsOneLineWithWhatTheSensorSaw(@TempDir Path dir) throws Exception {
        radar.sensor.accept("binary_sensor/ld2450_presence/state", "ON".getBytes(StandardCharsets.UTF_8));
        Path file = dir.resolve("data/feedback.jsonl");
        Feedback feedback = new Feedback(sensors, presence, reflex, bulbs, history, json, file.toString());

        Feedback.Note here = feedback.note(new Feedback.Request(FloorPlan.Room.LIVING_ROOM));
        assertThat(reflex.state().rooms().get("Living room").present()).as("the word is taken as read").isTrue();
        Feedback.Note away = feedback.note(new Feedback.Request(FloorPlan.Room.NONE));
        assertThat(reflex.state().rooms().get("Living room").present()).isFalse();

        assertThat(here.said()).isEqualTo("living room");
        assertThat(away.said()).isEqualTo("not in any");
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertThat(lines).hasSize(2);
        JsonNode first = json.readTree(lines.get(0));
        assertThat(first.path("said").asString()).isEqualTo("living room");
        assertThat(first.path("at").asString()).isEqualTo(here.at().toString());
        assertThat(first.path("summary").path("present").asBoolean()).isTrue();
        assertThat(first.path("sensor").path("tracker").path("presence").asBoolean()).isTrue();
        assertThat(first.path("areas").isArray()).isTrue();
        assertThat(first.path("placement").path("facing").isNumber()).isTrue();
        assertThat(first.path("reflex").path("follow").asBoolean()).isTrue();
        assertThat(first.path("reflex").path("rooms").path("Living room").path("present").asBoolean())
                .as("what the rule thought before the word").isFalse();
        assertThat(first.path("lights").path("Living room").path("on").asBoolean()).isTrue();
        assertThat(first.path("lights").path("Living room").path("lit").asInt()).isEqualTo(1);
        assertThat(first.path("lights").path("Living room").path("of").asInt()).isEqualTo(2);
        assertThat(json.readTree(lines.get(1)).path("said").asString()).isEqualTo("not in any");
    }

    @Test
    void aTapBeforeTheSensorHasSpokenIsStillKept(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("feedback.jsonl");
        new Feedback(sensors, presence, reflex, bulbs, history, json, file.toString()).note(new Feedback.Request(FloorPlan.Room.NONE));
        JsonNode line = json.readTree(Files.readAllLines(file, StandardCharsets.UTF_8).get(0));
        assertThat(line.path("summary").isNull()).isTrue();
        assertThat(line.path("sensor").isNull()).isTrue();
    }

    @Test
    void anEmptyTapIsRefused(@TempDir Path dir) {
        Feedback feedback = new Feedback(sensors, presence, reflex, bulbs, history, json, dir.resolve("f.jsonl").toString());
        assertThatThrownBy(() -> feedback.note(new Feedback.Request(null))).isInstanceOf(Feedback.Refused.class);
    }

    @Test
    void aFloodOfTapsIsRefused(@TempDir Path dir) {
        Feedback feedback = new Feedback(sensors, presence, reflex, bulbs, history, json, dir.resolve("f.jsonl").toString());
        for (int i = 0; i < Feedback.BURST; i++) {
            feedback.note(new Feedback.Request(FloorPlan.Room.KITCHEN));
        }
        assertThatThrownBy(() -> feedback.note(new Feedback.Request(FloorPlan.Room.KITCHEN))).isInstanceOf(Feedback.Refused.class)
                .hasMessageContaining("a lot of notes");
    }
}
