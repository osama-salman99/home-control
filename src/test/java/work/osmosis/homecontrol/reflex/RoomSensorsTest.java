package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;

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
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.lights.LightLog;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.Sensors;

/** The lights rule in a home with a sensor in every room, each hanging in a corner of its own. */
class RoomSensorsTest {

    static final int LIVING = 3, COOKING = 2, SLEEPING = 1;
    static final Map<Integer, Placement> PLACES = Map.of(
            LIVING, new Placement(0.5, 0.5, 2.3, 50),
            COOKING, new Placement(0.6, 8.4, 2.2, -45),
            SLEEPING, new Placement(9.4, 0.6, 2.3, 130));

    static final double[] SEAT = {1.5, 2.0}, STEP_FROM_SEAT = {1.5, 2.6}, COUNTER = {2.0, 7.6}, STEP_FROM_COUNTER = {2.2, 7.0},
            BED = {7.5, 3.5}, STEP_FROM_BED = {7.5, 2.9};
    /** Each side of the line between the living room and the kitchen, closer to it than two sensors agree. */
    static final double[] SHORT_OF_THE_LINE = {2.0, 5.8}, PAST_THE_LINE = {2.0, 6.1};

    final ReflexTest.HandClock clock = new ReflexTest.HandClock();
    final ReflexTest.FakeLights bulbs = new ReflexTest.FakeLights();
    final ReflexTest.HandTimer timer = new ReflexTest.HandTimer();
    final Map<Integer, ReflexTest.FakeSensor> radars = new TreeMap<>();
    Lights lights;
    Reflex rule;

    @BeforeEach
    void start(@TempDir Path dir) {
        lights = new Lights(bulbs, new LightLog(bulbs, dir.resolve("lights-history.jsonl"), clock::instant), 30, 10);
        bulbs.tracks = true;
        PLACES.keySet().forEach(n -> radars.put(n, new ReflexTest.FakeSensor()));
        rule = new Reflex(new Sensors(radars.get(LIVING)), new Reflex.Eyes() {
            @Override
            public List<Integer> numbers() {
                return List.copyOf(radars.keySet());
            }

            @Override
            public Reading reading(int number) {
                return radars.get(number).sensor();
            }

            @Override
            public Placement placement(int number) {
                return PLACES.get(number);
            }

            @Override
            public Integer in(FloorPlan.Room room) {
                return switch (room) {
                    case LIVING_ROOM -> LIVING;
                    case KITCHEN -> COOKING;
                    case BEDROOM -> SLEEPING;
                    default -> null;
                };
            }

            @Override
            public void watch(IntConsumer onReading) {
                radars.forEach((n, r) -> r.watch(() -> onReading.accept(n)));
            }
        }, lights, new ObjectMapper(), "", timer, clock);
        rule.settle = 0;
        radars.values().forEach(r -> r.sees(false));
    }

    @AfterEach
    void stop() {
        timer.shutdownNow();
    }

    /** A sensor's tracker has someone at a spot on the floor. */
    void sees(int sensor, double[] spot) {
        sees(sensor, 1, spot);
    }

    void sees(int sensor, int slot, double[] spot) {
        double[] t = ReflexTest.tracker(PLACES.get(sensor), spot);
        radars.get(sensor).at(slot, (int) Math.round(-t[0] * 1000), (int) Math.round(t[1] * 1000));
    }

    /** A sensor's tracker has someone walking, a reading at each spot. */
    void walks(int sensor, double[]... spots) {
        for (double[] s : spots) {
            sees(sensor, s);
            clock.now = clock.now.plusMillis(100);
        }
    }

    /** Someone still, as the range radar of the sensor they are near feels them: at two gates side by side. */
    void still(int sensor) {
        radars.get(sensor).say("sensor/ld2412_g03_still_energy/state", 60);
        radars.get(sensor).still(4, 40);
    }

    void nobodyStill(int sensor) {
        radars.get(sensor).say("sensor/ld2412_g03_still_energy/state", 2);
        radars.get(sensor).still(4, 2);
    }

    List<String> switched(boolean on) {
        List<String> rooms = new ArrayList<>();
        for (int i = 0; i < bulbs.sent.size(); i++) {
            if (Boolean.valueOf(on).equals(bulbs.changes.get(i).on())) {
                rooms.add(bulbs.sent.get(i));
            }
        }
        return rooms;
    }

    Reflex.Where room(String name) {
        return rule.state().rooms().get(name);
    }

    @Test
    void theKitchensOwnSensorLightsItWithNothingSeenByTheLivingRooms() {
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        assertThat(switched(true)).containsExactly("Kitchen");
        assertThat(room("Kitchen").present()).isTrue();
    }

    /** No margin for someone walking: the reading that puts them past the line is the one that lights the room. */
    @Test
    void walkingOverTheLineLightsTheRoomAtOnce() {
        walks(COOKING, new double[] {2.0, 4.4}, new double[] {2.0, 4.8});
        assertThat(switched(true)).as("not in the kitchen nor in the end it shares").isEmpty();
        walks(LIVING, new double[] {2.0, 6.7}, new double[] {2.0, 6.3}, SHORT_OF_THE_LINE);
        assertThat(switched(true)).containsExactly("Living room");
    }

    /** Standing at the line, a position wanders over it by itself. */
    @Test
    void standingAtTheLineLightsNothing() {
        walks(LIVING, PAST_THE_LINE, new double[] {2.0, 6.05}, new double[] {2.0, 5.95}, new double[] {2.05, 5.9});
        assertThat(switched(true)).isEmpty();
    }

    @Test
    void anotherRoomsSensorAloneLightsNothing() {
        walks(LIVING, STEP_FROM_COUNTER, COUNTER, STEP_FROM_COUNTER);
        assertThat(switched(true)).as("the kitchen's own sensor answers, and has nobody").isEmpty();
        assertThat(room("Kitchen").present()).isFalse();
    }

    @Test
    void anotherRoomsSensorLightsARoomWhoseOwnDoesNotAnswer() {
        radars.get(COOKING).offline();
        assertThat(room("Kitchen").sensorOnline()).isFalse();
        sees(LIVING, COUNTER);
        assertThat(switched(true)).as("one sighting that has not moved").isEmpty();
        walks(LIVING, STEP_FROM_COUNTER);
        assertThat(switched(true)).containsExactly("Kitchen");
    }

    /** What a tracker leaves behind where someone walked away: a position that never changes. */
    @Test
    void aPositionThatNeverChangesLightsNothing() {
        for (int i = 0; i < 20; i++) {
            walks(COOKING, COUNTER);
        }
        assertThat(switched(true)).isEmpty();
        assertThat(room("Kitchen").present()).isFalse();
    }

    @Test
    void twoSensorsWithSomeoneInTheRoomLightItWithoutAStep() {
        sees(COOKING, COUNTER);
        walks(LIVING, new double[] {2.3, 7.5}, new double[] {2.3, 7.4});
        assertThat(switched(true)).containsExactly("Kitchen");
    }

    /** The bedroom's sensor has them in the bedroom, the living room's a step through the wall: they are in the bedroom. */
    @Test
    void someoneAnotherSensorHasNextToThemOutsideTheRoomDoesNotLightIt() {
        walks(SLEEPING, new double[] {5.8, 4.6}, new double[] {5.8, 4.2});
        walks(LIVING, new double[] {5.3, 4.8}, new double[] {5.3, 4.2});
        assertThat(switched(true)).isEmpty();
        walks(LIVING, new double[] {4.5, 4.2}, new double[] {3.5, 4.2}, new double[] {2.9, 4.2});
        assertThat(switched(true)).as("well inside, far from the one in the bedroom").containsExactly("Living room");
    }

    /** One half of a position arrives without the other: no walk of two metres. */
    @Test
    void halfAPositionThatJumpsIsNotTakenAtItsWord() {
        walks(COOKING, new double[] {2.0, 4.4}, new double[] {2.0, 4.6});
        double[] t = ReflexTest.tracker(PLACES.get(COOKING), COUNTER);
        ReflexTest.FakeSensor r = radars.get(COOKING);
        r.say("sensor/ld2450_target-1_y/state", (int) Math.round(t[1] * 1000));
        r.watchers.forEach(Runnable::run);
        assertThat(switched(true)).isEmpty();
        assertThat(room("Kitchen").present()).isFalse();
    }

    @Test
    void goingToTheKitchenStartsTheLivingRoomsWait() {
        walks(LIVING, STEP_FROM_SEAT, SEAT);
        radars.get(LIVING).lost();
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        assertThat(room("Living room").present()).isFalse();
        assertThat(room("Living room").waiting()).isTrue();
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        still(LIVING);
        timer.fire();
        assertThat(switched(false)).as("they are in the kitchen, whatever the living room's radar feels").containsExactly("Living room");
        assertThat(room("Kitchen").present()).isTrue();
    }

    /** Each room is held by its own radar: someone sitting still in the kitchen, whom every tracker lost. */
    @Test
    void someoneStillIsHeldByTheirOwnRoomsRadar() {
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        radars.get(COOKING).lost();
        for (int i = 0; i < 10; i++) {
            still(COOKING);
            clock.pass(20);
            timer.fire();
        }
        assertThat(switched(false)).isEmpty();
        assertThat(room("Kitchen").keptOn()).isEqualTo(Reflex.STILL);
        nobodyStill(COOKING);
        clock.pass(Reflex.STILL_HOLD);
        timer.fire();
        assertThat(switched(false)).containsExactly("Kitchen");
    }

    /** The gate nearest the sensor goes on echoing for close to a minute after someone went out of the front door. */
    @Test
    void oneGateEchoingAloneHoldsNothing() {
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        radars.get(COOKING).lost();
        for (int i = 0; i < Reflex.DEFAULT_OFF_AFTER; i++) {
            radars.get(COOKING).still(2, 100);
            clock.pass(1);
        }
        timer.fire();
        assertThat(switched(false)).containsExactly("Kitchen");
    }

    /** Switched off by hand, sat still, lost by the tracker and found again: the light stays off. */
    @Test
    void aRoomSwitchedOffByHandStaysOffWhenItsPersonIsLostAndFound() {
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        lights.apply(new Lights.Request("Kitchen", "room", false, null, null, null, null), LightLog.Source.page("iPhone"));
        radars.get(COOKING).lost();
        for (int i = 0; i < 5; i++) {
            still(COOKING);
            clock.pass(20);
            timer.fire();
        }
        assertThat(room("Kitchen").present()).isFalse();
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        assertThat(switched(true)).containsExactly("Kitchen");
        assertThat(room("Kitchen").present()).isTrue();
    }

    /** However short the wait is set, someone who just stopped walking has a while for the radar to feel them still. */
    @Test
    void aShortWaitDoesNotSwitchOffSomeoneTheTrackerJustLost() {
        rule.apply(new Reflex.Request(null, null, 1));
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        radars.get(COOKING).lost();
        assertThat(timer.seconds).isEqualTo(Reflex.LOST_WAIT);
        walks(LIVING, STEP_FROM_SEAT, SEAT);
        assertThat(timer.seconds).as("seen walking in the living room: the wait as it is set").isLessThanOrEqualTo(1);
    }

    /** A sensor that stops answering leaves its room as it is until someone is seen elsewhere. */
    @Test
    void aRoomWhoseSensorGoesQuietStaysOnUntilTheyAreSeenElsewhere() {
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        radars.get(COOKING).offline();
        radars.get(LIVING).sees(false);
        assertThat(room("Kitchen").present()).isTrue();
        assertThat(room("Kitchen").waiting()).isFalse();
        walks(LIVING, STEP_FROM_SEAT, SEAT);
        assertThat(room("Kitchen").present()).isFalse();
        assertThat(room("Kitchen").waiting()).isTrue();
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(switched(false)).containsExactly("Kitchen");
    }

    @Test
    void theStateNamesEveryRoomWithItsSensor() {
        Reflex.State s = rule.state();
        assertThat(s.rooms().keySet()).containsExactly("Living room", "Kitchen", "Bedroom");
        assertThat(s.auto()).containsExactly(Map.entry("Living room", true), Map.entry("Kitchen", true), Map.entry("Bedroom", false));
        assertThat(s.rooms().values().stream().map(Reflex.Where::sensor)).containsExactly(LIVING, COOKING, SLEEPING);
        assertThat(s.rooms().values().stream().allMatch(Reflex.Where::sensorOnline)).isTrue();
    }

    @Test
    void theBedroomIsKnownButItsLightsAreLeftAlone() {
        walks(SLEEPING, STEP_FROM_BED, BED);
        assertThat(room("Bedroom").present()).isTrue();
        rule.told(FloorPlan.Room.BEDROOM);
        assertThat(room("Bedroom").present()).isTrue();
        assertThat(bulbs.sent).isEmpty();
    }
}
