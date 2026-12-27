package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;
import static work.osmosis.homecontrol.reflex.FloorPlan.Room.BEDROOM;
import static work.osmosis.homecontrol.reflex.FloorPlan.Room.KITCHEN;
import static work.osmosis.homecontrol.reflex.FloorPlan.Room.LIVING_ROOM;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.sensor.Reading;

/** Every sensor's sightings, put on the example home's floor and followed into people, each counted once. */
class PeopleTest {

    /** Three sensors: one in the living room's corner, one in the bedroom's, one at the kitchen's end, each facing in. */
    final Map<Integer, Placement> hangs = new HashMap<>(Map.of(
            1, new Placement(0.4, 0.4, 2.3, 45), 2, new Placement(8.6, 0.4, 2.3, 135), 3, new Placement(0.6, 8.6, 2.3, 300)));
    final Map<Integer, Reading> says = new HashMap<>();
    final People people = new People(() -> List.of(1, 2, 3), says::get, hangs::get);

    /** The readings' clock, in ms. */
    long now;

    /** Time goes by a fifth of a second at a time; each sensor says something every time, as they do. */
    void pass(double seconds, Runnable each) {
        for (int i = 0; i < Math.round(seconds * 5); i++) {
            now += 200;
            says.replaceAll((n, r) -> new Reading(r.online(), Instant.ofEpochMilli(now), r.tracker(), r.range(), null));
            each.run();
            people.look();
        }
    }

    /** As much as a body sways while it stands: the tracker's numbers change a little every time. */
    double sway() {
        return now / 200 % 2 == 0 ? 0.02 : -0.02;
    }

    /** A sensor sees people at these floor spots, each a little off, as a tracker is. */
    void sees(int sensor, double... spots) {
        List<Reading.Target> targets = new java.util.ArrayList<>();
        for (int i = 0; i < spots.length; i += 2) {
            double[] t = hangs.get(sensor).sees(spots[i], spots[i + 1]);
            targets.add(new Reading.Target(i / 2 + 1, t[0], t[1], 0, 0.36));
        }
        Reading before = says.get(sensor);
        says.put(sensor, new Reading(true, Instant.ofEpochMilli(now), new Reading.Tracker(!targets.isEmpty(), false, false, targets),
                before == null ? null : before.range(), null));
    }

    /** What a sensor's range radar feels of someone still at a floor spot, and only a room's murmur everywhere else. */
    void feels(int sensor, double x, double z, int strength) {
        Placement p = hangs.get(sensor);
        int at = (int) (Math.hypot(Math.hypot(x - p.x(), z - p.z()), p.drop()) / 0.75);
        List<Integer> still = java.util.stream.IntStream.range(0, 14).mapToObj(g -> g == at ? strength : 4).toList();
        Reading before = says.get(sensor);
        says.put(sensor, new Reading(true, Instant.ofEpochMilli(now), before.tracker(),
                new Reading.Range(false, false, false, null, null, null, null, 0.75, still, still), null));
    }

    /** Someone lies down in the bedroom, by its sensor, and goes still: the tracker drops them after a while, the range radar feels them. */
    void goesToSleep() {
        sees(1);
        sees(2);
        sees(3);
        pass(2, () -> sees(2, 7.5 + sway(), 2.5));
        pass(36, () -> feels(2, 7.5, 2.5, 60));
        sees(2);
        pass(5, () -> feels(2, 7.5, 2.5, 60));
    }

    @Test
    void onePersonHeldByTwoSensorsIsOnePerson() {
        sees(1, 3.2, 2.0);
        sees(2, 3.6, 2.2);
        sees(3);
        assertThat(people.now()).singleElement().satisfies(p -> {
            assertThat(p.room()).isEqualTo(LIVING_ROOM);
            assertThat(p.sensors()).containsExactly(1, 2);
            assertThat(p.x()).isCloseTo(3.4, org.assertj.core.data.Offset.offset(0.02));
            assertThat(p.z()).isCloseTo(2.1, org.assertj.core.data.Offset.offset(0.02));
        });
        assertThat(people.areas()).containsExactly("LIVING_ROOM");
    }

    @Test
    void peopleInDifferentRoomsAreCountedWhereTheyAre() {
        sees(1, 2.0, 2.0);
        sees(2, 8.0, 2.5, 2.3, 2.2);
        sees(3, 1.5, 8.0);
        assertThat(people.now()).extracting(People.Person::room).containsExactly(LIVING_ROOM, KITCHEN, BEDROOM);
        assertThat(people.areas()).containsExactly("BEDROOM", "KITCHEN", "LIVING_ROOM");
    }

    @Test
    void twoPeopleOneSensorTellsApartStayTwo() {
        // Side by side on the couch: one sensor holds both, the other only one of them.
        sees(1, 2.0, 2.0, 2.5, 2.0);
        sees(2, 2.1, 2.1);
        List<People.Person> seen = people.now();
        assertThat(seen).hasSize(2);
        assertThat(seen).extracting(p -> p.sensors().size()).containsExactlyInAnyOrder(1, 2);
        assertThat(people.areas()).containsExactly("LIVING_ROOM", "LIVING_ROOM");
    }

    @Test
    void theClosestTwoAreJoinedFirst() {
        // Sensor 2's sighting lies between sensor 1's two people, nearer the second.
        sees(1, 3.0, 2.0, 4.2, 2.0);
        sees(2, 3.8, 2.0);
        assertThat(people.now()).extracting(People.Person::x).containsExactly(3.0, 4.0);
    }

    /** Standing at the line between two rooms, a position wanders over it by itself. */
    @Test
    void someoneStandingAtALineStaysInTheRoomTheyWalkedInto() {
        sees(1);
        sees(2);
        double[] z = {7.6};
        pass(3, () -> sees(3, 2.0, z[0] = Math.max(6.1, z[0] - 0.2)));
        pass(10, () -> {
            sees(3, 2.0, 6.0 + 4 * sway());
            assertThat(people.areas()).containsExactly("KITCHEN");
        });
        // A step past it, they are in the other room.
        pass(1, () -> sees(3, 2.0 + sway(), 5.5));
        assertThat(people.areas()).containsExactly("LIVING_ROOM");
    }

    @Test
    void onePersonTwoSensorsPutMoreThanAMetreApartIsOnePerson() {
        // Half way between them, where both are at their least sure, one puts them 1.2 m from where the other does.
        pass(5, () -> {
            sees(1, 3.9 + sway(), 2.5);
            sees(2, 5.1 + sway(), 2.5);
            assertThat(people.now()).hasSize(1);
        });
    }

    @Test
    void aGhostBesideSomeoneIsNobody() {
        // Sensor 2 shows a second target beside the real one all the way; sensor 1, closest to both, sees one person.
        pass(1, () -> sees(1, 2.0 + sway(), 1.5));
        double[] z = {1.5};
        pass(4, () -> {
            z[0] += 0.05;
            sees(1, 2.0, z[0]);
            sees(2, 2.0, z[0], 3.4, z[0]);
        });
        pass(10, () -> {
            sees(1, 2.0 + sway(), z[0]);
            sees(2, 2.0 + sway(), z[0], 3.4 + sway(), z[0]);
            assertThat(people.now()).singleElement().satisfies(p -> assertThat(p.x()).isCloseTo(2.0, org.assertj.core.data.Offset.offset(0.1)));
        });
    }

    /** The tracker splits one person in two, a step and a half apart, and the second half stays behind dead still. */
    @Test
    void aTargetThatSplitOffSomeoneAndStoppedIsNobodyWhileTheyMove() {
        sees(2);
        sees(3);
        pass(3, () -> sees(1, 2.0 + sway(), 2.0));
        double[] x = {3.0};
        pass(2.4, () -> sees(1, 2.0 + sway(), 2.0, x[0] += 0.06, 2.0));
        assertThat(people.now()).as("it may be someone who came in").hasSize(2);
        pass(2.2, () -> sees(1, 2.0 + sway(), 2.0, x[0], 2.0));
        pass(20, () -> {
            sees(1, 2.0 + sway(), 2.0, x[0], 2.0);
            assertThat(people.now()).singleElement().satisfies(p -> assertThat(p.x()).isCloseTo(2.0, org.assertj.core.data.Offset.offset(0.1)));
        });
        // It moves after all: someone, at once.
        pass(0.4, () -> sees(1, 2.0 + sway(), 2.0, x[0] + sway(), 2.0));
        assertThat(people.now()).hasSize(2);
    }

    /** The two halves come together, and the first one, the older, is left behind as the other walks on. */
    @Test
    void aTargetSomeoneWalkedAwayFromIsNobody() {
        sees(2);
        sees(3);
        pass(3, () -> sees(1, 2.0 + sway(), 2.0));
        double[] z = {3.4};
        pass(2, () -> sees(1, 2.0 + sway(), 2.0, 2.0 + sway(), z[0]));
        assertThat(people.now()).hasSize(2);
        pass(1.2, () -> sees(1, 2.0 + sway(), 2.0, 2.0, z[0] -= 0.15));
        pass(3, () -> sees(1, 2.0, 2.0, 2.0, z[0] += 0.2));
        pass(20, () -> {
            sees(1, 2.0, 2.0);
            sees(3, 2.0 + sway(), z[0]);
            assertThat(people.now()).singleElement().satisfies(p -> assertThat(p.z()).isGreaterThan(5));
        });
    }

    /** A tracker cannot tell two bodies less than a metre apart from one it reads twice. */
    @Test
    void someoneNewDoesNotCountUntilTheyAreAMetreFromEverybody() {
        sees(2);
        sees(3);
        pass(3, () -> sees(1, 2.0 + sway(), 2.0));
        pass(8, () -> {
            sees(1, 2.0 + sway(), 2.0, 2.7 + sway(), 2.0);
            assertThat(people.now()).hasSize(1);
        });
        pass(2, () -> sees(1, 2.0 + sway(), 2.0, 3.4 + sway(), 2.0));
        assertThat(people.now()).hasSize(2);
        pass(8, () -> {
            sees(1, 2.0 + sway(), 2.0, 2.7 + sway(), 2.0);
            assertThat(people.now()).as("two known people sitting down side by side stay two").hasSize(2);
        });
    }

    /** The bedroom's own tracker lost them, and one next door still sees them through the wall. */
    @Test
    void someoneTheClosestTrackerMissesIsNoGhostWhileItsRangeRadarFeelsThem() {
        double[] x = {1.0, 0.1};
        Runnable both = () -> {
            x[1] = x[0] > 3 ? -0.1 : x[0] < 1 ? 0.1 : x[1];
            x[0] += x[1];
            sees(3, x[0], 8.0);
            sees(1, 5.8, 1.6 + sway());
        };
        sees(2);
        pass(3, both);
        pass(30, () -> {
            both.run();
            feels(2, 5.8, 1.6, 40);
            assertThat(people.areas()).containsExactly("BEDROOM", "KITCHEN");
        });
        pass(20, () -> {
            both.run();
            feels(2, 5.8, 1.6, 4);
        });
        assertThat(people.areas()).as("felt by nothing: a ghost").containsExactly("KITCHEN");
    }

    @Test
    void aTargetLeftBehindIsNobodyButSomeoneRestingIs() {
        pass(3, () -> {
            sees(1, 2.0 + sway(), 2.0);
            sees(3, 2.0 + sway(), 2.0);
        });
        // They walk to the kitchen; sensor 1's target stays dead still where they were for as long as it can.
        double[] z = {2.0};
        pass(5, () -> {
            z[0] += 0.24;
            sees(3, 2.0, z[0]);
            assertThat(people.now()).hasSize(1);
        });
        pass(30, () -> {
            sees(3, 2.0 + sway(), 8.0);
            assertThat(people.now()).singleElement().satisfies(p -> assertThat(p.room()).isEqualTo(KITCHEN));
        });
        // Resting: as still as that, and nobody seen elsewhere.
        sees(3);
        pass(3, () -> sees(1, 2.0 + sway(), 2.0));
        pass(35, () -> assertThat(people.areas()).containsExactly("LIVING_ROOM"));
    }

    @Test
    void someoneRestingStaysWhileAnotherWalks() {
        pass(3, () -> {
            sees(1, 2.0 + sway(), 2.0);
            sees(3, 2.0 + sway(), 8.0);
        });
        // The one in the living room lies dead still; the other walks about the kitchen.
        sees(1, 2.0, 2.0);
        double[] x = {2.0, 0.1};
        pass(30, () -> {
            x[1] = x[0] > 3 ? -0.1 : x[0] < 1.5 ? 0.1 : x[1];
            x[0] += x[1];
            sees(3, x[0], 8.0);
            assertThat(people.areas()).containsExactly("KITCHEN", "LIVING_ROOM");
        });
    }

    @Test
    void aTargetFromBeyondASensorsReachCountsButDoesNotPullThePersonAway() {
        sees(1, 2.0, 2.0);
        sees(2, 2.0, 2.6);
        assertThat(people.now()).singleElement().satisfies(p -> {
            assertThat(p.sensors()).containsExactly(1, 2);
            assertThat(p.z()).isCloseTo(2.0, org.assertj.core.data.Offset.offset(0.02));
        });
    }

    @Test
    void twoPeopleAMetreApartStayTwo() {
        // Side by side for a minute, the other sensor only ever seeing one of them.
        pass(60, () -> {
            sees(1, 2.0 + sway(), 2.0, 3.0 + sway(), 2.0);
            sees(2, 2.4 + sway(), 2.1);
            assertThat(people.now()).hasSize(2);
        });
    }

    @Test
    void someoneTheClosestSensorHasSeenIsNotTakenForAGhostBehindAnother() {
        pass(8, () -> {
            sees(1, 2.0 + sway(), 2.0, 3.4 + sway(), 2.0);
            sees(2, 2.0 + sway(), 2.0, 3.4 + sway(), 2.0);
        });
        pass(30, () -> {
            sees(1, 2.0 + sway(), 2.0);
            sees(2, 2.0 + sway(), 2.0, 3.4 + sway(), 2.0);
            assertThat(people.now()).hasSize(2);
        });
    }

    @Test
    void twoPeopleInTwoRoomsEachSeenByTwoSensorsAreTwo() {
        pass(20, () -> {
            sees(1, 2.0 + sway(), 2.0, 2.2 + sway(), 7.2);
            sees(2, 2.5 + sway(), 2.4);
            sees(3, 2.0 + sway(), 7.5);
            assertThat(people.areas()).containsExactly("KITCHEN", "LIVING_ROOM");
        });
    }

    @Test
    void theCountDoesNotFlickerWhenATargetDropsOutOrFlashesUp() {
        pass(3, () -> sees(1, 2.0 + sway(), 2.0));
        sees(1);
        pass(0.2, () -> { });
        assertThat(people.now()).hasSize(1);
        pass(1, () -> sees(1, 2.0 + sway(), 2.0));
        pass(1, () -> {
            sees(1, 2.0 + sway(), 2.0, 4.0 + sway(), 2.0);
            assertThat(people.now()).hasSize(1);
        });
        // Who lasts is someone; who is gone for good is gone.
        pass(1, () -> sees(1, 2.0 + sway(), 2.0, 4.0 + sway(), 2.0));
        assertThat(people.now()).hasSize(2);
        sees(1);
        pass(2, () -> { });
        assertThat(people.now()).isEmpty();
    }

    @Test
    void twoPeopleOnlyDifferentSensorsSeePartAsTheyWalkApart() {
        double[] x = {4.4};
        pass(1, () -> {
            sees(1, 3.8, 2.0 + sway());
            sees(2, x[0], 2.0 + sway());
        });
        assertThat(people.now()).hasSize(1);
        pass(3, () -> {
            x[0] += 0.2;
            sees(1, 3.8, 2.0 + sway());
            sees(2, x[0], 2.0 + sway());
        });
        pass(1.6, () -> {
            sees(1, 3.8, 2.0 + sway());
            sees(2, x[0], 2.0 + sway());
        });
        assertThat(people.now()).hasSize(2);
    }

    @Test
    void askingAgainBeforeAnythingNewWasHeardChangesNothing() {
        pass(3, () -> sees(1, 2.0 + sway(), 2.0));
        sees(1, 2.0, 2.0, 4.0, 2.0);
        for (int i = 0; i < 100; i++) {
            assertThat(people.now()).hasSize(1);
        }
        pass(1.6, () -> sees(1, 2.0 + sway(), 2.0, 4.0 + sway(), 2.0));
        assertThat(people.now()).hasSize(2);
    }

    @Test
    void oneMomentIsReadByItselfAndLeavesTheLiveHomeAlone() {
        pass(3, () -> sees(1, 2.0 + sway(), 2.0));
        Map<Integer, Reading> live = new HashMap<>(says);
        // One person two sensors put 1.2 m apart, and one in the kitchen: both count at once, with nothing before it.
        sees(1, 3.9, 2.5);
        sees(2, 5.1, 2.5);
        sees(3, 2.0, 8.0);
        assertThat(People.seen(says, hangs)).extracting(People.Person::room).containsExactly(LIVING_ROOM, KITCHEN);
        // Someone the closest sensor misses just then is still someone.
        sees(1, 3.2, 2.0);
        sees(2, 3.2, 2.0, 4.6, 2.0);
        sees(3);
        assertThat(People.seen(says, hangs)).hasSize(2);
        assertThat(People.seen(Map.of(), hangs)).isEmpty();
        says.putAll(live);
        assertThat(people.areas()).containsExactly("LIVING_ROOM");
    }

    @Test
    void nobodyIsKeptOnceNoSensorAnswers() {
        pass(3, () -> sees(1, 2.0 + sway(), 2.0));
        says.replaceAll((n, r) -> new Reading(false, r.heardAt(), new Reading.Tracker(false, false, false, List.of()), null, null));
        assertThat(people.now()).isEmpty();
    }

    @Test
    void aSensorThatIsOffOrHasNoPlaceAddsNobody() {
        sees(1, 2.0, 2.0);
        sees(2, 8.0, 2.5);
        sees(3, 1.5, 8.0);
        Reading r = says.get(2);
        says.put(2, new Reading(false, r.heardAt(), r.tracker(), null, null));
        hangs.remove(3);
        assertThat(people.areas()).containsExactly("LIVING_ROOM");
        says.remove(1);
        assertThat(people.now()).isEmpty();
    }

    @Test
    void someoneWhoGoesStillStaysWhereTheyWere() {
        goesToSleep();
        // Fast asleep they are only faintly felt, and now and then not at all.
        pass(1200, () -> {
            feels(2, 7.5, 2.5, now % 100_000 < 25_000 ? 4 : 14);
            assertThat(people.now()).singleElement().satisfies(p -> {
                assertThat(p.held()).isTrue();
                assertThat(p.room()).isEqualTo(BEDROOM);
                assertThat(p.sensors()).containsExactly(2);
                assertThat(p.moving()).isFalse();
                assertThat(p.x()).isCloseTo(7.5, org.assertj.core.data.Offset.offset(0.05));
            });
        });
        assertThat(people.now().getFirst().stillFor()).isBetween(1235L, 1245L);
        assertThat(people.areas()).containsExactly("BEDROOM");
    }

    @Test
    void someoneFeltNoLongerIsLetGo() {
        goesToSleep();
        pass(60, () -> feels(2, 7.5, 2.5, 4));
        assertThat(people.now()).isEmpty();
    }

    @Test
    void someoneTheRadarNeverFeltAfterTheTrackersLostThemIsNotKept() {
        // They left, and only a target left behind stood where they were last seen.
        pass(2, () -> sees(2, 7.5 + sway(), 2.5));
        pass(36, () -> feels(2, 7.5, 2.5, 4));
        sees(2);
        pass(4, () -> feels(2, 7.5, 2.5, 4));
        assertThat(people.now()).isEmpty();
    }

    @Test
    void someoneLostWhileWalkingIsNotKept() {
        double[] x = {7.5};
        pass(3, () -> {
            x[0] -= 0.2;
            sees(2, x[0], 2.5);
            feels(2, x[0], 2.5, 60);
        });
        sees(2);
        pass(3, () -> feels(2, x[0], 2.5, 60));
        assertThat(people.now()).isEmpty();
    }

    @Test
    void gettingUpIsNobodyNew() {
        goesToSleep();
        // First seen a little off, then walking to the kitchen, where another sensor takes over.
        double[] at = {7.2, 3.0};
        pass(20, () -> {
            if (at[1] < 7.5) {
                at[0] -= 0.08;
                at[1] += 0.08;
            }
            sees(2, at[0] + sway(), at[1]);
            if (at[1] > 4) {
                sees(3, at[0] + sway(), at[1]);
            }
            feels(2, at[0], at[1], 60);
            assertThat(people.now()).singleElement().satisfies(p -> assertThat(p.held()).isFalse());
        });
        assertThat(people.now().getFirst().room()).isEqualTo(KITCHEN);
    }

    @Test
    void someoneSeenAgainElsewhereIsNotTwo() {
        goesToSleep();
        // Nothing saw them walk: they are seen next in the kitchen, and the bed they left is felt for a while yet.
        pass(100, () -> {
            sees(3, 2.0 + sway(), 7.0);
            feels(2, 7.5, 2.5, now % 100_000 < 80_000 ? 14 : 4);
            assertThat(people.now()).singleElement().satisfies(p -> assertThat(p.room()).isEqualTo(KITCHEN));
        });
    }

    @Test
    void aSleeperAndSomeoneAboutAreTwo() {
        pass(50, () -> {
            sees(2, 7.5 + sway(), 2.5);
            sees(3, 2.0 + sway(), 7.0);
        });
        goesToSleep();
        // The other one was out of sight meanwhile. Back again they are still two, at once.
        pass(2, () -> sees(3, 2.0 + sway(), 7.0));
        pass(300, () -> {
            sees(3, 2.0 + sway(), 7.0);
            feels(2, 7.5, 2.5, 14);
            assertThat(people.areas()).containsExactly("BEDROOM", "KITCHEN");
        });
    }

    @Test
    void someoneNewBesideASleeperCountsOnceTheBedIsFeltForLongEnough() {
        goesToSleep();
        pass(130, () -> {
            sees(3, 2.0 + sway(), 7.0);
            feels(2, 7.5, 2.5, 14);
        });
        assertThat(people.areas()).containsExactly("BEDROOM", "KITCHEN");
    }

    @Test
    void someoneFeltThroughAWallStaysToo() {
        // Last seen a little closer to the other sensor, but it is the bedroom's that saw them and feels them.
        for (int n = 1; n <= 3; n++) {
            sees(n);
            feels(n, 4.4, 1.0, 4);
        }
        pass(2, () -> sees(2, 4.4 + sway(), 1.0));
        pass(36, () -> feels(2, 4.4, 1.0, 20));
        sees(2);
        pass(200, () -> feels(2, 4.4, 1.0, 20));
        assertThat(people.now()).singleElement().satisfies(p -> assertThat(p.sensors()).containsExactly(2));
    }

    @Test
    void aChairSomebodyGotUpFromIsNoThird() {
        pass(50, () -> {
            sees(2, 7.5 + sway(), 2.5);
            sees(3, 2.0 + sway(), 7.0);
        });
        goesToSleep();
        // The other one sits down in the kitchen, and is next seen in the living room while the chair still seems taken.
        pass(3, () -> sees(3, 2.0 + sway(), 7.0));
        pass(40, () -> feels(3, 2.0, 7.0, 60));
        sees(3);
        pass(60, () -> {
            sees(1, 2.0 + sway(), 2.0);
            feels(3, 2.0, 7.0, 60);
            feels(2, 7.5, 2.5, 14);
            assertThat(people.areas()).hasSizeLessThanOrEqualTo(2).contains("LIVING_ROOM");
        });
        assertThat(people.areas()).containsExactly("BEDROOM", "LIVING_ROOM");
    }

    @Test
    void someoneComingIntoAnotherRoomCountsAtOnce() {
        pass(3, () -> sees(1, 2.0 + sway(), 2.0));
        pass(0.6, () -> {
            sees(1, 2.0 + sway(), 2.0);
            sees(2, 8.0 + sway(), 2.5);
        });
        assertThat(people.areas()).containsExactly("BEDROOM", "LIVING_ROOM");
    }

    @Test
    void aPersonKeepsTheirNumberAndHasASpeed() {
        pass(1, () -> sees(2, 7.5 + sway(), 2.5));
        int id = people.now().getFirst().id();
        goesToSleep();
        assertThat(people.now()).singleElement().satisfies(p -> {
            assertThat(p.id()).isEqualTo(id);
            assertThat(p.vx()).isZero();
            assertThat(p.vz()).isZero();
        });
        double[] z = {2.5};
        pass(2, () -> {
            z[0] += 0.2;
            sees(2, 7.5, z[0]);
        });
        assertThat(people.now()).singleElement().satisfies(p -> {
            assertThat(p.id()).isEqualTo(id);
            assertThat(p.vx()).isCloseTo(0, org.assertj.core.data.Offset.offset(0.1));
            assertThat(p.vz()).isCloseTo(1, org.assertj.core.data.Offset.offset(0.1));
        });
    }

    @Test
    void whereSomeoneWasSeenLastBeatsTheChairTheyLeft() {
        for (int n = 1; n <= 3; n++) {
            sees(n);
            feels(n, 2.0, 7.0, 4);
        }
        pass(2, () -> sees(3, 2.0 + sway(), 7.0));
        pass(36, () -> feels(3, 2.0, 7.0, 60));
        sees(3);
        pass(5, () -> feels(3, 2.0, 7.0, 60));
        // Only the further sensor sees them now, and they lie down: it stands dead still, and the chair is still felt.
        pass(5, () -> sees(1, 5.0 + sway(), 1.5));
        pass(20, () -> {
            feels(3, 2.0, 7.0, 60);
            assertThat(people.now()).singleElement().satisfies(p -> assertThat(p.x()).isCloseTo(5.0, org.assertj.core.data.Offset.offset(0.05)));
        });
    }

    private People.Posture posture() {
        return people.now().getFirst().posture();
    }

    @Test
    void someoneStillOnTheBedLiesAndStandsAgainOnceTheyAreUp() {
        sees(1);
        sees(3);
        double[] x = {4.5};
        pass(2, () -> {
            sees(2, x[0] += 0.3, 2.5);
            assertThat(people.now()).allSatisfy(p -> assertThat(p.posture()).isEqualTo(People.Posture.STANDING));
        });
        pass(5, () -> sees(2, 7.5 + sway(), 2.5));
        assertThat(posture()).isEqualTo(People.Posture.LYING);
        // The tracker loses them; what is felt keeps them, lying as before.
        pass(36, () -> feels(2, 7.5, 2.5, 60));
        sees(2);
        pass(60, () -> {
            feels(2, 7.5, 2.5, 60);
            assertThat(posture()).isEqualTo(People.Posture.LYING);
        });
        double[] z = {2.5};
        pass(4, () -> sees(2, 7.5, z[0] += 0.15));
        assertThat(posture()).isEqualTo(People.Posture.STANDING);
    }

    @Test
    void someoneOnTheCouchSitsHoweverMuchTheSensorIsOut() {
        sees(2);
        sees(3);
        sees(1, 2.5, 2.2);
        pass(4, () -> sees(1, 2.5 + sway(), 2.2));
        assertThat(posture()).isEqualTo(People.Posture.SITTING);
        // Read up to 0.6 m beside it, now and then.
        pass(30, () -> {
            sees(1, now % 6000 < 1000 ? 3.0 : 2.5 + sway(), 2.2);
            assertThat(posture()).isEqualTo(People.Posture.SITTING);
        });
    }

    @Test
    void aChairTakesLongerAsPeopleAlsoStandBesideOne() {
        sees(1);
        sees(2);
        sees(3, 2.0, 7.1);
        pass(10, () -> sees(3, 2.0 + sway(), 7.1));
        assertThat(posture()).isEqualTo(People.Posture.STANDING);
        pass(10, () -> sees(3, 2.0 + sway(), 7.1));
        assertThat(posture()).isEqualTo(People.Posture.SITTING);
    }

    @Test
    void someoneStandingStillElsewhereStands() {
        sees(1);
        sees(2);
        sees(3, 3.2, 8.2);
        pass(120, () -> {
            sees(3, 3.2 + sway(), 8.2);
            assertThat(posture()).isEqualTo(People.Posture.STANDING);
        });
    }

    @Test
    void withNoFurnitureNobodyCanTellHowTheyAre() {
        work.osmosis.homecontrol.home.Home h = work.osmosis.homecontrol.home.ExampleHome.HOME;
        work.osmosis.homecontrol.home.Home.use(new work.osmosis.homecontrol.home.Home(h.zone(), h.location(), h.plan(), h.sensor(),
                h.otherSensors(), h.stand(), h.rest(), h.sensorSpots(), null));
        sees(1);
        sees(2, 7.5, 2.5);
        sees(3);
        pass(5, () -> sees(2, 7.5 + sway(), 2.5));
        assertThat(posture()).isNull();
    }

    @Test
    void someoneAsleepIsKeptWhileNoSensorAnswersForAWhile() {
        goesToSleep();
        int id = people.now().getFirst().id();
        // What is felt comes and goes, and it is just gone when the sensors fall silent.
        pass(15, () -> feels(2, 7.5, 2.5, 4));
        Map<Integer, Reading> online = Map.copyOf(says);
        says.replaceAll((n, r) -> new Reading(false, r.heardAt(), r.tracker(), r.range(), null));
        assertThat(people.now()).isEmpty();
        now += 120_000;
        says.putAll(online);
        pass(10, () -> feels(2, 7.5, 2.5, 4));
        pass(20, () -> {
            feels(2, 7.5, 2.5, 60);
            assertThat(people.now()).singleElement().satisfies(p -> assertThat(p.id()).isEqualTo(id));
        });
        // Who left meanwhile is let go as always.
        pass(60, () -> feels(2, 7.5, 2.5, 4));
        assertThat(people.now()).isEmpty();
    }

    @Test
    void afterALongSilenceNobodyIsKnown() {
        goesToSleep();
        now += 700_000;
        pass(1, () -> feels(2, 7.5, 2.5, 60));
        assertThat(people.now()).isEmpty();
    }

    @Test
    void anotherOneGoesOnFromWhatThisOneKnows() {
        goesToSleep();
        People next = new People(() -> List.of(1, 2, 3), says::get, hangs::get);
        assertThat(next.now()).isEmpty();
        next.goOnFrom(people);
        now += 1000;
        feels(2, 7.5, 2.5, 60);
        assertThat(next.now()).singleElement().satisfies(p -> {
            assertThat(p.held()).isTrue();
            assertThat(p.room()).isEqualTo(BEDROOM);
            assertThat(p.posture()).isEqualTo(People.Posture.LYING);
        });
    }

    @Test
    void theSpotSomebodyLeftIsNoSecondPersonForStandingFrozenWhileTheyGoOn() {
        for (int n = 1; n <= 3; n++) {
            sees(n);
            feels(n, 2.0, 7.0, 4);
        }
        pass(5, () -> sees(3, 2.0 + sway(), 7.0));
        // A new target goes on from there, and the first one stays, dead still, until the tracker drops it.
        pass(36, () -> {
            sees(3, 2.02, 7.0, 3.6 + sway(), 6.9);
            feels(3, 2.0, 7.0, 60);
        });
        assertThat(people.now()).as("the tracker shows two").hasSize(2);
        double[] t = hangs.get(3).sees(3.6, 6.9);
        pass(20, () -> {
            says.put(3, new Reading(true, Instant.ofEpochMilli(now), new Reading.Tracker(true, false, false,
                    List.of(new Reading.Target(2, t[0] + sway(), t[1], 0, 0.36))), says.get(3).range(), null));
            feels(3, 2.0, 7.0, 60);
        });
        assertThat(people.now()).hasSize(1);
    }
}
