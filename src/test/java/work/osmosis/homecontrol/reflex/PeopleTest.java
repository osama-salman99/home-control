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
            says.replaceAll((n, r) -> new Reading(r.online(), Instant.ofEpochMilli(now), r.tracker(), null, null));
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
        says.put(sensor, new Reading(true, Instant.ofEpochMilli(now), new Reading.Tracker(!targets.isEmpty(), false, false, targets), null, null));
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
}
