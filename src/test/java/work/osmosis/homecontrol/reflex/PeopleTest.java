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

/** Every sensor's sightings, put on the example home's floor and joined into people. */
class PeopleTest {

    /** Three sensors: one in the living room's corner, one in the bedroom's, one at the kitchen's end, each facing in. */
    final Map<Integer, Placement> hangs = new HashMap<>(Map.of(
            1, new Placement(0.4, 0.4, 2.3, 45), 2, new Placement(8.6, 0.4, 2.3, 135), 3, new Placement(0.6, 8.6, 2.3, 300)));
    final Map<Integer, Reading> says = new HashMap<>();
    final People people = new People(() -> List.of(1, 2, 3), says::get, hangs::get);

    /** A sensor sees people at these floor spots, each a little off, as a tracker is. */
    void sees(int sensor, double... spots) {
        List<Reading.Target> targets = new java.util.ArrayList<>();
        for (int i = 0; i < spots.length; i += 2) {
            double[] t = hangs.get(sensor).sees(spots[i], spots[i + 1]);
            targets.add(new Reading.Target(i / 2 + 1, t[0], t[1], 0, 0.36));
        }
        says.put(sensor, new Reading(true, Instant.EPOCH, new Reading.Tracker(!targets.isEmpty(), false, false, targets), null, null));
    }

    @Test
    void onePersonHeldByTwoSensorsIsOnePerson() {
        sees(1, 2.0, 2.0);
        sees(2, 2.4, 2.2);
        sees(3);
        assertThat(people.now()).singleElement().satisfies(p -> {
            assertThat(p.room()).isEqualTo(LIVING_ROOM);
            assertThat(p.sensors()).containsExactly(1, 2);
            assertThat(p.x()).isCloseTo(2.2, org.assertj.core.data.Offset.offset(0.02));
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
        assertThat(People.merge(new double[][] {{1, 2.0, 2.0}, {1, 3.2, 2.0}, {2, 2.8, 2.0}}))
                .extracting(People.Person::x).containsExactly(2.0, 3.0);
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
