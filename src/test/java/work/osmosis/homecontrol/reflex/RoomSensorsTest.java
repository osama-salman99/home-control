package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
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
import work.osmosis.homecontrol.home.ExampleHome;
import work.osmosis.homecontrol.lights.House;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.LightLog;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.sensor.Reading;

/** The lights rule in a home with a sensor in every room, each hanging in a corner of its own. */
class RoomSensorsTest {

    static final int LIVING = 3, COOKING = 2, SLEEPING = 1;
    /** One more, in no room of its own, that sees the bed from the other side: only there when a test hangs it. */
    static final int HALLWAY = 4;
    static final Placement BY_THE_DOOR = new Placement(9.4, 5.6, 2.3, -130);
    static final Map<Integer, Placement> PLACES = Map.of(
            LIVING, new Placement(0.5, 0.5, 2.3, 50),
            COOKING, new Placement(0.6, 8.4, 2.2, -45),
            SLEEPING, new Placement(9.4, 0.6, 2.3, 130));

    static final double[] SEAT = {1.5, 2.0}, STEP_FROM_SEAT = {1.5, 2.6}, COUNTER = {2.0, 7.6}, STEP_FROM_COUNTER = {2.2, 7.0},
            BED = {7.5, 3.5}, STEP_FROM_BED = {7.5, 2.9};
    /** Each side of the line between the living room and the kitchen, closer to it than two sensors agree. */
    static final double[] SHORT_OF_THE_LINE = {2.0, 5.8}, PAST_THE_LINE = {2.0, 6.1};

    final ReflexTest.HandClock clock = new ReflexTest.HandClock();
    /** The living room, the kitchen and a bulb in the bedroom. */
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
    final ReflexTest.HandTimer timer = new ReflexTest.HandTimer(clock);
    final Map<Integer, ReflexTest.FakeSensor> radars = new TreeMap<>();
    Lights lights;
    Presence home;
    Reflex rule;

    @BeforeEach
    void start(@TempDir Path dir) {
        lights = new Lights(bulbs, new LightLog(bulbs, dir.resolve("lights-history.jsonl"), clock::instant), 1000, 10).by(() -> clock.now.toEpochMilli());
        bulbs.tracks = true;
        PLACES.keySet().forEach(n -> radars.put(n, new ReflexTest.FakeSensor()));
        home = new Presence(new Presence.Eyes() {
            @Override
            public List<Integer> numbers() {
                return List.copyOf(radars.keySet());
            }

            @Override
            public Reading reading(int number) {
                // Heard by the test's own clock, so people are followed through its seconds, not the few real milliseconds.
                Reading r = radars.get(number).sensor();
                return r == null || r.heardAt() == null ? r : new Reading(r.online(), clock.now, r.tracker(), r.range(), r.air());
            }

            @Override
            public Placement placement(int number) {
                return place(number);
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
        }, null, clock);
        home.settle = 0;
        rule = new Reflex(home, lights, new ObjectMapper(), "", timer, clock);
        radars.values().forEach(r -> r.sees(false));
    }

    @AfterEach
    void stop() {
        timer.shutdownNow();
    }

    static Placement place(int sensor) {
        return sensor == HALLWAY ? BY_THE_DOOR : PLACES.get(sensor);
    }

    /** A sensor's tracker has someone at a spot on the floor. */
    void sees(int sensor, double[] spot) {
        sees(sensor, 1, spot);
    }

    void sees(int sensor, int slot, double[] spot) {
        double[] t = ReflexTest.tracker(place(sensor), spot);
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
        assertThat(room("Kitchen").watch().sensorOnline()).isFalse();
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

    /**
     * Walking along the line: the living room's own sensor puts them a step into the kitchen, the others just short of
     * it, in the end of the living room the kitchen shares. They come into the kitchen once, not at every reading, and
     * the living room, which they only pass, is not come into at all.
     */
    @Test
    void someoneWalkingAlongTheLineComesInOnce() {
        for (int i = 0; i < 24; i++) {
            double x = 1.2 + i * 0.1;
            sees(COOKING, new double[] {x, 5.75});
            sees(SLEEPING, new double[] {x, 5.75});
            sees(LIVING, new double[] {x, 6.35});
            clock.now = clock.now.plusMillis(100);
        }
        Presence.InRoom kitchen = home.now().rooms().get(FloorPlan.Room.KITCHEN), living = home.now().rooms().get(FloorPlan.Room.LIVING_ROOM);
        assertThat(kitchen.is()).isEqualTo(Presence.Is.SOMEONE);
        assertThat(kitchen.came()).isEqualTo(1);
        assertThat(living.is()).isNotEqualTo(Presence.Is.SOMEONE);
        assertThat(living.came()).isZero();
    }

    /** A tracker now and then makes up someone walking through an empty room; the range radar beside it feels nothing. */
    @Test
    void someoneOnlyOneTrackerSeesAndItsRangeRadarDoesNotFeelLightsNothing() {
        ReflexTest.FakeSensor r = radars.get(COOKING);
        for (int gate = 0; gate < 14; gate++) {
            r.say(String.format("sensor/ld2412_g%02d_still_energy/state", gate), 6);
            r.say(String.format("sensor/ld2412_g%02d_move_energy/state", gate), 3);
        }
        clock.pass(3);
        walks(COOKING, STEP_FROM_COUNTER, new double[] {2.1, 7.2}, new double[] {2.1, 7.4}, COUNTER);
        assertThat(switched(true)).isEmpty();
        assertThat(room("Kitchen").present()).isFalse();
        // A person: the same walk, felt.
        r.say("sensor/ld2412_g04_move_energy/state", 30);
        walks(COOKING, new double[] {2.1, 7.8});
        assertThat(switched(true)).containsExactly("Kitchen");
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

    /** Doors of the example home that lead out of every sensor's sight: the bathroom's, in the kitchen's side wall, and the front door. */
    static final double[] BATHROOM_DOOR = {4.0, 6.5, 4.0, 7.4}, FRONT_DOOR = {2.5, 8.7, 3.4, 8.7};
    static final double[] BY_THE_BATHROOM_DOOR = {3.4, 7.0}, STEP_FROM_THE_BATHROOM_DOOR = {2.9, 7.3};

    /** Someone stands in the kitchen for longer than a target a tracker makes up lasts, and then so still that its tracker drops them. */
    void stoodUntilLost(double[] stepFrom, double[] spot) {
        walks(COOKING, stepFrom, spot);
        clock.pass(Presence.BRIEF);
        walks(COOKING, stepFrom, spot);
        radars.get(COOKING).lost();
    }

    /** No radar feels anyone in the kitchen for some seconds, every wait running out when it is due. */
    void kitchenUnfelt(int seconds) {
        for (int i = 0; i < seconds; i += 10) {
            clock.pass(10);
            nobodyStill(COOKING);
            timer.fireDue();
        }
    }

    Presence.Is kitchen() {
        return home.now().rooms().get(FloorPlan.Room.KITCHEN).is();
    }

    /**
     * Standing at the counter so still that the tracker drops them and the range radar feels an empty room, for minutes
     * on end. Nobody was seen walking to a door: they are there.
     */
    @Test
    void someoneLostAwayFromEveryWayOutKeepsTheirRoomLitWhileNoRadarFeelsThem() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        stoodUntilLost(STEP_FROM_COUNTER, COUNTER);
        kitchenUnfelt(300);
        assertThat(switched(false)).isEmpty();
        assertThat(kitchen()).isEqualTo(Presence.Is.SOMEONE);
    }

    /** The page counts down to {@code offAt}: nobody sitting, standing or lying still in a room is told its lights go off. */
    @Test
    void noRoomSaysItsLightsGoOffWhileSomeoneIsStillInIt() {
        bedroomFollows();
        Map<String, List<Instant>> told = new TreeMap<>();
        rule.listen(() -> rule.state().rooms().forEach((name, w) -> told.computeIfAbsent(name, n -> new ArrayList<>()).add(w.offAt())));
        stillOutOfSight(LIVING, "Living room", told, STEP_FROM_SEAT, SEAT);
        stillOutOfSight(COOKING, "Kitchen", told, STEP_FROM_COUNTER, COUNTER);
        stillOutOfSight(SLEEPING, "Bedroom", told, new double[] {5.2, 2.8}, new double[] {6.4, 2.9}, STEP_FROM_BED, BED);
    }

    void stillOutOfSight(int sensor, String room, Map<String, List<Instant>> told, double[]... spots) {
        walks(sensor, spots);
        clock.pass(Presence.BRIEF);
        sees(sensor, spots[spots.length - 1]);
        bulbs.sent.clear();
        bulbs.changes.clear();
        told.clear();
        radars.get(sensor).lost();
        for (int i = 0; i < 60; i++) {
            if (i % 5 == 0) {
                still(sensor);
            }
            assertThat(room(room).offAt()).as("%s, %s s out of sight", room, i).isNull();
            clock.pass(1);
            timer.fireDue();
        }
        assertThat(room(room).is()).isEqualTo("SOMEONE");
        assertThat(switched(false)).doesNotContain(room);
        assertThat(told.get(room)).as("told of the %s", room).containsOnlyNulls();
        // On to the next room: this one is empty.
        rule.told(sensor == LIVING ? FloorPlan.Room.KITCHEN : FloorPlan.Room.LIVING_ROOM);
        nobodyStill(sensor);
    }

    /** Walked out of, a room says when its lights go off, and that is when they do. */
    @Test
    void aRoomWalkedOutOfGoesDarkWhenItSaysItWill() {
        List<Instant> told = new ArrayList<>();
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        clock.pass(Presence.BRIEF);
        rule.listen(() -> told.add(room("Kitchen").offAt()));
        walks(COOKING, STEP_FROM_COUNTER, new double[] {2.1, 6.4}, new double[] {2.0, 5.8}, new double[] {2.0, 5.2}, new double[] {2.0, 4.6});
        radars.get(COOKING).lost();
        walks(LIVING, new double[] {2.0, 4.4}, new double[] {1.8, 3.8}, STEP_FROM_SEAT, SEAT);
        assertThat(told).as("the page was told").isNotEmpty();
        Instant off = told.get(told.size() - 1);
        assertThat(off).isAfter(clock.now);
        while (switched(false).isEmpty() && clock.now.isBefore(off.plusSeconds(5))) {
            clock.now = clock.now.plusMillis(100);
            timer.fireDue();
        }
        assertThat(switched(false)).containsExactly("Kitchen");
        assertThat(Duration.between(off, clock.now)).isLessThanOrEqualTo(Duration.ofMillis(100)).isGreaterThanOrEqualTo(Duration.ZERO);
    }

    /** Lost a step from a door that leads out of sight they may have gone through it: the wait, as ever. */
    @Test
    void someoneLostBesideAWayOutIsWaitedForAsEver() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        stoodUntilLost(STEP_FROM_THE_BATHROOM_DOOR, BY_THE_BATHROOM_DOOR);
        kitchenUnfelt(Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 10);
        assertThat(switched(false)).containsExactly("Kitchen");
    }

    /**
     * Someone went out of the front door, and the tracker's target slid on to the table with no speed of its own and stood
     * there: seen live in fifteen minutes of light for nobody. They were last alive at the door.
     */
    @Test
    void whatATrackerKeepsAfterSomeoneWentOutOfTheDoorHoldsNoLight() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        clock.pass(Presence.BRIEF);
        for (double[] s : new double[][] {{2.2, 7.8}, {2.4, 8.0}, {2.6, 8.2}, {2.8, 8.4}}) {
            radars.get(COOKING).say("sensor/ld2450_target-1_speed/state", 400);
            sees(COOKING, s);
            clock.now = clock.now.plusMillis(100);
        }
        radars.get(COOKING).say("sensor/ld2450_target-1_speed/state", 0);
        walks(COOKING, new double[] {2.6, 8.1}, new double[] {2.4, 7.8}, new double[] {2.2, 7.5}, new double[] {2.0, 7.2});
        clock.pass(20);
        radars.get(COOKING).lost();
        kitchenUnfelt(Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 20);
        assertThat(switched(false)).containsExactly("Kitchen");
    }

    /** A home whose file names no ways out keeps nobody this way. */
    @Test
    void withNoWaysOutOnThePlanSomeoneLostIsWaitedForAsEver() {
        stoodUntilLost(STEP_FROM_COUNTER, COUNTER);
        kitchenUnfelt(Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 10);
        assertThat(switched(false)).containsExactly("Kitchen");
    }

    /** Whoever is seen walking in another room since is them, or leaves it unknown who is where: no keeping the kitchen for that. */
    @Test
    void someoneLostIsNotKeptOnceAnyoneWalksElsewhere() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        stoodUntilLost(STEP_FROM_COUNTER, COUNTER);
        kitchenUnfelt(120);
        assertThat(switched(false)).isEmpty();
        clock.pass(1);
        walks(LIVING, STEP_FROM_SEAT, SEAT);
        kitchenUnfelt(Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 10);
        assertThat(switched(false)).contains("Kitchen");
    }

    /** A tracker made someone up for a second in the middle of the kitchen: nobody to keep. */
    @Test
    void someoneSeenForASecondOnlyIsNotKept() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        radars.get(COOKING).lost();
        kitchenUnfelt(Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 10);
        assertThat(switched(false)).containsExactly("Kitchen");
    }

    /**
     * Measured: someone walks in from the living room, is at the counter within three seconds and stands still there. Every
     * tracker drops them at once and no radar feels them for 17 s. Two trackers followed them in: nothing one of them made up.
     */
    @Test
    void someoneTwoTrackersFollowedInIsKeptHoweverSoonTheyWereLost() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        for (double[] s : new double[][] {STEP_FROM_COUNTER, {2.1, 7.3}, COUNTER}) {
            sees(LIVING, s);
            walks(COOKING, s);
        }
        radars.get(LIVING).lost();
        radars.get(COOKING).lost();
        kitchenUnfelt(300);
        assertThat(switched(false)).isEmpty();
        assertThat(kitchen()).isEqualTo(Presence.Is.SOMEONE);
    }

    /** The same walk, lost as soon, with the kitchen's range radar saying someone is there: no tracker made them up either. */
    @Test
    void someoneTheRangeRadarFeltComingInIsKeptHoweverSoonTheyWereLost() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        radars.get(COOKING).range(true);
        walks(COOKING, STEP_FROM_COUNTER, new double[] {2.1, 7.3}, COUNTER);
        radars.get(COOKING).range(false);
        radars.get(COOKING).lost();
        kitchenUnfelt(300);
        assertThat(switched(false)).isEmpty();
        assertThat(kitchen()).isEqualTo(Presence.Is.SOMEONE);
    }

    /** The day a tracker does miss someone walking out, the room is not kept for good. */
    @Test
    void someoneLostIsNotKeptForEver() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        stoodUntilLost(STEP_FROM_COUNTER, COUNTER);
        kitchenUnfelt(Presence.STAYS_MAX - 60);
        assertThat(switched(false)).isEmpty();
        kitchenUnfelt(60 + Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 10);
        assertThat(switched(false)).containsExactly("Kitchen");
    }

    /**
     * The room gave up someone nobody saw leave, and its tracker has someone moving where they were lost: them, moving
     * again, and lit at once. Anyone turning up in the middle of a room otherwise has to come a good step first.
     */
    @Test
    void someoneGivenUpWhoMovesAgainWhereTheyWereLostLightsTheRoomAtOnce() {
        stoodUntilLost(STEP_FROM_COUNTER, COUNTER);
        kitchenUnfelt(Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 10);
        assertThat(switched(false)).containsExactly("Kitchen");
        sees(COOKING, COUNTER);
        clock.now = clock.now.plusMillis(200);
        sees(COOKING, new double[] {COUNTER[0] + 0.1, COUNTER[1]});
        assertThat(switched(true)).containsExactly("Kitchen", "Kitchen");
    }

    /**
     * Given up after hours where nobody gets away unseen, they are there all the same: the first the tracker has of them
     * near that spot, moving or not, is them.
     */
    @Test
    void someoneGivenUpWhereNobodyGetsAwayUnseenIsBackAtTheFirstSightOfThem() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        stoodUntilLost(STEP_FROM_COUNTER, COUNTER);
        kitchenUnfelt(Presence.STAYS_MAX + Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 60);
        assertThat(switched(false)).containsExactly("Kitchen");
        // They stir, which the range radar feels, and the tracker has them again, standing.
        still(COOKING);
        double[] there = {COUNTER[0] + 0.3, COUNTER[1] - 0.7};
        sees(COOKING, there);
        clock.now = clock.now.plusMillis(100);
        sees(COOKING, there);
        assertThat(switched(true)).containsExactly("Kitchen", "Kitchen");
    }

    /** Where the plan names no ways out, a sight of someone standing there is anybody's echo: it lights nothing. */
    @Test
    void aStandingTargetWhereSomeoneWasLostLightsNothingWhereThePlanNamesNoWaysOut() {
        stoodUntilLost(STEP_FROM_COUNTER, COUNTER);
        kitchenUnfelt(Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 10);
        still(COOKING);
        double[] there = {COUNTER[0] + 0.3, COUNTER[1] - 0.7};
        sees(COOKING, there);
        clock.now = clock.now.plusMillis(100);
        sees(COOKING, there);
        clock.pass(2);
        still(COOKING);
        assertThat(switched(true)).containsExactly("Kitchen");
    }

    /** The same shuffle two metres from where they were lost is anybody: it waits to be believed, as ever. */
    @Test
    void someoneTurningUpAwayFromWhereTheyWereLostWaitsToBeBelieved() {
        stoodUntilLost(STEP_FROM_COUNTER, COUNTER);
        kitchenUnfelt(Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 10);
        double[] away = {COUNTER[0] - 0.4, COUNTER[1] - 1.5 + 2.6};
        sees(COOKING, away);
        clock.now = clock.now.plusMillis(200);
        sees(COOKING, new double[] {away[0] + 0.1, away[1]});
        assertThat(switched(true)).containsExactly("Kitchen");
    }

    /** Once they were seen walking in another room, a shuffle where they were lost is no longer them for certain. */
    @Test
    void whereSomeoneWasLostIsForgottenOnceAnyoneWalksElsewhere() {
        stoodUntilLost(STEP_FROM_COUNTER, COUNTER);
        kitchenUnfelt(Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 10);
        walks(LIVING, STEP_FROM_SEAT, SEAT);
        radars.get(LIVING).lost();
        clock.pass(5);
        sees(COOKING, COUNTER);
        clock.now = clock.now.plusMillis(200);
        sees(COOKING, new double[] {COUNTER[0] + 0.1, COUNTER[1]});
        assertThat(switched(true)).as("the kitchen is not lit a second time yet").containsOnlyOnce("Kitchen");
    }

    /**
     * Out of the kitchen across the living room's end it shares, along it and back, as on the way past to a door there:
     * never heading for the living room's own floor, and the living room stays dark.
     */
    @Test
    void someoneOnlyPassingTheEndTheKitchenSharesDoesNotLightTheLivingRoom() {
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        double x = 1.0, z = 6.6;
        for (; z > 5.5; x += 0.15, z -= 0.05) {
            bothSee(LIVING, COOKING, new double[] {x, z});
        }
        for (int i = 0; i < 5; i++, x += 0.15) {
            bothSee(LIVING, COOKING, new double[] {x, z});
        }
        for (; z < 6.6; x -= 0.15, z += 0.05) {
            bothSee(LIVING, COOKING, new double[] {x, z});
        }
        assertThat(switched(true)).containsExactly("Kitchen");
        assertThat(home.now().rooms().get(FloorPlan.Room.LIVING_ROOM).came()).isZero();
    }

    /** Heading on into the living room from there lights it before they are on its own floor. */
    @Test
    void someoneHeadingIntoTheLivingRoomFromTheSharedEndLightsItOnTheWay() {
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        double z = 6.9;
        for (; switched(true).size() < 2 && z > 4.0; z -= 0.15) {
            bothSee(LIVING, COOKING, new double[] {3.0, z});
        }
        assertThat(switched(true)).containsExactly("Kitchen", "Living room");
        assertThat(z).as("still in the end the kitchen shares").isGreaterThan(FloorPlan.sharedFrom());
    }

    /** Out of the bedroom's door, across the end the kitchen shares and on into the living room: never bound for the kitchen. */
    static final double[][] PAST_THE_KITCHEN = {{5.0, 5.4}, {4.85, 5.45}, {4.7, 5.5}, {4.55, 5.5}, {4.4, 5.5}, {4.25, 5.45}, {4.1, 5.4},
            {3.95, 5.3}, {3.8, 5.2}, {3.7, 5.1}, {3.6, 5.0}, {3.5, 4.85}, {3.4, 4.7}, {3.3, 4.5}, {3.2, 4.3}, {3.1, 4.1}, {3.0, 3.9}};

    @Test
    void someoneOnlyPassingTheEndTheKitchenSharesDoesNotLightTheKitchen() {
        bothSee(COOKING, LIVING, PAST_THE_KITCHEN);
        assertThat(switched(true)).containsExactly("Living room");
        assertThat(home.now().rooms().get(FloorPlan.Room.KITCHEN).came()).isZero();
        List<double[]> back = new ArrayList<>(List.of(PAST_THE_KITCHEN));
        java.util.Collections.reverse(back);
        bothSee(COOKING, LIVING, back.toArray(double[][]::new));
        assertThat(switched(true)).as("nor on the way back").containsExactly("Living room");
    }

    /** The same way out of the bedroom, but on into the kitchen: lit before they are on its own floor. */
    @Test
    void someoneHeadingIntoTheKitchenFromTheSharedEndLightsItOnTheWay() {
        double z = 5.1;
        for (; switched(true).isEmpty() && z < 6.0; z += 0.12) {
            bothSee(COOKING, LIVING, new double[] {3.0, z});
        }
        assertThat(switched(true)).containsExactly("Kitchen");
        assertThat(z).as("still short of it").isLessThan(5.9);
    }

    /** Whoever sits down at the table there is under the kitchen's lights a second later. */
    @Test
    void someoneWhoStopsAtTheEndTheKitchenSharesLightsTheKitchen() {
        bothSee(COOKING, LIVING, new double[] {4.4, 5.4}, new double[] {4.25, 5.4}, new double[] {4.1, 5.4}, new double[] {3.95, 5.4},
                new double[] {3.8, 5.4});
        assertThat(switched(true)).as("on their way").isEmpty();
        for (int i = 0; i < 12; i++) {
            bothSee(COOKING, LIVING, new double[] {3.7 + i % 2 * 0.02, 5.4});
        }
        assertThat(switched(true)).containsExactly("Kitchen");
    }

    /** Lit for someone who then stops a step short of it, it stays on for as long as they stand there. */
    @Test
    void aRoomLitAheadStaysOnWhileTheyStandAtItsEdge() {
        knownEmpty();
        bedroomFollows();
        bothSee(LIVING, SLEEPING, TO_THE_BEDROOM);
        assertThat(switched(true)).contains("Bedroom");
        assertThat(room("Bedroom").present()).isFalse();
        for (int i = 0; i < Reflex.AHEAD_FOR * 10; i++) {
            bothSee(LIVING, SLEEPING, new double[] {5.1 + i % 2 * 0.02, 2.8});
        }
        timer.fireDue();
        assertThat(switched(false)).as("they are in the doorway still").doesNotContain("Bedroom");
        bothSee(LIVING, SLEEPING, new double[] {5.1, 2.8}, new double[] {4.9, 2.8}, new double[] {4.7, 2.8}, new double[] {4.4, 2.8},
                new double[] {4.0, 2.8}, new double[] {3.6, 2.8}, new double[] {3.2, 2.8});
        clock.now = clock.now.plusSeconds(1);
        timer.fireDue();
        assertThat(switched(false)).as("gone back").contains("Bedroom");
    }

    /**
     * A tracker keeps an echo standing just inside the bathroom's wall, a step off the kitchen's floor. Dead still for
     * seconds, it speaks for nobody: whoever was in the kitchen and walked off has left it.
     */
    @Test
    void anEchoStandingJustOffTheKitchensFloorDoesNotKeepItLit() {
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        sees(COOKING, 2, new double[] {4.2, 7.0});
        clock.pass(Presence.ECHO_AFTER + 1);
        walks(COOKING, STEP_FROM_COUNTER, new double[] {2.2, 6.4}, new double[] {2.2, 5.8}, new double[] {2.2, 5.2}, new double[] {2.2, 4.6},
                new double[] {2.2, 4.0});
        radars.get(COOKING).lost(1);
        walks(LIVING, new double[] {2.0, 3.4}, STEP_FROM_SEAT, SEAT);
        assertThat(room("Kitchen").waiting()).as("gone to the couch, the echo or not").isTrue();
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        nobodyStill(COOKING);
        timer.fire();
        assertThat(switched(false)).contains("Kitchen");
    }

    /**
     * Out of the bathroom and standing still in front of its door, someone is read a hand's width inside its wall. That is
     * the kitchen, and it lights; further in is the bathroom, and it does not.
     */
    @Test
    void standingInFrontOfTheBathroomLightsTheKitchen() {
        for (int i = 0; i < 10; i++) {
            bothSee(COOKING, LIVING, new double[] {4.9 + 0.02 * (i % 2), 7.0});
        }
        assertThat(switched(true)).as("in the bathroom").isEmpty();
        for (double x = 4.88; x > 4.1; x -= 0.01) {
            // Too slowly to be a walk, and the living room's sensor has lost them.
            sees(COOKING, new double[] {x, 7.0});
            radars.get(LIVING).lost(1);
            clock.now = clock.now.plusMillis(100);
        }
        assertThat(switched(true)).containsExactly("Kitchen");
    }

    /**
     * Standing at the bedroom's door on the kitchen's side, its own tracker has them well into the bedroom for a moment and the
     * living room's does not: together they are at the door still, and stay lit.
     */
    @Test
    void oneTrackerAMetreOffIsNoLeavingForWhoeverStandsAtTheBedroomsDoor() {
        ExampleHome.doorAt(4.6, 5.6);
        rule.apply(new Reflex.Request(null, null, 1));
        double door = work.osmosis.homecontrol.home.Home.get().plan().bedroomWall();
        bothSee(COOKING, LIVING, new double[] {3.4, 7.0}, new double[] {3.4, 6.8}, new double[] {3.5, 6.6}, new double[] {3.7, 6.3}, new double[] {4.0, 6.0},
                new double[] {4.3, 5.7}, new double[] {4.6, 5.5}, new double[] {4.8, 5.3}, new double[] {5.0, 5.2});
        assertThat(switched(true)).contains("Kitchen");
        double[] off = {-0.4, -0.1, 0.2, 0.5, 0.75, 0.77, 0.75, 0.5, 0.2, -0.1};
        for (int i = 0; i < 80; i++) {
            sees(COOKING, new double[] {door + (i % 40 < 10 ? off[i % 40] : -0.4 + 0.02 * (i % 2)), 5.1});
            sees(LIVING, new double[] {door - 0.45 + 0.02 * (i % 2), 5.1});
            clock.now = clock.now.plusMillis(100);
            timer.fireDue();
        }
        assertThat(switched(false)).doesNotContain("Kitchen");
        assertThat(kitchen()).isEqualTo(Presence.Is.SOMEONE);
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
        clock.pass(Presence.STILL_HOLD);
        timer.fire();
        assertThat(switched(false)).containsExactly("Kitchen");
    }

    /**
     * A tracker now and then reports someone who is not there, for about a second. The living room's faint still echo,
     * which an empty room gives half the time, does not hold the room lit for them.
     */
    @Test
    void someoneOneTrackerSawForASecondIsNotHeldByAFaintEcho() {
        walks(LIVING, STEP_FROM_SEAT, SEAT);
        assertThat(switched(true)).containsExactly("Living room");
        radars.get(LIVING).lost();
        assertThat(timer.seconds).as("the tracker may have lost someone real: the wait for that").isEqualTo(Presence.LOST_WAIT);
        clock.pass(5);
        radars.get(LIVING).still(4, 6);
        clock.pass(Presence.LOST_WAIT - 5 + 1);
        radars.get(LIVING).still(4, 7);
        assertThat(home.now().rooms().get(FloorPlan.Room.LIVING_ROOM).is()).as("empty once that wait is over, faint echoes or not")
                .isEqualTo(Presence.Is.NOBODY);
        timer.fire();
        assertThat(switched(false)).containsExactly("Living room");
    }

    /** The same second with the range radar itself saying someone is there is a person who sat down: held as ever. */
    @Test
    void someoneSeenForASecondWhomTheRangeRadarFeelsIsHeld() {
        walks(LIVING, STEP_FROM_SEAT, SEAT);
        radars.get(LIVING).lost();
        radars.get(LIVING).range(true);
        for (int i = 0; i < 6; i++) {
            radars.get(LIVING).still(4, 6);
            clock.pass(5);
            timer.fire();
        }
        assertThat(switched(false)).isEmpty();
        assertThat(room("Living room").keptOn()).isEqualTo(Reflex.STILL);
    }

    /** Someone in sight for longer than a blip lasts is held by the faint echo, as someone sitting far from the sensor needs. */
    @Test
    void someoneSeenForLongerIsHeldByAFaintEcho() {
        walks(LIVING, STEP_FROM_SEAT, SEAT);
        clock.pass(Presence.BRIEF);
        walks(LIVING, STEP_FROM_SEAT, SEAT);
        radars.get(LIVING).lost();
        for (int i = 0; i < 6; i++) {
            radars.get(LIVING).still(4, 6);
            clock.pass(5);
            timer.fire();
        }
        assertThat(switched(false)).isEmpty();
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
        assertThat(timer.seconds).isEqualTo(Presence.LOST_WAIT);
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
        assertThat(s.rooms().values().stream().map(w -> w.watch().sensor())).containsExactly(LIVING, COOKING, SLEEPING);
        assertThat(s.rooms().values().stream().allMatch(w -> w.watch().sensorOnline())).isTrue();
    }

    @Test
    void theBedroomIsKnownButItsLightsAreLeftAlone() {
        walks(SLEEPING, STEP_FROM_BED, BED);
        assertThat(room("Bedroom").present()).isTrue();
        rule.told(FloorPlan.Room.BEDROOM);
        assertThat(room("Bedroom").present()).isTrue();
        assertThat(bulbs.sent).as("it does not follow until someone says so").isEmpty();
    }

    /** From the living room to the bed, through the bedroom's door, as the bedroom's sensor reads it. */
    void walksToBed(int slot) {
        for (double[] s : new double[][] {{4.6, 2.8}, {5.2, 2.8}, {5.8, 2.8}, {6.4, 2.9}, {7.0, 3.1}, BED}) {
            sees(SLEEPING, slot, s);
            clock.now = clock.now.plusMillis(300);
        }
    }

    void walksOut() {
        walks(SLEEPING, STEP_FROM_BED, new double[] {6.9, 2.8}, new double[] {6.3, 2.8}, new double[] {5.7, 2.8}, new double[] {5.1, 2.8},
                new double[] {4.5, 2.8});
        radars.get(SLEEPING).lost();
    }

    /** The bedroom follows, and has been empty for as long as it takes to know that nobody sleeps there. */
    void bedroomFollows() {
        rule.apply(new Reflex.Request("Bedroom", true, null));
        empty(Reflex.REST_EMPTY + 1);
    }

    /** Nobody in the bedroom for some seconds, its sensor answering all the while. */
    void empty(int seconds) {
        for (int i = 0; i < seconds; i++) {
            clock.pass(1);
            nobodyStill(SLEEPING);
        }
    }

    /** The page puts out the bedroom's light. */
    void lightOut() {
        lights.apply(new Lights.Request("Bedroom", "room", false, null, null, null, null), LightLog.Source.page("iPhone"));
        clock.pass(2);
        nobodyStill(SLEEPING);
    }

    /** How often the rule (or a hand) has lit the bedroom. */
    long bedroomLit() {
        return switched(true).stream().filter("Bedroom"::equals).count();
    }

    @Test
    void aBedroomThatFollowsLightsAndGoesOffLikeAnyRoom() {
        bedroomFollows();
        assertThat(rule.state().auto()).containsEntry("Bedroom", true);
        walksToBed(1);
        assertThat(bedroomLit()).isEqualTo(1);
        walksOut();
        assertThat(room("Bedroom").present()).isFalse();
        assertThat(timer.seconds).isEqualTo(Reflex.DEFAULT_OFF_AFTER);
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(switched(false)).contains("Bedroom");
        walksToBed(1);
        assertThat(bedroomLit()).as("back soon, having been seen to leave").isEqualTo(2);
    }

    /** Light out, asleep: turning over, and the tracker losing and finding the sleeper all night. */
    @Test
    void aSleeperTurningOverNeverLightsTheBedroom() {
        bedroomFollows();
        walksToBed(1);
        lightOut();
        for (int i = 0; i < 40; i++) {
            radars.get(SLEEPING).lost();
            for (int s = 0; s < 3; s++) {
                clock.pass(20);
                still(SLEEPING);
            }
            nobodyStill(SLEEPING);
            walks(SLEEPING, BED, STEP_FROM_BED, new double[] {7.0, 2.8}, BED);
        }
        assertThat(bedroomLit()).isEqualTo(1);
        assertThat(room("Bedroom").present()).isTrue();
    }

    /** Even when every sign of the sleeper is gone for minutes, someone turning up in the bed did not walk in. */
    @Test
    void someoneTurningUpInTheMiddleOfTheBedroomDidNotWalkIn() {
        bedroomFollows();
        walks(SLEEPING, BED, STEP_FROM_BED, new double[] {7.0, 2.8}, BED);
        assertThat(room("Bedroom").present()).isTrue();
        assertThat(bedroomLit()).isZero();
    }

    /** Nobody leaves the bedroom but by its door: not felt for minutes on end, they lie very still. */
    @Test
    void aLitBedroomStaysLitOverSomeoneNoRadarFeels() {
        bedroomFollows();
        walksToBed(1);
        assertThat(bedroomLit()).isOne();
        radars.get(SLEEPING).lost();
        unfelt(5);
        assertThat(switched(false)).doesNotContain("Bedroom");
        assertThat(home.now().rooms().get(FloorPlan.Room.BEDROOM).is()).isEqualTo(Presence.Is.SOMEONE);
        // Seen walking in the kitchen, with nothing felt in here since: they got up after all.
        walks(COOKING, STEP_FROM_COUNTER, COUNTER, STEP_FROM_COUNTER);
        unfelt(3);
        assertThat(switched(false)).contains("Bedroom");
    }

    /** Nothing felt in the bedroom for some minutes, whatever waits meanwhile running out when due. */
    void unfelt(int minutes) {
        for (int i = 0; i < minutes; i++) {
            empty(60);
            if (!timer.live().isEmpty()) {
                timer.fire();
            }
        }
    }

    /** Its own sensor lost them and feels nothing, but another still has them standing there, through the wall. */
    @Test
    void aLitBedroomStaysLitWhileAnotherSensorSeesSomeoneInItThroughTheWall() {
        bedroomFollows();
        double[][] in = {{4.6, 2.8}, {5.2, 2.8}, {5.8, 2.8}, {6.2, 2.8}, {6.5, 2.8}};
        for (double[] s : in) {
            bothSee(SLEEPING, LIVING, s);
            clock.pass(1);
        }
        assertThat(bedroomLit()).isOne();
        radars.get(SLEEPING).lost();
        for (int i = 0; i < 120; i++) {
            // They sway a little, as anyone does: no more than that, so nobody is seen walking.
            sees(LIVING, new double[] {6.6 + (i % 2) * 0.05, 2.8});
            empty(1);
        }
        timer.fire();
        assertThat(switched(false)).doesNotContain("Bedroom");
        radars.get(LIVING).lost();
        unfelt(3);
        assertThat(switched(false)).as("nobody has them any more").contains("Bedroom");
    }

    /** Another sensor follows someone along these spots, as the bedroom's tracker holds nobody and its range radar feels them. */
    void followedByTheLivingRooms(double[]... spots) {
        for (double[] s : spots) {
            sees(LIVING, s);
            still(SLEEPING);
            clock.now = clock.now.plusMillis(300);
        }
    }

    /** A tracker only sees what moves: it misses somebody who takes a few steps into its room and stands. */
    @Test
    void someoneAnotherSensorFollowsThroughTheDoorLightsTheBedroomItsOwnTrackerMissesThemIn() {
        work.osmosis.homecontrol.home.ExampleHome.doorAt(0.6, 1.6);
        bedroomFollows();
        followedByTheLivingRooms(new double[] {2.5, 1.1}, new double[] {2.8, 1.1}, new double[] {3.1, 1.1}, new double[] {3.4, 1.1}, new double[] {3.7, 1.1},
                new double[] {4.0, 1.1}, new double[] {4.3, 1.1}, new double[] {4.6, 1.1}, new double[] {5.0, 1.1}, new double[] {5.4, 1.2},
                new double[] {5.8, 1.6}, new double[] {5.9, 2.0}, new double[] {5.95, 2.3});
        assertThat(room("Bedroom").present()).isTrue();
        assertThat(bedroomLit()).isOne();
    }

    /**
     * The tracker that follows someone to the bedroom's door holds them just inside it for a second while they walk on, then
     * jumps to where they are; the bedroom's own first shows them well inside. No one target was both outside and in, yet they
     * came in by the door, and the room lights.
     */
    @Test
    void someoneATrackerLosesInTheDoorAndTheRoomsOwnFindsWellInsideCameIn() {
        bedroomFollows();
        for (double[] s : new double[][] {{3.5, 2.8}, {3.9, 2.8}, {4.3, 2.8}, {4.7, 2.8}, {5.1, 2.8}, {5.5, 2.8}, {5.9, 2.8}, {6.2, 2.8}}) {
            sees(LIVING, s);
            clock.now = clock.now.plusMillis(300);
        }
        assertThat(bedroomLit()).as("one tracker that is not the room's own is no arrival yet").isZero();
        clock.now = clock.now.plusMillis(1000);
        sees(LIVING, new double[] {8.0, 4.1});
        walks(SLEEPING, new double[] {8.0, 4.0}, new double[] {8.15, 4.15}, new double[] {8.3, 4.3}, new double[] {8.45, 4.45}, new double[] {8.6, 4.6});
        assertThat(room("Bedroom").present()).isTrue();
        assertThat(bedroomLit()).isOne();
    }

    /** Nobody was followed to the door: someone the room's own tracker first shows well inside did not walk in, as before. */
    @Test
    void someoneFirstSeenWellInsideWithNobodyFollowedToTheDoorDidNotWalkIn() {
        bedroomFollows();
        for (double[] s : new double[][] {{3.5, 2.8}, {3.9, 2.8}, {4.3, 2.8}, {4.7, 2.8}}) {
            sees(LIVING, s);
            clock.now = clock.now.plusMillis(300);
        }
        clock.now = clock.now.plusMillis(1000);
        walks(SLEEPING, new double[] {8.0, 4.0}, new double[] {8.15, 4.15}, new double[] {8.3, 4.3}, new double[] {8.45, 4.45}, new double[] {8.6, 4.6});
        assertThat(room("Bedroom").present()).isTrue();
        assertThat(bedroomLit()).isZero();
    }

    /** Followed in at the door long ago, and gone from every tracker since: someone turning up inside is not them coming in again. */
    @Test
    void someoneFollowedInAtTheDoorLongAgoIsNotWhoeverTurnsUpInsideLater() {
        bedroomFollows();
        for (double[] s : new double[][] {{3.5, 2.8}, {3.9, 2.8}, {4.3, 2.8}, {4.7, 2.8}, {5.1, 2.8}, {5.5, 2.8}, {5.9, 2.8}, {6.2, 2.8}}) {
            sees(LIVING, s);
            clock.now = clock.now.plusMillis(300);
        }
        radars.get(LIVING).lost();
        empty((int) (Presence.THROUGH_FOR / 1000) + 2);
        walks(SLEEPING, new double[] {8.0, 4.0}, new double[] {8.15, 4.15}, new double[] {8.3, 4.3}, new double[] {8.45, 4.45}, new double[] {8.6, 4.6});
        assertThat(bedroomLit()).isZero();
    }

    /** Read through the wall away from its door, by a sensor that is not the bedroom's, nobody came in. */
    @Test
    void someoneAnotherSensorPutsThroughTheBedroomsWallLightsNothing() {
        work.osmosis.homecontrol.home.ExampleHome.doorAt(4.4, 5.4);
        bedroomFollows();
        followedByTheLivingRooms(new double[] {2.5, 1.1}, new double[] {2.8, 1.1}, new double[] {3.1, 1.1}, new double[] {3.4, 1.1}, new double[] {3.7, 1.1},
                new double[] {4.0, 1.1}, new double[] {4.3, 1.1}, new double[] {4.6, 1.1}, new double[] {5.0, 1.1}, new double[] {5.4, 1.2},
                new double[] {5.8, 1.6}, new double[] {5.9, 2.0}, new double[] {5.95, 2.3});
        assertThat(bedroomLit()).isZero();
    }

    /**
     * Standing in the doorway, the bedroom's own tracker reads them well into the living room and the others in the door:
     * all together they have not left, and the light stays on until they walk away.
     */
    @Test
    void someoneStandingInTheDoorKeepsTheBedroomLitWhereverItsOwnTrackerPutsThem() {
        bedroomFollows();
        for (double[] at : new double[][] {{4.6, 2.8}, {5.2, 2.8}, {5.8, 2.8}, {6.4, 2.8}, {6.1, 2.8}, {5.8, 2.8}, {5.6, 2.8}}) {
            bothSee(SLEEPING, LIVING, at);
            clock.now = clock.now.plusMillis(300);
        }
        assertThat(bedroomLit()).isOne();
        for (int i = 0; i < 40; i++) {
            sees(SLEEPING, new double[] {Math.max(4.75, 5.55 - i * 0.1) + (i % 2) * 0.05, 2.8});
            sees(LIVING, new double[] {5.6 + (i % 2) * 0.05, 2.8});
            clock.now = clock.now.plusMillis(200);
        }
        assertThat(home.now().people()).hasSize(1);
        assertThat(room("Bedroom").present()).as("in its doorway").isTrue();
        for (double x = 5.2; x > 2.5; x -= 0.3) {
            bothSee(SLEEPING, LIVING, new double[] {x, 2.8});
            clock.now = clock.now.plusMillis(300);
        }
        assertThat(room("Bedroom").present()).as("walked away from it").isFalse();
    }

    /** One person standing in its door is easily read as two: that is nobody else staying behind when they go. */
    @Test
    void someoneReadTwiceInTheDoorDoesNotKeepTheBedroomDark() {
        bedroomFollows();
        for (double[] at : new double[][] {{4.6, 2.8}, {5.2, 2.8}, {5.8, 2.8}, {6.4, 2.8}}) {
            sees(SLEEPING, at);
            clock.now = clock.now.plusMillis(300);
        }
        assertThat(bedroomLit()).isOne();
        lightOut();
        for (int i = 0; i < 30; i++) {
            sees(SLEEPING, 1, new double[] {6.5 + (i % 2) * 0.05, 2.4});
            sees(SLEEPING, 2, new double[] {6.0 + (i % 2) * 0.05, 3.7});
            clock.now = clock.now.plusMillis(200);
        }
        assertThat(home.now().people()).as("the tracker reads two, and its second target has not earned being someone").hasSize(1);
        radars.get(SLEEPING).lost(2);
        walks(SLEEPING, new double[] {5.7, 2.8}, new double[] {5.1, 2.8}, new double[] {4.5, 2.8});
        radars.get(SLEEPING).lost();
        empty((int) (Presence.THROUGH_FOR / 1000) + 2);
        walksToBed(1);
        assertThat(bedroomLit()).as("left and came back").isEqualTo(2);
    }

    /** The bed stands against the wall: someone turning over in it can be read next door for a moment, and then back. */
    @Test
    void someoneReadThroughTheWallAndBackInBedDidNotWalkIn() {
        bedroomFollows();
        walks(SLEEPING, new double[] {3.6, 1.1}, new double[] {4.1, 1.1}, new double[] {4.6, 1.1}, new double[] {5.1, 1.1}, new double[] {5.7, 1.1},
                new double[] {6.1, 1.1});
        assertThat(room("Bedroom").present()).isTrue();
        assertThat(bedroomLit()).isZero();
    }

    /** On the bed itself, not beside it. */
    static final double[] IN_BED = {7.6, 2.6};

    /** In the bed for some seconds, shifting a little as anyone does. */
    void lies(int slot, double seconds) {
        for (int i = 0; i < seconds * 5; i++) {
            sees(SLEEPING, slot, new double[] {IN_BED[0] + (i % 2) * 0.03, IN_BED[1]});
            clock.now = clock.now.plusMillis(200);
        }
    }

    /** Out of bed and a few steps about the room, never near its door. */
    void getsUp(int slot) {
        for (int i = 1; i <= 12; i++) {
            sees(SLEEPING, slot, new double[] {IN_BED[0] + 0.15 * i, IN_BED[1] + 0.2 * i});
            clock.now = clock.now.plusMillis(200);
        }
    }

    @Test
    void gettingUpLightsTheBedroomPutOutByHand() {
        bedroomFollows();
        walksToBed(1);
        lightOut();
        lies(1, Reflex.LAIN + 5);
        assertThat(bedroomLit()).as("lying there lights nothing").isEqualTo(1);
        getsUp(1);
        assertThat(bedroomLit()).as("without having left the room").isEqualTo(2);
        assertThat(room("Bedroom").present()).isTrue();
    }

    /** The tracker lets go of a sleeper; they are the same one when it has them again, up at once. */
    @Test
    void gettingUpAfterBeingOutOfSightLightsTheBedroom() {
        bedroomFollows();
        walksToBed(1);
        lightOut();
        lies(1, 10);
        radars.get(SLEEPING).lost();
        for (int i = 0; i < 300; i++) {
            still(SLEEPING);
            clock.pass(1);
        }
        assertThat(bedroomLit()).isEqualTo(1);
        lies(1, 0.4);
        getsUp(1);
        assertThat(bedroomLit()).isEqualTo(2);
    }

    /** Put out on the way to bed, or got up again straight after: they wanted it dark. */
    @Test
    void puttingTheLightOutAndWalkingAboutLightsNothing() {
        bedroomFollows();
        walksToBed(1);
        lightOut();
        lies(1, 20);
        getsUp(1);
        assertThat(bedroomLit()).isEqualTo(1);
        // Nor when they lay there long before they put it out.
        lights.apply(new Lights.Request("Bedroom", "room", true, null, null, null, null), LightLog.Source.page("iPhone"));
        walksToBed(1);
        lies(1, Reflex.LAIN + 30);
        lightOut();
        lies(1, 10);
        long before = bedroomLit();
        getsUp(1);
        assertThat(bedroomLit()).isEqualTo(before);
    }

    /** Shifting slowly from one distance (m) off the bed's edge to another, by the bedroom's sensor and maybe another; less than 0 is on it. */
    void shifts(double from, double to, double seconds, boolean both) {
        for (int i = 0; i < seconds * 5; i++) {
            double[] spot = {IN_BED[0] + (i % 2) * 0.03, 3.2 + from + (to - from) * i / (seconds * 5)};
            if (both) {
                sees(HALLWAY, spot);
            }
            sees(SLEEPING, spot);
            clock.now = clock.now.plusMillis(200);
        }
    }

    /** They sat on the edge or stood there in the dark for four to eight seconds until they took a step. */
    @Test
    void standingUpBesideTheBedLightsItBeforeTheFirstStep() {
        radars.put(HALLWAY, new ReflexTest.FakeSensor());
        radars.get(HALLWAY).sees(false);
        bedroomFollows();
        walksToBed(1);
        lightOut();
        lies(1, Reflex.LAIN + 5);
        shifts(-0.6, 0.35, 5, true);
        shifts(0.35, 0.35, 5, true);
        assertThat(bedroomLit()).as("still as good as on it").isEqualTo(1);
        shifts(0.45, 0.55, 1.2, true);
        assertThat(bedroomLit()).as("not for a moment only: that is somebody turning over").isEqualTo(1);
        shifts(0.55, 0.55, 1, true);
        assertThat(bedroomLit()).isEqualTo(2);
    }

    /** Sitting up for a moment before the minute was over started it again: they then got up for good in the dark. */
    @Test
    void sittingUpEarlyDoesNotTakeAwayTheLightForGettingUpLater() {
        radars.put(HALLWAY, new ReflexTest.FakeSensor());
        radars.get(HALLWAY).sees(false);
        bedroomFollows();
        walksToBed(1);
        lightOut();
        lies(1, 40);
        shifts(-0.6, 0.55, 5, true);
        shifts(0.55, 0.55, 3, true);
        assertThat(bedroomLit()).as("not a minute in the dark yet").isEqualTo(1);
        shifts(0.55, -0.6, 5, true);
        radars.remove(HALLWAY);
        lies(1, 20);
        getsUp(1);
        assertThat(bedroomLit()).isEqualTo(2);
    }

    /** One sensor alone puts a sleeper up to a metre beside the bed. */
    @Test
    void oneSensorThatPutsASleeperBesideTheBedLightsNothing() {
        bedroomFollows();
        walksToBed(1);
        lightOut();
        lies(1, Reflex.LAIN + 5);
        shifts(-0.6, 0.6, 6, false);
        shifts(0.6, 0.6, 20, false);
        assertThat(bedroomLit()).isEqualTo(1);
    }

    @Test
    void someoneWalkingInOnASleeperDidNotGetUp() {
        bedroomFollows();
        walksToBed(1);
        lightOut();
        lies(1, Reflex.LAIN + 5);
        for (int i = 0; i < 25; i++) {
            sees(SLEEPING, 1, new double[] {IN_BED[0] + (i % 2) * 0.03, IN_BED[1]});
            sees(SLEEPING, 2, new double[] {4.6 + 0.15 * i, 2.8 - 0.06 * i});
            clock.now = clock.now.plusMillis(200);
        }
        assertThat(home.now().people()).hasSize(2);
        assertThat(bedroomLit()).isEqualTo(1);
    }

    @Test
    void gettingUpLightsNothingInABedroomThatDoesNotFollow() {
        walksToBed(1);
        lies(1, Reflex.LAIN + 5);
        getsUp(1);
        assertThat(bedroomLit()).isZero();
    }

    /** The levels the bedroom was sent since change {@code from}, on and off left out. */
    List<Integer> dims(int from) {
        List<Integer> out = new ArrayList<>();
        for (int i = from; i < bulbs.sent.size(); i++) {
            if (bulbs.sent.get(i).startsWith("Bedroom") && bulbs.changes.get(i).brightness() != null) {
                out.add(bulbs.changes.get(i).brightness());
            }
        }
        return out;
    }

    long bedroomPutOut() {
        return switched(false).stream().filter("Bedroom"::equals).count();
    }

    /** In bed with the light on, at 200 of 254 by the rule, for so many minutes. */
    int liesLit(double minutes) {
        rule.levelBy(room -> new Reflex.Level(200, 370, "as it is now"));
        bedroomFollows();
        walksToBed(1);
        int from = bulbs.sent.size();
        lies(1, minutes * 60);
        return from;
    }

    @Test
    void lyingDownDimsTheBedroomToOffOverHalfAnHour() {
        int from = liesLit(0.9);
        assertThat(dims(from)).as("lying down for a moment changes nothing").isEmpty();
        lies(1, 14.5 * 60);
        List<Integer> half = dims(from);
        assertThat(half).hasSizeBetween(14, 16).isSortedAccordingTo((a, b) -> b - a);
        assertThat(half.getLast()).as("halfway down from 100").isBetween(46, 54);
        assertThat(room("Bedroom").dimsTill()).isNotNull();
        assertThat(bedroomPutOut()).isZero();
        lies(1, 14 * 60);
        assertThat(bedroomPutOut()).as("not before the half hour").isZero();
        lies(1, 2 * 60);
        assertThat(bedroomPutOut()).isEqualTo(1);
        assertThat(room("Bedroom").dimsTill()).isNull();
        int off = bulbs.sent.size();
        lies(1, 40 * 60);
        assertThat(dims(off)).as("dark, there is nothing to dim").isEmpty();
        assertThat(bedroomLit()).isEqualTo(1);
    }

    /** They never put it out themselves, so they need not have lain in the dark first. */
    @Test
    void gettingUpRightAfterItDimmedToOffLightsTheBedroom() {
        liesLit(29);
        for (int i = 0; i < 180 && bedroomPutOut() == 0; i++) {
            lies(1, 1);
        }
        assertThat(bedroomPutOut()).isEqualTo(1);
        lies(1, 10);
        getsUp(1);
        assertThat(bedroomLit()).isEqualTo(2);
    }

    @Test
    void gettingUpWhileItDimsBringsTheLightBack() {
        liesLit(15);
        int from = bulbs.sent.size();
        getsUp(1);
        assertThat(dims(from)).containsExactly(200);
        assertThat(room("Bedroom").dimsTill()).isNull();
        // Back to bed: the half hour starts again.
        lies(1, 20 * 60);
        assertThat(bedroomPutOut()).isZero();
        lies(1, 12 * 60);
        assertThat(bedroomPutOut()).isEqualTo(1);
    }

    @Test
    void aLightChangedFromBedGetsTheWholeHalfHourAndComesBackAsItWasSet() {
        liesLit(20);
        lights.apply(new Lights.Request("Bedroom", "room", null, 180, null, "#ff8800", null), LightLog.Source.page("iPhone"));
        bulbs.level = 180;
        lies(1, 25 * 60);
        assertThat(bedroomPutOut()).as("25 minutes after the change").isZero();
        int from = bulbs.sent.size();
        getsUp(1);
        assertThat(dims(from).getLast()).isEqualTo(180);
    }

    @Test
    void someoneWalkingInStopsTheDimmingWhereItIs() {
        int from = liesLit(15);
        int low = dims(from).getLast(), sent = bulbs.sent.size();
        for (int i = 0; i < 25; i++) {
            sees(SLEEPING, 1, new double[] {IN_BED[0] + (i % 2) * 0.03, IN_BED[1]});
            sees(SLEEPING, 2, new double[] {4.6 + 0.15 * i, 2.8 - 0.06 * i});
            clock.now = clock.now.plusMillis(200);
        }
        assertThat(home.now().people()).hasSize(2);
        assertThat(room("Bedroom").dimsTill()).isNull();
        assertThat(dims(sent)).as("and never lights up the one in bed").allMatch(level -> level <= low);
    }

    @Test
    void aLightTheHubRefusedToBringBackIsAskedForAgain() {
        liesLit(15);
        int from = bulbs.sent.size();
        bulbs.away = true;
        getsUp(1);
        bulbs.away = false;
        for (int i = 0; i < 100; i++) {
            sees(SLEEPING, 1, new double[] {IN_BED[0] + 1.8, IN_BED[1] + 2.4});
            clock.now = clock.now.plusMillis(200);
        }
        assertThat(dims(from)).containsExactly(200);
    }

    @Test
    void bedtimeLeavesABedroomThatIsDimmingAlone() {
        liesLit(15);
        int from = bulbs.sent.size();
        rule.relevel(new Reflex.Level(150, 400, "for the night"));
        assertThat(dims(from)).isEmpty();
    }

    @Test
    void aBedroomThatDoesNotFollowNeverDims() {
        walksToBed(1);
        lights.apply(new Lights.Request("Bedroom", "room", true, null, null, null, null), LightLog.Source.page("iPhone"));
        int from = bulbs.sent.size();
        lies(1, 35 * 60);
        assertThat(bulbs.sent.subList(from, bulbs.sent.size())).isEmpty();
    }

    /** A deploy halfway: the new copy still knows how the light was. */
    @Test
    void aNewCopyStillBringsTheLightBack() {
        liesLit(1);
        lights.apply(new Lights.Request("Bedroom", "room", null, 180, null, "#ff8800", null), LightLog.Source.page("iPhone"));
        bulbs.level = 180;
        lies(1, 10 * 60);
        rule.release();
        bulbs.level = 120;
        rule.take();
        lies(1, 5 * 60);
        getsUp(1);
        assertThat(dims(0).getLast()).isEqualTo(180);
    }

    @Test
    void aSecondPersonComingInDoesNotLightASleeper() {
        bedroomFollows();
        walksToBed(1);
        lightOut();
        radars.get(SLEEPING).lost();
        still(SLEEPING);
        walksToBed(2);
        assertThat(bedroomLit()).isEqualTo(1);
        // Nor once the first has not been felt for longer than the hold: the room has not been empty for a minute.
        radars.get(SLEEPING).lost(2);
        still(SLEEPING);
        empty(Reflex.REST_EMPTY - 5);
        walksToBed(2);
        assertThat(bedroomLit()).isEqualTo(1);
    }

    @Test
    void aBedroomPutOutByHandLightsAgainOnceTheyHaveLeftAndComeBack() {
        bedroomFollows();
        walksToBed(1);
        lightOut();
        assertThat(bedroomLit()).isEqualTo(1);
        walksOut();
        empty((int) (Presence.THROUGH_FOR / 1000) + 2);
        walksToBed(1);
        assertThat(bedroomLit()).isEqualTo(2);
    }

    /**
     * Someone in bed whom two sensors put well over a metre apart was taken for two people, one of them still asleep once they had
     * gone out: the bedroom stayed dark when they came back. Two that its own sensor sees, or one resting and one about, are two.
     */
    @Test
    void whomTwoSensorsPutApartIsNotTwoPeople() {
        assertThat(Presence.two(List.of(inBed(1, false, 1), inBed(2, false, 3)), SLEEPING)).isFalse();
        assertThat(Presence.two(List.of(inBed(1, false, 1, 3), inBed(2, false, 3)), null)).isTrue();
        assertThat(Presence.two(List.of(inBed(1, false, SLEEPING), inBed(2, false, SLEEPING)), SLEEPING)).isTrue();
        assertThat(Presence.two(List.of(inBed(1, true, 1), inBed(2, false, 3)), SLEEPING)).isTrue();
        assertThat(Presence.two(List.of(inBed(1, false, 1, 3)), SLEEPING)).isFalse();
    }

    static People.Person inBed(int id, boolean held, Integer... sensors) {
        return new People.Person(IN_BED[0], IN_BED[1], FloorPlan.Room.BEDROOM, List.of(sensors), false, true, held, 9, id, 0, 0, People.Posture.LYING, false);
    }

    /**
     * The living room's sensor, through the wall, kept an echo beside whoever it followed about the bedroom: they were taken for two, one of them
     * asleep in there once they had gone out, and the bedroom stayed dark every time they came back.
     */
    @Test
    void anEchoAnotherSensorKeepsInTheBedroomIsNobodyAsleep() {
        assertThat(litComingBackAfterTwoSeen(LIVING, 8000)).isEqualTo(2);
    }

    /** Its own sensor takes one for two as well, for a second or two. */
    @Test
    void aMomentOfTwoInTheBedroomIsNobodyAsleep() {
        assertThat(litComingBackAfterTwoSeen(SLEEPING, 5500)).isEqualTo(2);
    }

    /** Two its own sensor sees for a while are two: one may be asleep in there. */
    @Test
    void twoSeenInTheBedroomForAWhileLeaveOneInIt() {
        assertThat(litComingBackAfterTwoSeen(SLEEPING, 8000)).isEqualTo(1);
    }

    /**
     * Someone walks about the bedroom while one sensor sees another come in and walk about there as well, for some milliseconds; then
     * they go out and come back.
     */
    private long litComingBackAfterTwoSeen(int sensor, long millis) {
        bedroomFollows();
        for (int i = 0; i < 50; i++) {
            sees(LIVING, 2, new double[] {2.6 + Math.sin(i / 8.0), 3.0});
            clock.now = clock.now.plusMillis(100);
        }
        if (sensor != LIVING) {
            radars.get(LIVING).lost(2);
        }
        walksToBed(1);
        for (int i = 0; i * 100 < millis; i++) {
            double x = 7.3 + 0.3 * Math.sin(i / 5.0);
            sees(SLEEPING, 1, new double[] {x, 3.3});
            sees(LIVING, 1, new double[] {x, 3.2});
            sees(sensor, 2, i < 30 ? new double[] {2.6 + 0.1 * i, 2.8} : new double[] {5.6 + Math.sin((i - 30) / 8.0), 1.6});
            clock.now = clock.now.plusMillis(100);
        }
        radars.get(sensor).lost(2);
        radars.get(LIVING).lost();
        walksOut();
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(switched(false)).contains("Bedroom");
        walksToBed(1);
        return bedroomLit();
    }

    /** One of two goes out and comes back: the other may be asleep in there, felt or not, until it has been empty for a minute. */
    @Test
    void oneOfTwoComingBackDoesNotLightTheOther() {
        bedroomFollows();
        walksToBed(1);
        lightOut();
        radars.get(SLEEPING).lost();
        walksToBed(2);
        radars.get(SLEEPING).lost(2);
        walksOut();
        empty(Reflex.REST_EMPTY - 5);
        walksToBed(1);
        assertThat(bedroomLit()).isEqualTo(1);
        walksOut();
        empty(Reflex.REST_EMPTY + 5);
        walksToBed(1);
        assertThat(bedroomLit()).isEqualTo(2);
    }

    /** Its sensor missed for a moment while the only one home is in view in the kitchen: nobody can have gone to bed meanwhile. */
    @Test
    void aGapInTheBedroomsSensorDoesNotPutSomeoneInItWithEveryoneSeenElsewhere() {
        assertThat(litAfterAGap(true)).isEqualTo(2);
    }

    /** The same with nobody in view: whoever it was may have gone to bed meanwhile. */
    @Test
    void aGapInTheBedroomsSensorWithNobodySeenKeepsItDark() {
        assertThat(litAfterAGap(false)).isEqualTo(1);
    }

    private long litAfterAGap(boolean inView) {
        bedroomFollows();
        walksToBed(1);
        walksOut();
        cooks(5, true);
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(switched(false)).contains("Bedroom");
        cooks(5, true);
        radars.get(SLEEPING).offline();
        if (!inView) {
            radars.get(COOKING).lost();
        }
        cooks(8, inView);
        radars.get(SLEEPING).sees(false);
        cooks(3, inView);
        radars.get(COOKING).lost();
        walksToBed(1);
        return bedroomLit();
    }

    /** Seconds at the counter, seen there or not. */
    private void cooks(int seconds, boolean seen) {
        for (int i = 0; i < seconds * 5; i++) {
            if (seen) {
                sees(COOKING, i % 2 == 0 ? COUNTER : new double[] {COUNTER[0] + 0.05, COUNTER[1]});
            } else {
                radars.get(COOKING).sees(false);
            }
            clock.now = clock.now.plusMillis(200);
        }
    }

    /** Lit by hand again, the night is over: the next time it empties and fills it lights as usual. */
    @Test
    void aBedroomLitByHandFollowsAgain() {
        bedroomFollows();
        walksToBed(1);
        lightOut();
        lights.apply(new Lights.Request("Bedroom", "room", true, null, null, null, null), LightLog.Source.page("iPhone"));
        empty(2);
        walksOut();
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(room("Bedroom").lastAction().did()).isEqualTo("off");
        walksToBed(1);
        assertThat(room("Bedroom").lastAction().did()).as("back as it was set by hand").isEqualTo("on");
    }

    /** A new release starting in the night does not know who sleeps there. */
    @Test
    void aStartNeverLightsTheBedroomBeforeItKnowsItIsEmpty() {
        rule.apply(new Reflex.Request("Bedroom", true, null));
        walksToBed(1);
        assertThat(bedroomLit()).isZero();
    }

    /** Following switched on, or "Where are you?" answered, from the bed in the dark: neither is a switch. */
    @Test
    void neitherAnAnswerNorTheSwitchLightsSomeoneInTheDark() {
        walksToBed(1);
        empty(2);
        rule.apply(new Reflex.Request("Bedroom", true, null));
        rule.told(FloorPlan.Room.BEDROOM);
        assertThat(bedroomLit()).isZero();
    }

    /** Lying down, the tracker loses them and slides them on through the wall: nobody left. */
    @Test
    void someoneSlidThroughTheBedroomsWallHasNotLeft() {
        bedroomFollows();
        walksToBed(1);
        walks(SLEEPING, new double[] {7.0, 4.6}, new double[] {6.4, 4.8}, new double[] {5.8, 4.9}, new double[] {5.0, 5.0},
                new double[] {4.4, 5.0});
        radars.get(SLEEPING).lost();
        still(SLEEPING);
        clock.pass(Reflex.DEFAULT_OFF_AFTER);
        timer.fire();
        assertThat(switched(false)).doesNotContain("Bedroom");
        assertThat(room("Bedroom").keptOn()).isEqualTo(Reflex.STILL);
    }

    /** Two sensors at once have someone at each of these spots, a tenth of a second apart. */
    void bothSee(int one, int other, double[]... spots) {
        for (double[] s : spots) {
            sees(one, s);
            sees(other, new double[] {s[0] + 0.1, s[1]});
            clock.now = clock.now.plusMillis(100);
        }
    }

    /** Every gate of a sensor's range radar says next to nothing, and has for a while. */
    void rangeFeelsNothing(int sensor) {
        for (int g = 0; g < 14; g++) {
            radars.get(sensor).say(String.format("sensor/ld2412_g%02d_move_energy/state", g), 2);
            radars.get(sensor).say(String.format("sensor/ld2412_g%02d_still_energy/state", g), 3);
        }
        clock.pass(Presence.BODY_FOR + 1);
        radars.get(sensor).sees(false);
    }

    /** Long enough after the start to know that nobody sits still anywhere. */
    void knownEmpty() {
        for (String room : Reflex.ROOMS) {
            rule.apply(new Reflex.Request(room, null, null, true));
        }
        clock.pass(Presence.STILL_HOLD);
        radars.values().forEach(r -> r.sees(false));
        timer.fire();
    }

    /** Out of the kitchen at 1.5 m/s, the last step still a good half metre short of the living room. */
    static final double[][] TO_THE_LIVING_ROOM = {{2.0, 7.35}, {2.0, 7.2}, {2.0, 7.05}, {2.0, 6.9}, {2.0, 6.75}, {2.0, 6.6}};

    @Test
    void someoneWalkingUpToARoomLightsItBeforeTheyAreIn() {
        knownEmpty();
        bothSee(COOKING, LIVING, TO_THE_LIVING_ROOM);
        assertThat(room("Living room").present()).isFalse();
        assertThat(switched(true)).as("lit for them already").containsExactly("Kitchen", "Living room");
        bothSee(COOKING, LIVING, new double[] {2.0, 6.4}, new double[] {2.0, 6.2}, new double[] {2.0, 5.9}, new double[] {2.0, 5.7}, new double[] {2.0, 5.5});
        assertThat(room("Living room").present()).isTrue();
        assertThat(switched(true)).as("in it now: nothing is sent again").containsExactly("Kitchen", "Living room");
        clock.pass(Reflex.AHEAD_FOR);
        assertThat(timer.live()).as("they came").isEmpty();
    }

    @Test
    void aRoomLitAheadGoesOffAgainWhenNobodyComesIn() {
        knownEmpty();
        bothSee(COOKING, LIVING, TO_THE_LIVING_ROOM);
        assertThat(timer.seconds).isEqualTo(Reflex.AHEAD_FOR);
        timer.fire();
        assertThat(switched(false)).as("at once, not after the off wait").containsExactly("Living room");
        radars.get(LIVING).lost();
        radars.get(COOKING).lost();
        clock.pass(5);
        bothSee(COOKING, LIVING, TO_THE_LIVING_ROOM);
        assertThat(switched(true)).as("not from that side again so soon").containsExactly("Kitchen", "Living room");
        radars.get(LIVING).lost();
        radars.get(COOKING).lost();
        clock.pass(Reflex.AHEAD_NOT);
        bothSee(COOKING, LIVING, TO_THE_LIVING_ROOM);
        assertThat(switched(true).stream().filter("Living room"::equals)).hasSize(2);
    }

    /** 2027-01-02: the wait ended as they walked back up to it, and the light went off and on again in the same instant. */
    @Test
    void aRoomStillLitDoesNotGoDarkInFrontOfSomeoneComingBack() {
        knownEmpty();
        bothSee(COOKING, LIVING, TO_THE_LIVING_ROOM);
        bothSee(COOKING, LIVING, new double[] {2.0, 6.4}, new double[] {2.0, 6.2}, new double[] {2.0, 5.9}, new double[] {2.0, 5.7}, new double[] {2.0, 5.5});
        bothSee(COOKING, LIVING, new double[] {2.0, 5.7}, new double[] {2.0, 5.9}, new double[] {2.0, 6.2}, new double[] {2.0, 6.5}, new double[] {2.0, 6.8},
                new double[] {2.0, 7.1}, new double[] {2.0, 7.35}, new double[] {2.0, 7.4}, new double[] {2.0, 7.4});
        Instant goesOff = room("Living room").offAt();
        assertThat(goesOff).as("empty, on its wait").isNotNull();
        clock.now = goesOff.minusMillis(550);
        bothSee(COOKING, LIVING, TO_THE_LIVING_ROOM);
        timer.fireDue();
        assertThat(room("Living room").present()).isFalse();
        assertThat(switched(false)).as("they are on their way in").doesNotContain("Living room");
        clock.pass(Reflex.AHEAD_FOR);
        timer.fireDue();
        assertThat(switched(false)).as("nobody came in").contains("Living room");
    }

    @Test
    void eachRoomHasItsOwnLightAhead() {
        assertThat(rule.state().ahead()).as("many only pass the living room").isEqualTo(Map.of("Living room", false, "Kitchen", true, "Bedroom", true));
        knownEmpty();
        assertThat(rule.state().ahead().values()).containsOnly(true);
        rule.apply(new Reflex.Request("Living room", null, null, false));
        assertThat(rule.state().ahead()).isEqualTo(Map.of("Living room", false, "Kitchen", true, "Bedroom", true));
        bothSee(COOKING, LIVING, TO_THE_LIVING_ROOM);
        assertThat(switched(true)).containsExactly("Kitchen");
        for (String room : new String[] {null, "All", "Bathroom"}) {
            assertThatThrownBy(() -> rule.apply(new Reflex.Request(room, null, null, true))).isInstanceOf(Reflex.Refused.class);
        }
    }

    /** One sensor alone is too often wrong on where someone is, and a line runs on through a wall. */
    @Test
    void nobodyIsExpectedOnOneSensorsWordNorThroughAWall() {
        knownEmpty();
        walks(COOKING, TO_THE_LIVING_ROOM);
        assertThat(switched(true)).containsExactly("Kitchen");
        bothSee(SLEEPING, LIVING, new double[] {7.0, 1.2}, new double[] {6.85, 1.2}, new double[] {6.7, 1.2}, new double[] {6.55, 1.2},
                new double[] {6.4, 1.2}, new double[] {6.25, 1.2});
        assertThat(switched(true)).containsExactly("Kitchen");
    }

    /** That end counts for the kitchen once someone is there, but many who head for it never go on. */
    @Test
    void headingForTheEndTheLivingRoomSharesDoesNotLightTheKitchenAhead() {
        knownEmpty();
        bothSee(COOKING, LIVING, new double[] {2.0, 3.85}, new double[] {2.0, 4.0}, new double[] {2.0, 4.15}, new double[] {2.0, 4.3},
                new double[] {2.0, 4.45}, new double[] {2.0, 4.6});
        assertThat(switched(true)).containsExactly("Living room");
        bothSee(COOKING, LIVING, new double[] {2.0, 4.75}, new double[] {2.0, 4.9});
        assertThat(switched(true)).as("now their path ends in the kitchen itself").containsExactly("Living room", "Kitchen");
    }

    /** Whoever put it out left since: coming back in would light it, so walking up to it does too. */
    @Test
    void anEmptyRoomPutOutByHandIsLitAheadAsWell() {
        knownEmpty();
        lights.apply(new Lights.Request("Living room", "room", false, null, null, null, null), LightLog.Source.page("iPhone"));
        bothSee(COOKING, LIVING, TO_THE_LIVING_ROOM);
        assertThat(room("Living room").present()).isFalse();
        assertThat(switched(true)).contains("Living room");
        timer.fire();
        assertThat(switched(false)).as("nobody came in").contains("Living room");
    }

    /** The first the sensors ever see of someone coming home: at the front door, with the range radar not feeling them yet. */
    @Test
    void someoneFirstSeenAtTheFrontDoorIsInAtOnce() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        knownEmpty();
        rangeFeelsNothing(COOKING);
        walks(COOKING, new double[] {2.95, 8.3}, new double[] {2.95, 8.27});
        assertThat(switched(true)).containsExactly("Kitchen");
    }

    /** The same after leaving by that door a while ago: they come back right where the kitchen last had them. */
    @Test
    void someoneBackAtTheFrontDoorTheyLeftByIsInAtOnce() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        knownEmpty();
        still(COOKING);
        walks(COOKING, new double[] {1.5, 6.4}, new double[] {1.8, 6.9});
        clock.pass(Presence.BRIEF);
        walks(COOKING, new double[] {2.2, 7.4}, new double[] {2.6, 7.9}, new double[] {2.95, 8.27});
        radars.get(COOKING).lost();
        kitchenUnfelt(Presence.LOST_WAIT + Reflex.DEFAULT_OFF_AFTER + 60);
        assertThat(switched(false)).as("gone out").containsExactly("Kitchen");
        rangeFeelsNothing(COOKING);
        walks(COOKING, new double[] {2.95, 8.3}, new double[] {2.95, 8.27});
        assertThat(switched(true)).containsExactly("Kitchen", "Kitchen");
    }

    /** The same, first seen in the middle of the floor: a tracker makes such people up, so the range radar has its say. */
    @Test
    void someoneFirstSeenElsewhereWaitsForTheRangeRadar() {
        ExampleHome.waysOut(BATHROOM_DOOR, FRONT_DOOR);
        knownEmpty();
        rangeFeelsNothing(COOKING);
        walks(COOKING, new double[] {1.5, 7.0}, new double[] {1.5, 6.97}, new double[] {1.5, 6.8}, new double[] {1.5, 6.6}, new double[] {1.5, 6.4});
        assertThat(switched(true)).isEmpty();
    }

    /** From the living room to the bedroom's door at 1.5 m/s, the last step still outside it. */
    static final double[][] TO_THE_BEDROOM = {{4.0, 2.8}, {4.15, 2.8}, {4.3, 2.8}, {4.45, 2.8}, {4.6, 2.8}, {4.75, 2.8}, {4.9, 2.8}};

    @Test
    void theEmptyBedroomLightsAsSomeoneWalksUpToItsDoor() {
        knownEmpty();
        bedroomFollows();
        bothSee(SLEEPING, LIVING, TO_THE_BEDROOM);
        assertThat(room("Bedroom").present()).isFalse();
        assertThat(bedroomLit()).isEqualTo(1);
        bothSee(SLEEPING, LIVING, new double[] {4.7, 2.8}, new double[] {4.4, 2.8}, new double[] {4.0, 2.8}, new double[] {3.6, 2.8});
        timer.fire();
        assertThat(switched(false)).as("nobody came in").contains("Bedroom");
    }

    /** Their own tracker misses them as they come in, and one further off alone has them there when the wait is over. */
    @Test
    void theBedroomStaysLitForSomeoneInItOnlyAnotherSensorSees() {
        knownEmpty();
        bedroomFollows();
        bothSee(SLEEPING, LIVING, TO_THE_BEDROOM);
        assertThat(bedroomLit()).isEqualTo(1);
        radars.get(SLEEPING).lost();
        walks(LIVING, new double[] {5.1, 2.8}, new double[] {5.3, 2.8}, new double[] {5.5, 2.8});
        still(SLEEPING);
        assertThat(room("Bedroom").present()).as("not counted in it yet").isFalse();
        assertThat(home.now().people()).as("one sensor's word").noneMatch(p -> p.sure());
        timer.fire();
        assertThat(switched(false)).doesNotContain("Bedroom");
        radars.get(LIVING).lost();
        clock.pass(5);
        radars.values().forEach(r -> r.sees(false));
        timer.fire();
        assertThat(switched(false)).as("nobody there any more").contains("Bedroom");
    }

    @Test
    void theBedroomIsNotLitAheadWithItsLightAheadOff() {
        knownEmpty();
        bedroomFollows();
        rule.apply(new Reflex.Request("Bedroom", null, null, false));
        bothSee(SLEEPING, LIVING, TO_THE_BEDROOM);
        assertThat(bedroomLit()).isZero();
    }

    /** Someone lies in there in the dark: whoever walks up to the door does not wake them. */
    @Test
    void theBedroomIsNotLitAheadWithSomeoneAsleepInIt() {
        for (String room : Reflex.ROOMS) {
            rule.apply(new Reflex.Request(room, null, null, true));
        }
        walksToBed(1);
        rule.apply(new Reflex.Request("Bedroom", true, null));
        long before = bedroomLit();
        for (double[] s : TO_THE_BEDROOM) {
            sees(COOKING, s);
            sees(LIVING, new double[] {s[0] + 0.1, s[1]});
            clock.now = clock.now.plusMillis(100);
        }
        assertThat(bedroomLit()).isEqualTo(before).isZero();
    }

    /** The last sensor with any view of the kitchen is gone: whoever is in it cannot be told, so its light stays. */
    @Test
    void aRoomNoSensorHasAViewOfIsLeftAsItIs() {
        walks(COOKING, STEP_FROM_COUNTER, COUNTER);
        radars.get(COOKING).lost();
        radars.get(COOKING).offline();
        radars.get(LIVING).offline();
        assertThat(home.now().rooms().get(FloorPlan.Room.KITCHEN).is()).isEqualTo(Presence.Is.UNKNOWN);
        for (int i = 0; i < 100; i++) {
            clock.pass(60);
            nobodyStill(SLEEPING);
        }
        timer.fire();
        assertThat(switched(false)).doesNotContain("Kitchen");
    }

    @Test
    void everyRoomFollowsOrStopsTogether() {
        rule.apply(new Reflex.Request("All", true, null));
        assertThat(rule.state().auto().values()).containsOnly(true);
        assertThat(rule.following().auto()).isEqualTo(rule.state().auto());
        rule.apply(new Reflex.Request("All", false, null));
        assertThat(rule.state().auto().values()).containsOnly(false);
    }
}
