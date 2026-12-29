package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.lights.Change;
import work.osmosis.homecontrol.lights.House;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.LightGateway;
import work.osmosis.homecontrol.lights.LightLog;
import work.osmosis.homecontrol.lights.Scenes;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Link;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.SensorGateway;
import work.osmosis.homecontrol.sensor.Sensors;

class ReflexTest {

    /** A house with the living room's two bulbs, remembering what it was told. */
    static class FakeLights implements LightGateway {
        boolean on;
        /** Instead of {@link #on}: each room is lit as it was last switched, and off until it is. */
        boolean tracks;
        final java.util.Map<String, Boolean> switched = new java.util.HashMap<>();
        /** The hub out of reach. */
        boolean away;
        /** The brightness and the warmth every bulb says it is at. */
        int level = 100, warmth = 370;
        /** Just after a start: the bulbs are known, but have not said yet whether they are on. */
        boolean unheard;
        final List<String> sent = new ArrayList<>();
        final List<Change> changes = new ArrayList<>();
        /** What each room was left ready for, as "room brightness warmth". */
        final List<String> readied = new ArrayList<>();

        @Override
        public boolean ready(String room, int brightness, int warmth) {
            readied.add(room + " " + brightness + " " + warmth);
            return true;
        }

        @Override
        public House house() {
            Light a = light("Living room 1"), b = light("Living room 2"), c = light("Kitchen 1");
            return new House(away ? Link.UNREACHABLE : Link.CONNECTED, Instant.EPOCH,
                    List.of(new Room("Living room", List.of("Living room 1", "Living room 2")),
                            new Room("Kitchen", List.of("Kitchen 1"))), List.of(a, b, c));
        }

        Light light(String name) {
            Boolean lit = unheard ? null : tracks ? switched.getOrDefault(name.substring(0, name.length() - 2), false) : on;
            return new Light(name, "", "", true, true, true, 153, 556, lit, level, warmth, "color_temp", "#ffffff", null, null, true);
        }

        @Override
        public void send(String name, Change change) {
            sent.add(name);
            changes.add(change);
            if (change.on() != null) {
                switched.put(name, change.on());
            }
        }

        @Override
        public void listen(Runnable onChange) {
        }
    }

    /** The real sensor parser, fed by the test the way the hub would. */
    static class FakeSensor implements SensorGateway {
        final LivingSensor sensor = new LivingSensor();
        final List<Runnable> watchers = new ArrayList<>();
        /** The test's own clock, which its readings are stamped by; the real one where there is none. */
        final java.util.function.Supplier<Instant> clock;
        Instant said, stamp;

        FakeSensor() {
            this(null);
        }

        FakeSensor(java.util.function.Supplier<Instant> clock) {
            this.clock = clock;
        }

        @Override
        public Reading sensor() {
            Reading r = sensor.reading();
            if (clock == null || r == null || r.heardAt() == null) {
                return r;
            }
            if (!r.heardAt().equals(said)) {
                said = r.heardAt();
                stamp = clock.get();
            }
            return new Reading(r.online(), stamp, r.tracker(), r.range(), r.air());
        }

        @Override
        public void watch(Runnable onReading) {
            watchers.add(onReading);
        }

        void sees(boolean someone) {
            sensor.accept("binary_sensor/ld2450_presence/state", (someone ? "ON" : "OFF").getBytes(StandardCharsets.UTF_8));
            watchers.forEach(Runnable::run);
        }

        /** The tracker sees someone at this spot (its own millimetres, x counted the way it counts it). */
        void at(int x, int y) {
            at(1, x, y);
        }

        /** The tracker's slot {@code slot} (1-3) holds someone at this spot. */
        void at(int slot, int x, int y) {
            say("sensor/ld2450_target-" + slot + "_x/state", x);
            say("sensor/ld2450_target-" + slot + "_y/state", y);
            sensor.accept("binary_sensor/ld2450_presence/state", "ON".getBytes(StandardCharsets.UTF_8));
            watchers.forEach(Runnable::run);
        }

        /** The tracker's slot {@code slot} is free again. */
        void lost(int slot) {
            say("sensor/ld2450_target-" + slot + "_x/state", 0);
            say("sensor/ld2450_target-" + slot + "_y/state", 0);
            watchers.forEach(Runnable::run);
        }

        /** The tracker loses everyone, as it does when people stop moving or leave. */
        void lost() {
            say("sensor/ld2450_target-1_x/state", 0);
            say("sensor/ld2450_target-1_y/state", 0);
            sees(false);
        }

        /** Whether the range radar reports someone. */
        void range(boolean someone) {
            sensor.accept("binary_sensor/ld2412_presence/state", (someone ? "ON" : "OFF").getBytes(StandardCharsets.UTF_8));
            watchers.forEach(Runnable::run);
        }

        /** The range radar's still energy at one gate. */
        void still(int gate, int energy) {
            say(String.format("sensor/ld2412_g%02d_still_energy/state", gate), energy);
            watchers.forEach(Runnable::run);
        }

        void say(String topic, int value) {
            sensor.accept(topic, String.valueOf(value).getBytes(StandardCharsets.UTF_8));
        }

        void offline() {
            sensor.offline();
            watchers.forEach(Runnable::run);
        }
    }

    /** A timer the test fires by hand, so the off waits take no real time: the clock moves on to when each was due. */
    static class HandTimer extends ScheduledThreadPoolExecutor {
        record Ticket(Runnable command, ScheduledFuture<?> future, Instant due) {
        }

        final List<Ticket> tickets = new ArrayList<>();
        /** The delay of the wait scheduled last. */
        long seconds;

        final HandClock clock;

        HandTimer(HandClock clock) {
            super(1);
            this.clock = clock;
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            seconds = unit.toSeconds(delay);
            ScheduledFuture<?> future = super.schedule(() -> { }, 1, TimeUnit.DAYS);
            tickets.add(new Ticket(command, future, clock.now.plusMillis(unit.toMillis(delay))));
            return future;
        }

        List<Runnable> live() {
            return tickets.stream().filter(t -> !t.future().isCancelled()).map(Ticket::command).toList();
        }

        boolean pending() {
            return !live().isEmpty();
        }

        /** Runs the waits that have run out by the clock, and leaves the others waiting. */
        void fireDue() {
            List<Ticket> due = tickets.stream().filter(t -> !t.future().isCancelled() && !t.due().isAfter(clock.now)).toList();
            tickets.removeAll(due);
            due.forEach(t -> t.command().run());
        }

        /** Runs every wait still live, in the order they were scheduled. */
        void fire() {
            List<Ticket> due = tickets.stream().filter(t -> !t.future().isCancelled()).toList();
            assertThat(due).as("an off timer is waiting").isNotEmpty();
            tickets.clear();
            for (Ticket t : due) {
                clock.now = clock.now.isBefore(t.due()) ? t.due() : clock.now;
                t.command().run();
            }
        }
    }

    /** A clock the test moves by hand. */
    static class HandClock extends Clock {
        Instant now = Instant.parse("2026-10-26T21:40:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void pass(int seconds) {
            now = now.plusSeconds(seconds);
        }
    }

    /** The sensor near the window wall, 0.8 m up, looking along the room. */
    static final Placement PLACED = new Placement(2.5, 0.5, 0.8, 80);

    // Spots on the floor plan, in metres from the side wall and from the window wall: a seat in the living room, the
    // living room's end the kitchen shares, in the kitchen well past the bedroom's end line where it begins, in the
    // bedroom, and in the bedroom doorway.
    static final double[] SEAT = {1.5, 2.0}, SHARED_END = {3.0, 5.5}, KITCHEN = {1.5, 8.0}, BEDROOM = {8.0, 2.5},
            DOORWAY = {5.5, 2.5};
    // 0.2 m on the living-room side of the bedroom wall (where the radar can put someone who is in the bedroom),
    // well inside the room, 0.7 m from the bedroom door, and 0.1 m past the line where the kitchen begins.
    static final double[] AT_THE_WALL = {5.3, 4.2}, WELL_INSIDE = {3.0, 4.2}, NEAR_THE_DOOR = {4.8, 2.5},
            JUST_INTO_THE_KITCHEN = {2.0, 6.1};
    // A seat beside the bedroom door, 4.3 m from the sensor: someone sitting still there is read beside the wall's
    // far piece, in the doorway, and a hair past the wall by turns.
    static final double[] BY_THE_DOOR = {5.3, 3.7}, IN_THE_DOORWAY = {5.4, 3.4}, PAST_THE_WALL = {5.6, 3.7};

    final HandClock clock = new HandClock();
    final FakeLights bulbs = new FakeLights();
    final FakeSensor radar = new FakeSensor(() -> clock.now);
    final Lights lights = new Lights(bulbs, 30, 10).by(() -> clock.now.toEpochMilli());
    final Sensors sensors = new Sensors(radar);
    final HandTimer timer = new HandTimer(clock);
    final List<Reflex.State> told = new ArrayList<>();
    /** Where the sensor stands for the test; the rule reads the same wherever that is. */
    Placement where = PLACED;
    /** Seconds the rule takes its first readings as the starting point. */
    int settle = 0;

    @AfterEach
    void stop() {
        timer.shutdownNow();
    }

    /** Where people are, by the one sensor. Most tests start with it already heard; the start itself has tests of its own. */
    Presence presence(java.util.function.Supplier<Placement> place) {
        Presence p = new Presence(sensors, place, clock);
        p.settle = settle;
        return p;
    }

    Reflex reflex(String file) {
        Reflex r = new Reflex(presence(() -> where), lights, new ObjectMapper(), file, timer, clock);
        r.listen(() -> told.add(r.state()));
        return r;
    }

    /** Someone walks to a spot on the floor, the last step of it seen by the tracker. */
    void at(double[] spot) {
        at(1, spot);
    }

    /** Someone walks to a spot and stays there for a moment, as at the dining table. */
    void stopsAt(double[] spot) {
        double[] step = stepBefore(spot);
        for (int i = 0; i <= 12 + (Presence.STOPPED_FOR + 1000) / 100; i++) {
            double left = Math.max(0, 2 - i / 6.0);
            stands(1, new double[] {spot[0] + (step[0] - spot[0]) * left, spot[1] + (step[1] - spot[1]) * left});
            clock.now = clock.now.plusMillis(100);
        }
    }

    /** Whom the tracker's slot {@code slot} holds walks to a spot on the floor. */
    void at(int slot, double[] spot) {
        double[] t = tracker(where, spot);
        boolean near = radar.sensor() != null && radar.sensor().tracker().targets().stream()
                .anyMatch(o -> o.n() == slot && Math.hypot(t[0] - o.x(), t[1] - o.y()) < 1);
        if (!near) {
            stands(slot, stepBefore(spot));
        }
        stands(slot, spot);
    }

    /** A spot a step away from another, in the same area and as clearly in it. */
    static double[] stepBefore(double[] spot) {
        for (int a = 0; a < 360; a += 15) {
            double[] s = {spot[0] + 0.6 * Math.cos(Math.toRadians(a)), spot[1] + 0.6 * Math.sin(Math.toRadians(a))};
            if (FloorPlan.room(s) == FloorPlan.room(spot) && FloorPlan.clearlyIn(s) == FloorPlan.clearlyIn(spot)
                    && FloorPlan.clearlyCounts(FloorPlan.Room.KITCHEN, s) == FloorPlan.clearlyCounts(FloorPlan.Room.KITCHEN, spot)) {
                return s;
            }
        }
        return spot;
    }

    /** The tracker sees someone at a spot on the floor from one moment to the next, in the millimetres it reports. */
    void stands(double[] spot) {
        stands(1, spot);
    }

    void stands(int slot, double[] spot) {
        double[] t = tracker(where, spot);
        radar.at(slot, (int) Math.round(-t[0] * 1000), (int) Math.round(t[1] * 1000));
    }

    /** What the tracker reports for someone at a floor spot, seen from {@code p}: {x right, y ahead}. */
    static double[] tracker(Placement p, double[] floor) {
        double f = Math.toRadians(p.facing()), ax = Math.cos(f), az = Math.sin(f);
        double dx = floor[0] - p.x(), dz = floor[1] - p.z();
        double ahead = dx * ax + dz * az, right = -dx * az + dz * ax;
        double across = Math.hypot(ahead, right), r = Math.hypot(across, p.drop()), k = across / r;
        return new double[] {right / k, ahead / k};
    }

    /** The rooms switched off so far, in order. */
    List<String> offs() {
        List<String> off = new ArrayList<>();
        for (int i = 0; i < bulbs.sent.size(); i++) {
            if (!bulbs.changes.get(i).on()) {
                off.add(bulbs.sent.get(i));
            }
        }
        return off;
    }

    /** The rooms switched on so far, in order. */
    List<String> ons() {
        List<String> on = new ArrayList<>();
        for (int i = 0; i < bulbs.sent.size(); i++) {
            if (bulbs.changes.get(i).on()) {
                on.add(bulbs.sent.get(i));
            }
        }
        return on;
    }

    Reflex.Where room(Reflex r, String name) {
        return r.state().rooms().get(name);
    }

    @Test
    void theFirstReadingIsTheStartingPointNotAnArrival() {
        Reflex r = reflex("");
        radar.sees(true);
        assertThat(bulbs.sent).isEmpty();
        assertThat(r.state().present()).isTrue();
        assertThat(told).hasSize(1);
    }

    @Test
    void enteringTheLivingRoomLightsOnlyTheLivingRoom() {
        Reflex r = reflex("");
        radar.sees(false);
        at(SEAT);
        assertThat(bulbs.sent).containsExactly("Living room");
        assertThat(bulbs.changes.get(0).on()).isTrue();
        assertThat(r.state().lastAction().did()).isEqualTo("on");
        assertThat(room(r, "Living room").present()).isTrue();
        assertThat(room(r, "Kitchen").present()).isFalse();
    }

    /** The page shows who is in a room as the lights go by it, with no sensor named. */
    @Test
    void thePageIsToldWhoIsInEachRoom() {
        Reflex r = reflex("");
        radar.sees(false);
        at(SEAT);
        assertThat(room(r, "Living room").is()).isEqualTo("SOMEONE");
        assertThat(room(r, "Living room").people()).isEqualTo(1);
        assertThat(room(r, "Kitchen").is()).isNotEqualTo("SOMEONE");
        assertThat(room(r, "Kitchen").people()).isZero();
    }

    /** A tracker leaves such a position behind where someone walked away. */
    @Test
    void aPositionThatNeverChangesIsNoArrival() {
        Reflex r = reflex("");
        radar.sees(false);
        for (int i = 0; i < 10; i++) {
            stands(SEAT);
            clock.pass(1);
        }
        assertThat(bulbs.sent).isEmpty();
        assertThat(room(r, "Living room").present()).isFalse();
    }

    /** The range radar reports every gate, as the real one does, with the weak echo a robot vacuum gives. */
    void weakEcho() {
        for (int g = 0; g < 14; g++) {
            radar.say(String.format("sensor/ld2412_g%02d_move_energy/state", g), 4);
            radar.say(String.format("sensor/ld2412_g%02d_still_energy/state", g), 12);
        }
    }

    @Test
    void somethingCreepingInWithNoSignOfAPersonIsNoArrival() {
        // A robot vacuum creeps in at 0.1 m/s with the range radar at 6 moving, 19 still: no person, no light.
        Reflex r = reflex("");
        radar.sees(false);
        weakEcho();
        clock.pass(10);
        at(NEAR_THE_DOOR);
        at(WELL_INSIDE);
        clock.pass(30);
        at(SEAT);
        assertThat(ons()).isEmpty();
        assertThat(room(r, "Living room").present()).isFalse();

        // Someone walks in after it: the moving echo jumps, and the room comes on.
        radar.say("sensor/ld2412_g04_move_energy/state", 80);
        at(WELL_INSIDE);
        assertThat(ons()).containsExactly("Living room");
    }

    @Test
    void someoneWalkingInLightsTheRoomEvenOnAWeakEcho() {
        Reflex r = reflex("");
        radar.sees(false);
        weakEcho();
        clock.pass(10);
        radar.say("sensor/ld2450_target-1_speed/state", -900);
        at(WELL_INSIDE);
        assertThat(ons()).containsExactly("Living room");
        assertThat(room(r, "Living room").present()).isTrue();
    }

    @Test
    void aSignOfAPersonCountsForTheStepsBeforeTheyArePlaced() {
        Reflex r = reflex("");
        radar.sees(false);
        weakEcho();
        clock.pass(10);
        radar.say("sensor/ld2412_g05_move_energy/state", 60);
        at(DOORWAY);
        radar.say("sensor/ld2412_g05_move_energy/state", 4);
        clock.pass(5);
        at(WELL_INSIDE);
        assertThat(ons()).containsExactly("Living room");
        assertThat(room(r, "Living room").present()).isTrue();
    }

    @Test
    void aRoomComesOnAtTheLevelTheTimeOfDayGives() {
        Reflex r = reflex("");
        r.levelBy(room -> new Reflex.Level(13, 500, "5% for the night"));
        radar.sees(false);
        at(KITCHEN);
        assertThat(bulbs.sent).containsExactly("Kitchen");
        assertThat(bulbs.changes.get(0).on()).isTrue();
        assertThat(bulbs.changes.get(0).brightness()).isEqualTo(13);
        assertThat(bulbs.changes.get(0).warmth()).isNotNull();
    }

    /**
     * A deploy's new copy could take someone sitting there all along as gone and then as just come in a moment
     * later. Its first readings set where people are; only what follows is an arrival.
     */
    @Test
    void theFirstReadingsAfterAStartAreTheStartingPointNotAnArrival() {
        settle = Presence.SETTLE;
        Reflex r = reflex("");
        radar.sees(false);
        at(SEAT);
        assertThat(bulbs.sent).as("nothing switched for the first readings").isEmpty();
        assertThat(room(r, "Living room").present()).isTrue();
        assertThat(room(r, "Living room").waiting()).as("no off wait for someone sitting there").isFalse();

        clock.pass(Presence.SETTLE);
        at(KITCHEN);
        assertThat(ons()).as("after that, coming in is coming in").containsExactly("Kitchen");
    }

    /**
     * Just after a start the bulbs have not said yet that they are on; taking the lit living room for dark would send
     * the level for the evening over a scene picked by hand. It waits to hear them.
     */
    @Test
    void aRoomWhoseLightsHaveNotSpokenYetIsNotSwitchedUntilTheyHave() {
        Reflex r = reflex("");
        r.levelBy(room -> new Reflex.Level(203, 447, "80% for the evening"));
        bulbs.unheard = true;
        radar.sees(false);
        at(SEAT);
        assertThat(bulbs.sent).as("nothing sent while the lights are not heard").isEmpty();

        bulbs.unheard = false;
        bulbs.on = true;
        timer.fire();
        assertThat(bulbs.sent).as("lit all along: left as it is").doesNotContain("Living room");
        assertThat(room(r, "Living room").lastAction().did()).isEqualTo("on");
    }

    @Test
    void aDarkRoomStillComesOnOnceItsLightsAreHeard() {
        reflex("");
        bulbs.unheard = true;
        radar.sees(false);
        at(SEAT);
        bulbs.unheard = false;
        timer.fire();
        assertThat(ons()).containsExactly("Living room");
    }

    /** Nor is an empty room switched off just after a start: whatever was kept of its look would be lost with it. */
    @Test
    void anEmptyRoomIsOnlySwitchedOffOnceItsLightsAreHeard() {
        reflex("");
        bulbs.unheard = true;
        at(SEAT);
        at(KITCHEN);
        clock.pass(5);
        at(KITCHEN);
        assertThat(bulbs.sent).as("nothing sent while the lights are not heard").isEmpty();
        bulbs.unheard = false;
        bulbs.on = false;
        timer.fire();
        assertThat(bulbs.sent).as("dark all along").doesNotContain("Living room");
    }

    @Test
    void lightsThatNeverSpeakDoNotKeepARoomDarkForLong() {
        reflex("");
        bulbs.unheard = true;
        radar.sees(false);
        at(SEAT);
        for (int i = 0; i < Reflex.HEAR_LOOKS; i++) {
            timer.fire();
        }
        assertThat(ons()).containsExactly("Living room");
    }

    /** A rule over lights that keep a history, as live: the living room lit by the rule, then a scene picked on the page. */
    Reflex handSet(Path dir, String file) {
        LightLog history = new LightLog(bulbs, dir.resolve("lights-history.jsonl"), clock::instant);
        Lights kept = new Lights(bulbs, history, 30, 10).by(() -> clock.now.toEpochMilli());
        Reflex r = new Reflex(presence(() -> where), kept, new ObjectMapper(), file, timer, clock);
        r.levelBy(room -> new Reflex.Level(203, 447, "80% for the evening"));
        radar.sees(false);
        at(SEAT);
        assertThat(ons()).containsExactly("Living room");
        bulbs.on = true;
        clock.pass(60);
        kept.scene(new Lights.SceneRequest("Living room", "room", "blossom"), LightLog.Source.page("iPhone"));
        bulbs.sent.clear();
        bulbs.changes.clear();
        return r;
    }

    /**
     * Only the sensors switch a room that follows them: a scene picked for it on the page while it is dark lights
     * nothing, and is what the room comes on in when someone walks in. It then counts as set by hand.
     */
    @Test
    void aScenePickedForADarkRoomWaitsForSomeoneToWalkIn(@TempDir Path dir) {
        LightLog history = new LightLog(bulbs, dir.resolve("lights-history.jsonl"), clock::instant);
        Lights kept = new Lights(bulbs, history, 30, 10).by(() -> clock.now.toEpochMilli());
        Reflex r = new Reflex(presence(() -> where), kept, new ObjectMapper(), "", timer, clock);
        r.levelBy(room -> new Reflex.Level(203, 447, "80% for the evening"));
        radar.sees(false);
        kept.scene(new Lights.SceneRequest("Living room", "room", "concentrate"), LightLog.Source.page("iPhone"));
        assertThat(bulbs.sent).as("nobody is there: the room stays dark").isEmpty();
        assertThat(bulbs.readied).as("left ready to come on in it").containsExactly("Living room 254 233");

        at(SEAT);
        assertThat(ons()).containsExactly("Living room");
        assertThat(bulbs.changes.get(0).brightness()).as("the scene, not the level for the evening").isEqualTo(254);
        assertThat(bulbs.changes.get(0).warmth()).isEqualTo(233);
        assertThat(history.all().get(0).detail()).endsWith("as you picked it");

        bulbs.on = true;
        bulbs.sent.clear();
        r.relevel(new Reflex.Level(25, 454, "10% for the night"));
        assertThat(bulbs.sent).as("picked by hand: bedtime leaves it").isEmpty();
    }

    @Test
    void aRoomThatNoLongerFollowsLightsUpWhenASceneIsPicked() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request("Living room", false, null, null));
        lights.scene(new Lights.SceneRequest("Living room", "room", "concentrate"), LightLog.Source.page("iPhone"));
        assertThat(ons()).containsExactly("Living room");
    }

    /** The rule switches the living room off as empty; the bulbs go dark. */
    void emptied() {
        at(KITCHEN);
        timer.fire();
        assertThat(bulbs.sent).as("empty: off as usual").contains("Living room");
        bulbs.on = false;
        bulbs.sent.clear();
        bulbs.changes.clear();
    }

    /**
     * A scene picked on the page is kept: bedtime's dimming and coming back into the room leave it as it is.
     */
    @Test
    void aSceneSetByHandIsLeftAsItIsWhileTheRoomIsLit(@TempDir Path dir) {
        Reflex r = handSet(dir, "");
        r.relevel(new Reflex.Level(25, 454, "10% for the night"));
        assertThat(bulbs.sent).as("bedtime leaves the scene").isEmpty();

        at(KITCHEN);
        at(SEAT);
        assertThat(bulbs.sent).as("back in the room, the scene stays").isEmpty();
    }

    /**
     * A dark room that follows the sensor is left holding the level it will come on in, so the switch-on is one
     * message: once, a few seconds after the rule switched it off, and again only after the next switch or a while.
     */
    @Test
    void aDarkRoomThatFollowsIsLeftReadyToComeOn() {
        Reflex r = reflex("");
        r.readyBy(room -> new Reflex.Level(127, 447, "50% for the evening"));
        radar.sees(false);
        assertThat(bulbs.readied).as("dark from the start").containsExactlyInAnyOrder("Living room 127 447", "Kitchen 127 447");
        bulbs.readied.clear();
        at(SEAT);
        bulbs.on = true;
        clock.pass(Reflex.READY_GAP + 30);
        at(SEAT);
        assertThat(bulbs.readied).as("lit: left alone").isEmpty();
        at(BEDROOM);
        timer.fire();
        bulbs.on = false;
        at(BEDROOM);
        assertThat(bulbs.readied).as("just switched off: the bulbs may still be fading").doesNotContain("Living room 127 447");
        clock.pass(Reflex.READY_AFTER + Reflex.READY_EVERY);
        at(BEDROOM);
        assertThat(bulbs.readied).containsExactlyInAnyOrder("Living room 127 447", "Kitchen 127 447");
        clock.pass(Reflex.READY_EVERY);
        at(BEDROOM);
        assertThat(bulbs.readied).as("not sent again at every look").hasSize(2);
        clock.pass(Reflex.READY_GAP);
        at(BEDROOM);
        assertThat(bulbs.readied).as("looked at again after a while: the level for now may have changed").hasSize(4);
    }

    @Test
    void aRoomThatDoesNotFollowIsNotMadeReady() {
        Reflex r = reflex("");
        r.readyBy(room -> new Reflex.Level(127, 447, "50% for the evening"));
        r.apply(new Reflex.Request("Kitchen", false, null));
        radar.sees(false);
        clock.pass(Reflex.READY_EVERY);
        at(BEDROOM);
        assertThat(bulbs.readied).containsExactly("Living room 127 447");
    }

    /** Coming back soon brings a white scene picked by hand back as one message: the room is left ready for that. */
    @Test
    void aRoomKeepingAWhiteSceneIsLeftReadyForIt(@TempDir Path dir) {
        LightLog history = new LightLog(bulbs, dir.resolve("lights-history.jsonl"), clock::instant);
        Lights kept = new Lights(bulbs, history, 30, 10).by(() -> clock.now.toEpochMilli());
        Reflex r = new Reflex(presence(() -> where), kept, new ObjectMapper(), "", timer, clock);
        r.readyBy(room -> new Reflex.Level(254, 366, "full for the day"));
        Scenes.Scene relax = Scenes.find("relax");
        bulbs.level = relax.brightness();
        bulbs.warmth = relax.warmth();
        radar.sees(false);
        at(SEAT);
        bulbs.on = true;
        clock.pass(60);
        kept.scene(new Lights.SceneRequest("Living room", "room", "relax"), LightLog.Source.page("iPhone"));
        at(BEDROOM);
        timer.fire();
        bulbs.on = false;
        bulbs.readied.clear();
        clock.pass(Reflex.READY_AFTER + Reflex.READY_EVERY);
        at(BEDROOM);
        assertThat(bulbs.readied).contains("Living room " + relax.brightness() + " " + relax.warmth());
    }

    /** Switched off as empty, the room comes back as it was set by hand, and is still kept as set by hand. */
    @Test
    void comingBackSoonBringsBackHowTheRoomWasSetByHand(@TempDir Path dir) {
        Reflex r = handSet(dir, "");
        emptied();
        clock.pass(Reflex.KEEP_PICK - 120);
        at(SEAT);
        assertThat(bulbs.sent).as("each bulb as it was").containsExactly("Living room 1", "Living room 2");
        assertThat(bulbs.changes).allSatisfy(c -> {
            assertThat(c.on()).isTrue();
            assertThat(c.brightness()).isEqualTo(100);
            assertThat(c.warmth()).isEqualTo(370);
        });

        bulbs.on = true;
        bulbs.sent.clear();
        r.relevel(new Reflex.Level(25, 454, "10% for the night"));
        assertThat(bulbs.sent).as("put back, it is still set by hand: bedtime leaves it").doesNotContain("Living room");
    }

    /** Empty for half an hour or more, the room comes on at the rule's level again. */
    @Test
    void emptyForHalfAnHourTheRoomComesOnAtTheRulesLevel(@TempDir Path dir) {
        handSet(dir, "");
        emptied();
        clock.pass(Reflex.KEEP_PICK);
        at(SEAT);
        assertThat(bulbs.sent).containsExactly("Living room");
        assertThat(bulbs.changes.getFirst().brightness()).as("the rule's own level again").isEqualTo(203);

        bulbs.on = true;
        emptied();
        at(SEAT);
        assertThat(bulbs.changes.getFirst().brightness()).as("lit by the rule, nothing set by hand to bring back")
                .isEqualTo(203);
    }

    @Test
    void howTheRoomWasSetByHandIsStillBroughtBackAfterADeploy(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("reflex.json");
        Reflex old = handSet(dir, file.toString());
        emptied();
        old.release();
        radar.watchers.clear();
        assertThat(Files.readString(file)).as("kept on the disk").contains("\"picked\"");

        LightLog history = new LightLog(bulbs, dir.resolve("lights-history.jsonl"), clock::instant);
        Reflex taking = new Reflex(presence(() -> where), new Lights(bulbs, history, 30, 10).by(() -> clock.now.toEpochMilli()), new ObjectMapper(),
                file.toString(), timer, clock);
        taking.take();
        taking.levelBy(room -> new Reflex.Level(203, 447, "80% for the evening"));
        radar.sees(false);
        at(KITCHEN);
        bulbs.sent.clear();
        bulbs.changes.clear();
        at(SEAT);
        assertThat(bulbs.sent).containsExactly("Living room 1", "Living room 2");
        assertThat(bulbs.changes.getFirst().brightness()).isEqualTo(100);
    }

    /** Back in a room still lit: sending the level again would jump the lamps to full and the daylight would let go. */
    @Test
    void walkingBackIntoARoomStillLitLeavesItsLevelAlone() {
        Reflex r = reflex("");
        r.levelBy(room -> new Reflex.Level(254, 500, "full for the day"));
        radar.sees(false);
        at(SEAT);
        assertThat(ons()).containsExactly("Living room");
        bulbs.on = true;
        at(KITCHEN);
        assertThat(room(r, "Living room").present()).isFalse();
        bulbs.sent.clear();
        bulbs.changes.clear();

        at(SEAT);

        assertThat(room(r, "Living room").present()).isTrue();
        assertThat(bulbs.sent).as("nothing sent to the living room").doesNotContain("Living room");
        assertThat(room(r, "Living room").lastAction().did()).isEqualTo("on");
    }

    @Test
    void aNewLevelReachesOnlyTheRoomsTheRuleLit() {
        Reflex r = reflex("");
        r.levelBy(room -> new Reflex.Level(13, 500, "5% for the night"));
        radar.sees(false);
        at(KITCHEN);
        bulbs.on = true;
        bulbs.sent.clear();
        bulbs.changes.clear();

        r.relevel(new Reflex.Level(25, 500, "10% for the night"));

        assertThat(bulbs.sent).containsExactly("Kitchen");
        assertThat(bulbs.changes.get(0).brightness()).isEqualTo(25);
        assertThat(bulbs.changes.get(0).on()).isNull();

        // They took it, and were switched off since: left off.
        bulbs.level = 25;
        bulbs.warmth = 500;
        lights.house();
        bulbs.on = false;
        bulbs.sent.clear();
        r.relevel(new Reflex.Level(51, 500, "20% for the night"));
        assertThat(bulbs.sent).isEmpty();
    }

    @Test
    void walkingIntoTheKitchenLightsOnlyTheKitchen() {
        Reflex r = reflex("");
        radar.sees(false);
        at(KITCHEN);
        assertThat(bulbs.sent).containsExactly("Kitchen");
        assertThat(bulbs.changes.get(0).on()).isTrue();
        assertThat(room(r, "Kitchen").present()).isTrue();
        assertThat(room(r, "Living room").present()).isFalse();
        assertThat(room(r, "Kitchen").lastAction().did()).isEqualTo("on");
        assertThat(room(r, "Living room").lastAction()).isNull();
    }

    @Test
    void walkingFromTheLivingRoomToTheKitchenLightsTheKitchenAndStartsTheLivingRoomsWait() {
        Reflex r = reflex("");
        radar.sees(false);
        at(SEAT);
        at(KITCHEN);
        assertThat(ons()).containsExactly("Living room", "Kitchen");
        assertThat(room(r, "Living room").waiting()).isTrue();
        assertThat(room(r, "Kitchen").waiting()).isFalse();
        assertThat(timer.seconds).as("seen in the kitchen, not gone still").isEqualTo(Reflex.DEFAULT_OFF_AFTER);
        assertThat(room(r, "Living room").offAt()).as("the page can count the wait down").isAfter(clock.instant());
        assertThat(room(r, "Kitchen").offAt()).isNull();
        bulbs.on = true;
        timer.fire();
        assertThat(offs()).containsExactly("Living room");
    }

    @Test
    void comingOutOfTheKitchenLightsTheLivingRoomAndLetsTheKitchenGo() {
        Reflex r = reflex("");
        radar.sees(false);
        at(KITCHEN);
        at(WELL_INSIDE);
        assertThat(ons()).containsExactly("Kitchen", "Living room");
        assertThat(room(r, "Kitchen").waiting()).isTrue();
        assertThat(room(r, "Living room").waiting()).isFalse();
        bulbs.on = true;
        timer.fire();
        assertThat(offs()).containsExactly("Kitchen");
    }

    @Test
    void walkingIntoTheBedroomIsLeavingTheLivingRoom() {
        Reflex r = reflex("");
        radar.sees(false);
        at(SEAT);
        at(BEDROOM);
        assertThat(room(r, "Living room").present()).isFalse();
        assertThat(room(r, "Living room").waiting()).isTrue();
        assertThat(timer.seconds).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
        assertThat(r.state().keptOn()).isNull();
    }

    /** The tracker's "someone's here" flag goes on and off many times a second with a person inside. */
    @Test
    void thePresenceFlagFlickeringWithSomeoneStillInsideChangesNothing() {
        Reflex r = reflex("");
        radar.sees(false);
        at(SEAT);
        for (int i = 0; i < 12; i++) {
            radar.sees(false);
            radar.sees(true);
        }
        assertThat(bulbs.sent).containsExactly("Living room");
        assertThat(room(r, "Living room").present()).isTrue();
        assertThat(told).hasSize(2);
    }

    @Test
    void someoneSeenInTheBedroomDoorwayIsNotHereUntilTheyStepIn() {
        Reflex r = reflex("");
        radar.sees(false);
        at(DOORWAY);
        assertThat(bulbs.sent).as("in the doorway").isEmpty();
        assertThat(r.state().present()).isFalse();
        at(WELL_INSIDE);
        assertThat(bulbs.sent).containsExactly("Living room");
        assertThat(r.state().present()).isTrue();
    }

    @Test
    void presenceWithoutAPlaceIsNotAnArrival() {
        reflex("");
        radar.sees(false);
        radar.sees(true);
        radar.still(4, 20);
        assertThat(bulbs.sent).isEmpty();
    }

    @Test
    void aStartThatSeesNobodyCountsDownToOff() {
        Reflex r = reflex("");
        bulbs.on = true;
        radar.sees(false);
        assertThat(bulbs.sent).as("nothing until the wait is over").isEmpty();
        timer.fire();
        assertThat(bulbs.sent).containsExactly("Living room", "Kitchen");
        assertThat(bulbs.changes.get(0).on()).isFalse();
        assertThat(r.state().lastAction().did()).isEqualTo("off");
    }

    /** A new release starting while someone sits still must not switch them off. */
    @Test
    void aStartGivesSomeoneSittingStillTheStillHold() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request("Kitchen", false, null));
        bulbs.on = true;
        radar.sees(false);
        assertThat(timer.seconds).isEqualTo(Presence.STILL_HOLD);
        clock.pass(21);
        radar.still(7, 6);
        clock.pass(Presence.STILL_HOLD - 21);
        timer.fire();
        assertThat(offs()).as("still sitting there %s s after the start", Presence.STILL_HOLD).isEmpty();
        assertThat(r.state().keptOn()).isEqualTo(Reflex.STILL);
        clock.pass(21);
        timer.fire();
        assertThat(offs()).as("off a hold after the last still sign").containsExactly("Living room");
    }

    @Test
    void aStartThatTracksSomeoneOutsideTheRoomDoesNotTrustTheStillSign() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request("Kitchen", false, null));
        bulbs.on = true;
        at(BEDROOM);
        radar.lost();
        radar.still(5, 7);
        timer.fire();
        assertThat(offs()).containsExactly("Living room");
    }

    @Test
    void anOffIsSkippedWhenEveryBulbIsAlreadyOff() {
        Reflex r = reflex("");
        radar.sees(false);
        timer.fire();
        assertThat(bulbs.sent).isEmpty();
        assertThat(r.state().lastAction()).isNull();
    }

    @Test
    void switchesOffOnlyAfterTheWaitWithNobodySeen() {
        Reflex r = reflex("");
        bulbs.on = true;
        at(SEAT);
        at(DOORWAY);
        radar.lost();
        assertThat(bulbs.sent).as("nothing until the wait is over").isEmpty();
        assertThat(timer.seconds).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(offs()).as("the living room, and the kitchen that was lit and empty from the start")
                .containsExactlyInAnyOrder("Living room", "Kitchen");
        assertThat(ons()).isEmpty();
        assertThat(r.state().lastAction().did()).isEqualTo("off");
    }

    @Test
    void comingBackDuringTheWaitKeepsTheLightsOn() {
        Reflex r = reflex("");
        bulbs.on = true;
        at(SEAT);
        radar.lost();
        assertThat(room(r, "Living room").waiting()).isTrue();
        at(SEAT);
        assertThat(room(r, "Living room").waiting()).as("the off timer was cancelled").isFalse();
        assertThat(room(r, "Living room").present()).isTrue();
        assertThat(bulbs.sent).as("still lit, so left at the level it has").isEmpty();
    }

    /** 2026-12-29: they walked back in 0.1 s after the "off", while the bulb still said it was on, and stood in the dark. */
    @Test
    void comingBackJustAsTheLightGoesOffLightsItAgain() {
        reflex("");
        bulbs.on = true;
        at(KITCHEN);
        at(SEAT);
        timer.fire();
        assertThat(offs()).containsExactly("Kitchen");
        at(KITCHEN);
        assertThat(ons()).as("whatever the bulb still says").containsExactly("Kitchen");
    }

    /** The other way round: gone again before the bulb said it came on. */
    @Test
    void leavingBeforeTheBulbSaysItIsOnStillPutsItOut() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request(null, null, 1));
        radar.sees(false);
        at(KITCHEN);
        assertThat(ons()).containsExactly("Kitchen");
        at(SEAT);
        for (int i = 0; i < 4 && offs().isEmpty(); i++) {
            timer.fire();
        }
        assertThat(offs()).as("whatever the bulb still says").containsExactly("Kitchen");
    }

    @Test
    void repeatedReadingsOfTheSameThingDoNothing() {
        reflex("");
        radar.sees(false);
        at(SEAT);
        at(SEAT);
        at(SEAT);
        assertThat(bulbs.sent).containsExactly("Living room");
        assertThat(told).hasSize(2);
    }

    @Test
    void aSensorThatGoesQuietLeavesTheLightsAlone() {
        Reflex r = reflex("");
        bulbs.on = true;
        at(SEAT);
        radar.lost();
        radar.offline();
        assertThat(timer.pending()).as("the off wait is dropped when the sensor goes quiet").isFalse();
        assertThat(r.state().sensorOnline()).isFalse();
        assertThat(bulbs.sent).isEmpty();
    }

    /** The wait dropped while the sensor was quiet runs again once it is back and still sees nobody. */
    @Test
    void anEmptyRoomStillGoesOffAfterTheSensorComesBack() {
        reflex("");
        bulbs.on = true;
        at(SEAT);
        radar.lost();
        radar.offline();
        assertThat(timer.pending()).isFalse();
        radar.sees(false);
        assertThat(timer.pending()).as("the wait runs again").isTrue();
        timer.fire();
        assertThat(bulbs.sent).as("both lit rooms are empty").containsExactly("Living room", "Kitchen");
    }

    @Test
    void anOffTheLightsRefusedIsSentAgainWhileTheRoomIsStillEmpty() {
        reflex("");
        bulbs.on = true;
        at(SEAT);
        bulbs.sent.clear();
        radar.lost();
        bulbs.away = true;
        timer.fire();
        assertThat(bulbs.sent).isEmpty();
        assertThat(timer.pending()).as("sent again later").isTrue();
        timer.fire();
        assertThat(timer.seconds).as("waiting longer each time").isEqualTo(2L * Reflex.RETRY_FIRST);
        bulbs.away = false;
        timer.fire();
        assertThat(bulbs.sent).containsExactlyInAnyOrder("Living room", "Kitchen");
        assertThat(timer.pending()).isFalse();
    }

    @Test
    void aCopyHandingOverSendsNothingAgain() {
        Reflex r = reflex("");
        bulbs.on = true;
        at(SEAT);
        radar.lost();
        bulbs.away = true;
        timer.fire();
        r.release();
        assertThat(timer.pending()).isFalse();
    }

    @Test
    void aRefusedSwitchIsDroppedOnceTheRoomHasChanged() {
        reflex("");
        bulbs.on = true;
        at(SEAT);
        radar.lost();
        bulbs.away = true;
        timer.fire();
        bulbs.away = false;
        at(SEAT);
        bulbs.sent.clear();
        timer.fire();
        assertThat(bulbs.sent).as("the kitchen is still empty, the living room is not").containsExactly("Kitchen");
    }

    @Test
    void notFollowingSendsNothing() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request(null, false, null));
        r.apply(new Reflex.Request("Kitchen", false, null));
        radar.sees(false);
        at(SEAT);
        radar.sees(false);
        assertThat(bulbs.sent).isEmpty();
        assertThat(timer.pending()).isFalse();
        assertThat(r.state().follow()).isFalse();
    }

    @Test
    void followingAgainWhileTheRoomIsEmptyAndLitStartsTheWait() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request(null, false, null));
        radar.sees(false);
        bulbs.on = true;
        r.apply(new Reflex.Request(null, true, null));
        assertThat(timer.pending()).isTrue();
        timer.fire();
        assertThat(bulbs.changes).hasSize(2);
        assertThat(bulbs.changes.get(0).on()).isFalse();
        assertThat(bulbs.changes.get(1).on()).isFalse();
    }

    @Test
    void followingAgainWithSomeoneInTheRoomSwitchesItOnAtOnce() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request(null, false, null));
        at(SEAT);
        assertThat(bulbs.sent).isEmpty();
        r.apply(new Reflex.Request(null, true, null));
        assertThat(bulbs.sent).containsExactly("Living room");
        assertThat(bulbs.changes).allMatch(c -> Boolean.TRUE.equals(c.on()));
    }

    @Test
    void followingAgainLongAfterTheRoomEmptiedSwitchesItOffAtOnce() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request(null, false, null));
        at(SEAT);
        radar.lost();
        bulbs.on = true;
        clock.pass(600);
        r.apply(new Reflex.Request(null, true, null));
        assertThat(timer.seconds).as("the wait since the room emptied has run").isZero();
        timer.fire();
        assertThat(bulbs.changes).isNotEmpty().allMatch(c -> Boolean.FALSE.equals(c.on()));
    }

    @Test
    void theKitchenCanStopFollowingOnItsOwn() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request("Kitchen", false, null));
        assertThat(r.state().kitchen()).isFalse();
        assertThat(r.state().follow()).isTrue();
        radar.sees(false);
        at(KITCHEN);
        assertThat(bulbs.sent).isEmpty();
        at(SEAT);
        assertThat(bulbs.sent).containsExactly("Living room");
    }

    @Test
    void theKitchenAloneCanFollow() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request(null, false, null));
        radar.sees(false);
        at(SEAT);
        assertThat(bulbs.sent).isEmpty();
        at(KITCHEN);
        assertThat(bulbs.sent).containsExactly("Kitchen");
        assertThat(r.state().lastAction().did()).isEqualTo("on");
    }

    @Test
    void everyRoomCanStopFollowingAtOnce() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request("All", false, null));
        assertThat(r.state().follow()).isFalse();
        assertThat(r.state().kitchen()).isFalse();
        radar.sees(false);
        at(SEAT);
        at(KITCHEN);
        assertThat(bulbs.sent).isEmpty();
    }

    @Test
    void everyRoomCanFollowAtOnceWhateverEachChoseBefore() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request("Kitchen", false, null));
        r.apply(new Reflex.Request("All", true, null));
        assertThat(r.state().follow()).isTrue();
        assertThat(r.state().kitchen()).isTrue();
        radar.sees(false);
        at(KITCHEN);
        assertThat(bulbs.sent).containsExactly("Kitchen");
    }

    @Test
    void followingEveryRoomAgainWhileOneIsEmptyAndLitStartsItsWait() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request("All", false, null));
        radar.sees(false);
        bulbs.on = true;
        r.apply(new Reflex.Request("All", true, null));
        assertThat(timer.pending()).isTrue();
        timer.fire();
        assertThat(bulbs.changes).isNotEmpty();
        assertThat(bulbs.changes).allMatch(c -> !c.on());
    }

    @Test
    void everyRoomWithoutAChoiceIsRefused() {
        Reflex r = reflex("");
        assertThatThrownBy(() -> r.apply(new Reflex.Request("All", null, null))).isInstanceOf(Reflex.Refused.class);
    }

    @Test
    void anotherRoomIsRefused() {
        Reflex r = reflex("");
        assertThatThrownBy(() -> r.apply(new Reflex.Request("Bathroom", true, null))).isInstanceOf(Reflex.Refused.class);
    }

    @Test
    void anEmptyRequestIsRefused() {
        Reflex r = reflex("");
        assertThatThrownBy(() -> r.apply(new Reflex.Request(null, null, null))).isInstanceOf(Reflex.Refused.class);
    }

    @Test
    void thePolicyIsKeptAcrossRestarts(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("data/reflex.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{\"follow\":false,\"kitchen\":false,\"offAfter\":120,\"ahead\":false}", StandardCharsets.UTF_8);
        Reflex r = reflex(file.toString());
        assertThat(r.state().follow()).isFalse();
        assertThat(r.state().kitchen()).isFalse();
        assertThat(r.state().offAfter()).isEqualTo(120);
        assertThat(r.state().auto()).as("a file from before the bedroom could follow").containsEntry("Bedroom", false);
        r.apply(new Reflex.Request("Kitchen", true, null));
        r.apply(new Reflex.Request("Bedroom", true, null));
        assertThat(reflex(file.toString()).state().auto()).containsEntry("Bedroom", true).containsEntry("Living room", false);
        assertThat(r.state().ahead()).as("a file from when one switch was for every room")
                .isEqualTo(Map.of("Living room", false, "Kitchen", true, "Bedroom", true));
        r.apply(new Reflex.Request("Kitchen", null, null, false));
        r.apply(new Reflex.Request("Living room", null, null, true));
        assertThat(reflex(file.toString()).state().ahead()).isEqualTo(Map.of("Living room", true, "Kitchen", false, "Bedroom", true));
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).contains("\"follow\":false").contains("\"kitchen\":true")
                .contains("\"offAfter\":120");
    }

    /** A deploy's new copy still knows which rooms the rule lit, so the evening's level reaches them. */
    @Test
    void theRoomsTheRuleLitAreKnownAfterADeploy(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("data/reflex.json");
        Reflex old = reflex(file.toString());
        radar.sees(false);
        at(KITCHEN);
        bulbs.on = true;
        bulbs.sent.clear();

        Reflex taking = reflex(file.toString());
        taking.relevel(new Reflex.Level(25, 500, "10% for the night"));
        assertThat(bulbs.sent).containsExactly("Kitchen");
        assertThat(taking.state().rooms().get("Kitchen").lastAction().did()).isEqualTo("on");
    }

    @Test
    void theOffWaitIsSetFromThePageAndKept(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("reflex.json");
        Reflex r = reflex(file.toString());
        r.apply(new Reflex.Request(null, null, 300));
        assertThat(r.state().offAfter()).isEqualTo(300);
        assertThat(r.state().follow()).as("the follow policy is left as it was").isTrue();
        assertThat(told).isNotEmpty();
        assertThat(reflex(file.toString()).state().offAfter()).as("after a restart").isEqualTo(300);
        bulbs.on = true;
        radar.sees(true);
        radar.sees(false);
        assertThat(timer.seconds).as("a room left empty waits the new time").isEqualTo(300);
        assertThatThrownBy(() -> r.apply(new Reflex.Request(null, null, 0))).isInstanceOf(Reflex.Refused.class);
        assertThatThrownBy(() -> r.apply(new Reflex.Request(null, null, 7200))).isInstanceOf(Reflex.Refused.class);
        assertThat(r.state().offAfter()).isEqualTo(300);
        r.apply(new Reflex.Request(null, null, 1));
        assertThat(r.state().offAfter()).as("a second is the shortest wait").isEqualTo(1);
    }

    @Test
    void anUnreadableOrOutOfRangePolicyFallsBackToTheUsual(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("reflex.json");
        Files.writeString(file, "{\"offAfter\":0}", StandardCharsets.UTF_8);
        assertThat(reflex(file.toString()).state().offAfter()).isEqualTo(Reflex.MIN_OFF_AFTER);
        Files.writeString(file, "not json", StandardCharsets.UTF_8);
        Reflex r = reflex(file.toString());
        assertThat(r.state().follow()).isTrue();
        assertThat(r.state().offAfter()).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
    }

    /** Someone on, the tracker following them to a spot, then losing them there. */
    Reflex lostAt(double[] spot) {
        Reflex r = reflex("");
        bulbs.on = true;
        radar.sees(false);
        stopsAt(spot);
        inSightAWhile();
        radar.lost();
        return r;
    }

    /**
     * Whoever just came in stays in the tracker's sight for longer than a target that is not there does
     * ({@link Presence#BRIEF}): someone real, whom a faint still echo may hold.
     */
    void inSightAWhile() {
        clock.pass(Presence.BRIEF);
    }

    /** Someone in the living room walking to a spot and lost there. */
    Reflex walkedTo(double[] spot) {
        Reflex r = reflex("");
        bulbs.on = true;
        radar.sees(false);
        at(SEAT);
        inSightAWhile();
        at(spot);
        radar.lost();
        return r;
    }

    /** Only the living room following; someone in it walked to a spot and was lost there. */
    Reflex livingRoomWaiting(double[] lostAt) {
        Reflex r = reflex("");
        r.apply(new Reflex.Request("Kitchen", false, null));
        bulbs.on = true;
        radar.sees(false);
        at(SEAT);
        inSightAWhile();
        at(lostAt);
        radar.lost();
        assertThat(timer.seconds).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
        return r;
    }

    @Test
    void someoneLostInTheLivingRoomGetsTheUsualWaitNotAGuessThatTheyWentStill() {
        Reflex r = lostAt(SEAT);
        assertThat(timer.seconds).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
        assertThat(r.state().keptOn()).isNull();
        timer.fire();
        assertThat(offs()).contains("Living room");
    }

    @Test
    void someoneLostAtTheSharedEndGetsTheUsualWaitToo() {
        lostAt(SHARED_END);
        assertThat(timer.seconds).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
    }

    /** Someone in the bedroom, read through the wall a hair on this side of it. */
    @Test
    void aSightingAtTheBedroomWallDoesNotLightTheRoom() {
        Reflex r = reflex("");
        radar.sees(false);
        at(BEDROOM);
        stands(AT_THE_WALL);
        stands(NEAR_THE_DOOR);
        assertThat(bulbs.sent).isEmpty();
        assertThat(room(r, "Living room").present()).isFalse();
        at(WELL_INSIDE);
        assertThat(ons()).containsExactly("Living room");
    }

    /** Someone lying in the bedroom, read through the wall a short way into the living room. */
    @Test
    void someoneLyingInTheBedroomSeenThroughTheWallDoesNotLightTheRoom() {
        Reflex r = reflex("");
        radar.sees(false);
        at(new double[] {4.9, 0.9});
        at(new double[] {4.7, 1.3});
        at(new double[] {4.8, 1.1});
        assertThat(bulbs.sent).isEmpty();
        assertThat(room(r, "Living room").present()).isFalse();
    }

    @Test
    void someoneInsideStaysInRightUpToTheWall() {
        Reflex r = reflex("");
        radar.sees(false);
        at(WELL_INSIDE);
        at(AT_THE_WALL);
        at(NEAR_THE_DOOR);
        assertThat(room(r, "Living room").present()).isTrue();
        assertThat(room(r, "Living room").waiting()).isFalse();
        assertThat(ons()).containsExactly("Living room");
    }

    @Test
    void aSightingJustPastTheKitchensLineLightsNeitherRoom() {
        Reflex r = reflex("");
        radar.sees(false);
        at(JUST_INTO_THE_KITCHEN);
        assertThat(bulbs.sent).isEmpty();
        assertThat(room(r, "Living room").present()).isFalse();
        assertThat(room(r, "Kitchen").present()).isFalse();
    }

    @Test
    void someoneLostInTheKitchenGetsTheUsualWaitInBothRooms() {
        Reflex r = walkedTo(KITCHEN);
        assertThat(room(r, "Living room").waiting()).isTrue();
        assertThat(room(r, "Kitchen").waiting()).isTrue();
        assertThat(room(r, "Living room").keptOn()).isNull();
        assertThat(room(r, "Kitchen").keptOn()).isNull();
        assertThat(timer.seconds).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(offs()).containsExactly("Living room", "Kitchen");
    }

    @Test
    void someoneLostInTheDoorwayGetsTheUsualWait() {
        Reflex r = walkedTo(DOORWAY);
        assertThat(timer.seconds).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
        assertThat(r.state().keptOn()).isNull();
    }

    @Test
    void someoneLostInTheBedroomGetsTheUsualWait() {
        Reflex r = walkedTo(BEDROOM);
        assertThat(timer.seconds).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
        assertThat(r.state().keptOn()).isNull();
    }

    /**
     * The plan names the living room's end by the kitchen as the kitchen's too. Whoever stops there is under the kitchen's
     * lights; the living room waits for them to come further in.
     */
    @Test
    void someoneAtTheLivingRoomsKitchenEndLightsTheKitchenOnly() {
        Reflex r = reflex("");
        radar.sees(false);
        stopsAt(SHARED_END);
        assertThat(ons()).containsExactly("Kitchen");
        assertThat(room(r, "Living room").present()).isFalse();
        assertThat(room(r, "Kitchen").present()).isTrue();
        assertThat(presence(() -> where).areas(sensors.reading())).as("still the living room on the map").containsExactly("LIVING_ROOM");
        at(WELL_INSIDE);
        assertThat(ons()).containsExactly("Kitchen", "Living room");
    }

    @Test
    void walkingFromTheSharedEndFurtherIntoTheLivingRoomLetsTheKitchenGo() {
        Reflex r = reflex("");
        radar.sees(false);
        stopsAt(SHARED_END);
        at(SEAT);
        assertThat(room(r, "Kitchen").waiting()).isTrue();
        assertThat(room(r, "Living room").waiting()).isFalse();
        bulbs.on = true;
        timer.fire();
        assertThat(offs()).containsExactly("Kitchen");
    }

    @Test
    void walkingFromTheKitchenToTheSharedEndKeepsTheKitchenOnAndLeavesTheLivingRoomDark() {
        Reflex r = reflex("");
        radar.sees(false);
        at(KITCHEN);
        at(SHARED_END);
        assertThat(ons()).containsExactly("Kitchen");
        assertThat(room(r, "Kitchen").waiting()).isFalse();
        assertThat(room(r, "Kitchen").present()).isTrue();
    }

    @Test
    void theSharedEndBeginsAStepPastItsLine() {
        Reflex r = reflex("");
        radar.sees(false);
        stopsAt(new double[] {3.0, FloorPlan.sharedFrom() + 0.1});
        assertThat(ons()).as("a hair past the line they have come into neither yet").isEmpty();
        stopsAt(new double[] {3.0, FloorPlan.sharedFrom() + 0.4});
        assertThat(ons()).containsExactly("Kitchen");
        at(new double[] {3.0, FloorPlan.sharedFrom() - 0.1});
        assertThat(room(r, "Kitchen").waiting()).as("a hair back is no exit").isFalse();
        at(new double[] {3.0, FloorPlan.sharedFrom() - 0.4});
        assertThat(room(r, "Kitchen").waiting()).isTrue();
        assertThat(ons()).as("on the living room's own floor").containsExactly("Kitchen", "Living room");
    }

    @Test
    void someoneSittingStillAtTheSharedEndKeepsTheKitchenOnToo() {
        Reflex r = lostAt(SHARED_END);
        radar.still(7, 6);
        timer.fire();
        assertThat(offs()).as("still at the shared end").isEmpty();
        assertThat(room(r, "Kitchen").keptOn()).isEqualTo(Reflex.STILL);
    }

    @Test
    void theStillSignalNeverHoldsTheKitchen() {
        lostAt(KITCHEN);
        radar.still(5, 6);
        timer.fire();
        assertThat(offs()).contains("Kitchen");
    }

    @Test
    void theRadarSeeingSomeoneStillKeepsTheRoomOn() {
        Reflex r = livingRoomWaiting(SHARED_END);
        int half = Reflex.DEFAULT_OFF_AFTER / 2;
        clock.pass(half);
        radar.still(5, 6);
        clock.pass(Reflex.DEFAULT_OFF_AFTER - half);
        timer.fire();
        assertThat(bulbs.changes.stream().filter(c -> !c.on()).toList()).as("no switch-off").isEmpty();
        assertThat(r.state().keptOn()).isEqualTo(Reflex.STILL);
        assertThat(timer.pending()).as("it looks again once the still sign is a hold old").isTrue();
        assertThat(timer.seconds).isEqualTo(Presence.STILL_HOLD - half);
        clock.pass(Presence.STILL_HOLD - half);
        timer.fire();
        assertThat(bulbs.changes.get(bulbs.changes.size() - 1).on()).as("off a hold after the last still sign").isFalse();
    }

    /** Someone sitting still far off, the still sign where they sit coming back only every 17-21 s. */
    @Test
    void aStillSignWithGapsLongerThanTheWaitKeepsTheRoomOn() {
        Reflex r = livingRoomWaiting(BY_THE_DOOR);
        radar.still(7, 6);
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(offs()).as("still sitting there %s s on", Reflex.DEFAULT_OFF_AFTER).isEmpty();
        assertThat(r.state().keptOn()).isEqualTo(Reflex.STILL);
        clock.pass(21 - Reflex.DEFAULT_OFF_AFTER);
        radar.still(7, 9);
        clock.pass(Presence.STILL_HOLD - 21);
        timer.fire();
        assertThat(offs()).as("still sitting there %s s on", Presence.STILL_HOLD).isEmpty();
        clock.pass(21);
        timer.fire();
        assertThat(offs()).as("off a hold after the last still sign").containsExactly("Living room");
    }

    @Test
    void aLongerWaitHoldsTheStillSignLongerToo(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("reflex.json");
        Files.writeString(file, "{\"kitchen\":false,\"offAfter\":60}", StandardCharsets.UTF_8);
        Reflex r = reflex(file.toString());
        bulbs.on = true;
        radar.sees(false);
        at(SEAT);
        at(SHARED_END);
        radar.lost();
        radar.still(5, 6);
        clock.pass(59);
        radar.still(5, 0);
        assertThat(offs()).isEmpty();
        timer.fire();
        assertThat(offs()).containsExactly("Living room");
    }

    /** Someone gone out through the kitchen, and the range radar still reading something. */
    @Test
    void theStillSignalDoesNotCountForSomeoneLastSeenInTheKitchen() {
        Reflex r = livingRoomWaiting(KITCHEN);
        radar.still(4, 42);
        timer.fire();
        assertThat(offs()).containsExactly("Living room");
        assertThat(r.state().keptOn()).isNull();
    }

    @Test
    void theStillSignalDoesNotCountForSomeoneLastSeenInTheBedroom() {
        livingRoomWaiting(BEDROOM);
        radar.still(5, 7);
        timer.fire();
        assertThat(offs()).containsExactly("Living room");
    }

    /**
     * Someone sitting beside the sensor is in the room the sensor stands in: a rule that took "within a metre of the
     * sensor" for one fixed room would light the wrong one once the sensor was moved.
     */
    @Test
    void sittingBesideTheSensorLightsTheRoomItStandsInNotTheKitchen() {
        Reflex r = new Reflex(presence(() -> new Placement(2.5, 0.5, 0.8, 80)), lights, new ObjectMapper(), "", timer, clock);
        radar.sees(false);
        radar.at(-900, 900);
        radar.at(-400, 700);
        assertThat(ons()).containsExactly("Living room");
        assertThat(room(r, "Living room").present()).isTrue();
        assertThat(room(r, "Kitchen").present()).isFalse();
    }

    /**
     * Someone sitting beside the bedroom door, read beside the wall, in the doorway and a hair past the wall by turns,
     * then still.
     */
    @Test
    void someoneSittingBesideTheBedroomDoorStaysInTheLivingRoom() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request("Kitchen", false, null));
        radar.sees(false);
        at(SEAT);
        inSightAWhile();
        at(BY_THE_DOOR);
        at(IN_THE_DOORWAY);
        at(PAST_THE_WALL);
        at(BY_THE_DOOR);
        assertThat(bulbs.sent).containsExactly("Living room");
        assertThat(room(r, "Living room").present()).isTrue();
        assertThat(room(r, "Living room").waiting()).isFalse();
        bulbs.on = true;
        radar.lost();
        radar.still(7, 6);
        timer.fire();
        assertThat(offs()).as("sitting still beside the door").isEmpty();
        assertThat(r.state().keptOn()).isEqualTo(Reflex.STILL);
    }

    /** The same walk read by the sensor at another placement: the rule never knows. */
    @Test
    void theRuleReadsTheSameWhereverTheSensorStands() {
        where = Placement.FIRST;
        Reflex r = reflex("");
        radar.sees(false);
        at(SEAT);
        at(WELL_INSIDE);
        assertThat(ons()).containsExactly("Living room");
        assertThat(room(r, "Living room").present()).isTrue();
        at(BEDROOM);
        assertThat(room(r, "Living room").present()).isFalse();
        assertThat(room(r, "Living room").waiting()).isTrue();
    }

    @Test
    void anEmptyRoomsStillLevelAndTheFixedEchoNearbyDoNotCount() {
        livingRoomWaiting(SHARED_END);
        radar.still(5, 2);
        radar.still(1, 36);
        radar.still(9, 9);
        timer.fire();
        assertThat(bulbs.changes.get(bulbs.changes.size() - 1).on()).isFalse();
    }

    @Test
    void theStillSignalAloneStopsCountingTwoHoursAfterAnyoneWasTracked() {
        livingRoomWaiting(SHARED_END);
        Instant until = clock.now.plusSeconds(Presence.STILL_ALONE_MAX - Presence.STILL_HOLD);
        while (clock.now.isBefore(until)) {
            radar.still(5, 6);
            clock.pass(1);
            timer.fire();
            assertThat(bulbs.changes.stream().filter(c -> !c.on()).toList()).as("kept on at %s", clock.now).isEmpty();
        }
        clock.pass(Presence.STILL_HOLD);
        radar.still(5, 7);
        timer.fire();
        assertThat(bulbs.changes.get(bulbs.changes.size() - 1).on()).as("something that echoes like a person").isFalse();
    }

    @Test
    void aPersonsWordIsTakenAsReadAndTheLightsFollowAtOnce() {
        Reflex r = reflex("");
        radar.sees(false);
        at(SEAT);
        bulbs.tracks = true;
        told.clear();

        r.told(FloorPlan.Room.KITCHEN);

        assertThat(ons()).containsExactly("Living room", "Kitchen");
        assertThat(offs()).as("the room they are not in goes off at once").containsExactly("Living room");
        assertThat(room(r, "Kitchen").present()).isTrue();
        assertThat(room(r, "Living room").present()).isFalse();
        assertThat(room(r, "Living room").waiting()).as("no wait: there is no doubt to wait out").isFalse();
        assertThat(room(r, "Kitchen").waiting()).isFalse();
        assertThat(r.state().lastAction().did()).as("the kitchen coming on is the last thing done").isEqualTo("on");
        assertThat(told).as("the page is told").hasSize(1);
    }

    @Test
    void theBedroomOrNoneOfThemSwitchesEveryFollowingRoomOff() {
        Reflex r = reflex("");
        radar.sees(false);
        at(KITCHEN);
        bulbs.on = true;

        r.told(FloorPlan.Room.BEDROOM);
        assertThat(offs()).containsExactly("Living room", "Kitchen");
        assertThat(room(r, "Kitchen").present()).isFalse();
        assertThat(room(r, "Living room").present()).isFalse();

        bulbs.on = false;
        r.told(FloorPlan.Room.NONE);
        assertThat(offs()).as("a room already off is left alone").containsExactly("Living room", "Kitchen");
    }

    @Test
    void whatTheTrackerHoldsWhenSomeoneSaysNotInItLightsNothing() {
        // Someone says they are not in the living room: the target still held there must not light it again on
        // the next reading.
        Reflex r = reflex("");
        radar.sees(false);
        at(WELL_INSIDE);
        bulbs.on = true;

        r.told(FloorPlan.Room.NONE);
        bulbs.on = false;
        at(WELL_INSIDE);
        at(SEAT);
        assertThat(ons()).containsExactly("Living room");
        assertThat(room(r, "Living room").present()).isFalse();

        // Someone else coming in still lights it.
        at(2, WELL_INSIDE);
        assertThat(ons()).containsExactly("Living room", "Living room");
    }

    @Test
    void onceWhatWasWaivedLeavesItCanArriveAgain() {
        Reflex r = reflex("");
        radar.sees(false);
        at(WELL_INSIDE);
        r.told(FloorPlan.Room.NONE);
        radar.lost(1);
        at(SEAT);
        assertThat(ons()).containsExactly("Living room", "Living room");
        assertThat(room(r, "Living room").present()).isTrue();
    }

    @Test
    void sayingLivingRoomAtTheSharedEndKeepsTheKitchenOn() {
        // Someone at the living room's kitchen end says "living room": the kitchen must not go off.
        Reflex r = reflex("");
        radar.sees(false);
        at(SHARED_END);
        bulbs.tracks = true;
        r.told(FloorPlan.Room.LIVING_ROOM);
        assertThat(offs()).as("the kitchen end lights both rooms").isEmpty();
        assertThat(room(r, "Kitchen").present()).isTrue();
        assertThat(room(r, "Kitchen").waiting()).isFalse();

        at(SHARED_END);
        assertThat(offs()).as("still at the shared end: nothing was waived").isEmpty();
        at(SEAT);
        assertThat(room(r, "Kitchen").waiting()).as("leaving the shared end empties the kitchen as usual").isTrue();
    }

    @Test
    void sayingLivingRoomAwayFromTheSharedEndStillSwitchesTheKitchenOff() {
        Reflex r = reflex("");
        radar.sees(false);
        at(KITCHEN);
        at(SEAT);
        bulbs.on = true;
        r.told(FloorPlan.Room.LIVING_ROOM);
        assertThat(offs()).containsExactly("Kitchen");
        assertThat(room(r, "Kitchen").present()).isFalse();
    }

    @Test
    void aPersonsWordCountsEvenWhenTheSensorSeesNobody() {
        Reflex r = reflex("");
        radar.sees(false);

        r.told(FloorPlan.Room.LIVING_ROOM);

        assertThat(ons()).containsExactly("Living room");
        assertThat(room(r, "Living room").present()).isTrue();
        assertThat(room(r, "Living room").since()).isEqualTo(clock.instant());
    }

    @Test
    void theSensorCarriesOnFromAPersonsWord() {
        Reflex r = reflex("");
        radar.sees(false);
        at(SEAT);
        bulbs.tracks = true;
        r.told(FloorPlan.Room.KITCHEN);

        at(KITCHEN);
        at(SEAT);

        assertThat(ons()).as("seen back in the living room, it comes on again").containsExactly("Living room", "Kitchen", "Living room");
        assertThat(room(r, "Living room").present()).isTrue();
    }

    @Test
    void aRoomNotFollowingTheSensorIsNotedButLeftAlone() {
        Reflex r = reflex("");
        r.apply(new Reflex.Request("Kitchen", false, null));
        radar.sees(false);
        at(SEAT);

        r.told(FloorPlan.Room.KITCHEN);

        assertThat(room(r, "Kitchen").present()).isTrue();
        assertThat(ons()).doesNotContain("Kitchen");
    }

    @Test
    void aFullTrackerDoesNotEmptyARoomWhosePersonVanishes() {
        Reflex r = reflex("");
        bulbs.tracks = true;
        radar.sees(false);
        at(1, SEAT);
        at(2, KITCHEN);
        at(3, KITCHEN);
        assertThat(ons()).containsExactly("Living room", "Kitchen");
        // The tracker swaps the living room's slot for a third person in the kitchen: all three held, none in the living
        // room, which may still hold the one it has no slot for.
        at(1, KITCHEN);
        assertThat(room(r, "Living room").present()).as("held while the tracker is full").isTrue();
        assertThat(room(r, "Living room").waiting()).isFalse();
        // A slot is free again and still nobody is in the living room: empty from now on.
        radar.lost(3);
        assertThat(room(r, "Living room").present()).isFalse();
        assertThat(room(r, "Living room").waiting()).isTrue();
        assertThat(timer.seconds).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(offs()).containsExactly("Living room");
    }

    @Test
    void aWaitThatRunsOutWhileTheTrackerIsFullHoldsTheRoomUntilASlotIsFree() {
        Reflex r = reflex("");
        bulbs.on = true;
        radar.sees(false);
        at(1, SEAT);
        // The living room's person walks to the kitchen: the living room counts down, then two more come in.
        at(1, KITCHEN);
        assertThat(room(r, "Living room").waiting()).isTrue();
        at(2, KITCHEN);
        at(3, KITCHEN);
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(offs()).as("held: a full tracker cannot vouch for the room").isEmpty();
        assertThat(room(r, "Living room").keptOn()).isEqualTo(Reflex.FULL);
        assertThat(room(r, "Living room").waiting()).isFalse();
        // A slot is free again with nobody seen in the living room: the wait runs once more from the start.
        radar.lost(2);
        assertThat(room(r, "Living room").keptOn()).isNull();
        assertThat(room(r, "Living room").waiting()).isTrue();
        assertThat(timer.seconds).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(offs()).containsExactly("Living room");
    }

    @Test
    void someoneSeenInAHeldRoomLightsItAgain() {
        Reflex r = reflex("");
        radar.sees(false);
        at(1, SEAT);
        at(1, KITCHEN);
        at(2, KITCHEN);
        at(3, KITCHEN);
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(room(r, "Living room").keptOn()).isEqualTo(Reflex.FULL);
        // Its bulbs never came on: known once they have had the time to say so.
        clock.pass(15);
        at(2, SEAT);
        assertThat(ons()).containsExactly("Living room", "Kitchen", "Living room");
        assertThat(room(r, "Living room").present()).isTrue();
        assertThat(room(r, "Living room").keptOn()).isNull();
    }
}
