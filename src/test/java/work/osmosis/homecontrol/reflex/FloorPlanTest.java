package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;
import static work.osmosis.homecontrol.reflex.FloorPlan.Room.BEDROOM;
import static work.osmosis.homecontrol.reflex.FloorPlan.Room.KITCHEN;
import static work.osmosis.homecontrol.reflex.FloorPlan.Room.LIVING_ROOM;
import static work.osmosis.homecontrol.reflex.FloorPlan.Room.NONE;

import org.junit.jupiter.api.Test;

class FloorPlanTest {
    static FloorPlan.Room room(double x, double z) {
        return FloorPlan.room(new double[] {x, z});
    }

    static FloorPlan.Room clearlyIn(double x, double z) {
        return FloorPlan.clearlyIn(new double[] {x, z});
    }

    /** The three areas as the example home file draws them. */
    @Test
    void theAreasAreTheThreeOnThePlan() {
        assertThat(room(2.0, 2.0)).isEqualTo(LIVING_ROOM);
        assertThat(room(3.0, 5.5)).as("the living room's far end is in the living room").isEqualTo(LIVING_ROOM);
        assertThat(room(3.0, 6.5)).as("past the bedroom's end line the kitchen begins").isEqualTo(KITCHEN);
        assertThat(room(1.5, 8.0)).isEqualTo(KITCHEN);
        assertThat(room(3.5, 7.0)).as("the kitchen runs up to the bathroom wall").isEqualTo(KITCHEN);
        assertThat(room(8.0, 2.5)).isEqualTo(BEDROOM);
        assertThat(room(5.5, 7.0)).as("past the bathroom wall is no area").isEqualTo(NONE);
        assertThat(room(8.5, 7.5)).as("nor the far corner").isEqualTo(NONE);
    }

    /** The plan names the living room's end by the kitchen as lighting both rooms. */
    @Test
    void theLivingRoomsEndByTheKitchenCountsForBoth() {
        double[] sharedEnd = {3.0, 5.5}, seat = {1.5, 2.0};
        assertThat(FloorPlan.room(sharedEnd)).as("still the living room").isEqualTo(LIVING_ROOM);
        assertThat(FloorPlan.counts(LIVING_ROOM, sharedEnd)).isTrue();
        assertThat(FloorPlan.counts(KITCHEN, sharedEnd)).isTrue();
        assertThat(FloorPlan.clearlyCounts(KITCHEN, sharedEnd)).isTrue();
        assertThat(FloorPlan.counts(KITCHEN, seat)).isFalse();
        assertThat(FloorPlan.clearlyAway(KITCHEN, seat)).isTrue();
        assertThat(FloorPlan.clearlyAway(KITCHEN, sharedEnd)).isFalse();
        assertThat(FloorPlan.clearlyAway(LIVING_ROOM, sharedEnd)).isFalse();
        assertThat(FloorPlan.counts(BEDROOM, sharedEnd)).isFalse();
        assertThat(FloorPlan.counts(KITCHEN, new double[] {8.0, 5.5})).as("the bedroom beside it is not shared").isFalse();
        assertThat(FloorPlan.clearlyCounts(KITCHEN, new double[] {3.0, 5.2})).as("a hair past its line").isFalse();
        assertThat(FloorPlan.clearlyAway(KITCHEN, new double[] {3.0, 4.8})).as("a hair short of it").isFalse();
    }

    /** The plan names the doors that lead out of every sensor's sight; a step from one, someone may have gone through it. */
    @Test
    void someoneAwayFromEveryWayOutCannotHaveLeftUnseen() {
        double[] counter = {2.0, 7.6};
        assertThat(FloorPlan.keptIn(counter)).as("the plan names no ways out: nobody can tell").isFalse();
        work.osmosis.homecontrol.home.ExampleHome.waysOut(new double[] {4.0, 6.5, 4.0, 7.4}, new double[] {2.5, 8.7, 3.4, 8.7});
        assertThat(FloorPlan.keptIn(counter)).isTrue();
        assertThat(FloorPlan.keptIn(new double[] {2.0, 2.0})).as("the couch").isTrue();
        assertThat(FloorPlan.keptIn(new double[] {3.4, 7.0})).as("0.6 m from the bathroom's door").isFalse();
        assertThat(FloorPlan.keptIn(new double[] {3.5, 8.3})).as("past the end of the bathroom's door, near all the same").isFalse();
        assertThat(FloorPlan.keptIn(new double[] {2.9, 8.0})).as("0.7 m from the front door").isFalse();
        assertThat(FloorPlan.keptIn(new double[] {2.8, 7.0})).as("more than a metre from both").isTrue();
    }

    /** Of the ways out, only the one in the home's outer wall is the front door. */
    @Test
    void onlyTheDoorInTheOuterWallIsTheFrontDoor() {
        double[] justIn = {2.9, 8.0};
        assertThat(FloorPlan.atFrontDoor(justIn)).as("the plan names no ways out").isFalse();
        work.osmosis.homecontrol.home.ExampleHome.waysOut(new double[] {4.0, 6.5, 4.0, 7.4}, new double[] {2.5, 8.7, 3.4, 8.7});
        assertThat(FloorPlan.atFrontDoor(justIn)).isTrue();
        assertThat(FloorPlan.atFrontDoor(new double[] {3.4, 7.0})).as("by the bathroom's door").isFalse();
        assertThat(FloorPlan.atFrontDoor(new double[] {2.0, 7.6})).as("at the counter").isFalse();
    }

    /** A bedroom door that opens on the end the kitchen shares: whoever stops in the doorway is still under the kitchen's lights. */
    @Test
    void theDoorwayIsNearTheKitchenWhereItOpensOnTheEndTheKitchenShares() {
        assertThat(FloorPlan.near(KITCHEN, new double[] {5.7, 2.8})).as("the example's door opens on the living room's own floor").isFalse();
        work.osmosis.homecontrol.home.ExampleHome.doorAt(5.1, 5.9);
        double[] inTheDoorway = {5.7, 5.5};
        assertThat(FloorPlan.near(KITCHEN, inTheDoorway)).isTrue();
        assertThat(FloorPlan.near(BEDROOM, inTheDoorway)).isTrue();
        assertThat(FloorPlan.near(LIVING_ROOM, inTheDoorway)).isTrue();
        assertThat(FloorPlan.near(KITCHEN, new double[] {6.4, 5.5})).as("well into the bedroom").isFalse();
    }

    /** Walking in needs no margin, but the end the kitchen shares is no way into it. */
    @Test
    void someoneWalkingInHasEnteredOncePastTheLine() {
        assertThat(FloorPlan.enters(KITCHEN, new double[] {2.0, 6.05})).isTrue();
        assertThat(FloorPlan.enters(KITCHEN, new double[] {3.0, 5.2})).as("a hair past the shared end's line").isFalse();
        assertThat(FloorPlan.enters(KITCHEN, new double[] {3.0, 5.4})).isTrue();
        assertThat(FloorPlan.enters(LIVING_ROOM, new double[] {2.0, 5.95})).isTrue();
        assertThat(FloorPlan.enters(LIVING_ROOM, new double[] {2.0, 6.05})).isFalse();
    }

    /** Someone taken to be in an area has left it once they are a step out of it, inside the home. */
    @Test
    void leavingNeedsAStepOut() {
        assertThat(FloorPlan.near(LIVING_ROOM, new double[] {2.0, 6.2})).isTrue();
        assertThat(FloorPlan.gone(LIVING_ROOM, new double[] {2.0, 6.2})).isFalse();
        assertThat(FloorPlan.gone(LIVING_ROOM, new double[] {2.0, 6.5})).isTrue();
        assertThat(FloorPlan.gone(BEDROOM, new double[] {5.3, 2.5})).as("in its doorway").isFalse();
        assertThat(FloorPlan.gone(BEDROOM, new double[] {4.0, 2.5})).isTrue();
        assertThat(FloorPlan.gone(LIVING_ROOM, new double[] {2.0, 12.0})).as("out of the home is no place at all").isFalse();
    }

    @Test
    void anAreaReachesToItsFurthestCorner() {
        assertThat(FloorPlan.reach(LIVING_ROOM, 0.3, 0.3)).isCloseTo(Math.hypot(5.2, 5.7), org.assertj.core.api.Assertions.within(0.01));
        assertThat(FloorPlan.reach(NONE, 0.3, 0.3)).isZero();
    }

    @Test
    void againstAnOuterWallIsStillInsideButFurtherOutIsNot() {
        assertThat(room(0.0, 2.0)).as("against the side wall, read inside it").isEqualTo(LIVING_ROOM);
        assertThat(clearlyIn(0.0, 2.0)).as("an outer wall is no way out, so no margin").isEqualTo(LIVING_ROOM);
        assertThat(room(-0.3, 2.0)).isEqualTo(NONE);
        assertThat(room(3.0, 9.3)).isEqualTo(NONE);
    }

    @Test
    void theDoorwayIsTheGapInTheBedroomWallAndNoArea() {
        assertThat(room(5.5, 2.5)).isEqualTo(NONE);
        assertThat(room(5.0, 3.0)).as("on the living-room side of the gap").isEqualTo(NONE);
        assertThat(room(5.4, 3.4)).as("the gap's far end").isEqualTo(NONE);
        assertThat(room(5.3, 3.7)).as("beside the wall's far piece, past the gap").isEqualTo(LIVING_ROOM);
        assertThat(room(4.8, 2.5)).as("0.7 m from the door").isEqualTo(LIVING_ROOM);
        assertThat(clearlyIn(4.8, 2.5)).as("not yet clearly in").isEqualTo(NONE);
        assertThat(clearlyIn(4.5, 2.5)).isEqualTo(LIVING_ROOM);
    }

    @Test
    void clearlyInNeedsAStepPastEveryWallAndLineSharedWithAnotherArea() {
        assertThat(room(5.3, 4.2)).isEqualTo(LIVING_ROOM);
        assertThat(clearlyIn(5.3, 4.2)).as("0.2 m from the bedroom wall").isEqualTo(NONE);
        assertThat(room(5.6, 4.2)).isEqualTo(BEDROOM);
        assertThat(clearlyIn(5.6, 4.2)).as("a hair past the bedroom wall").isEqualTo(NONE);
        assertThat(room(2.0, 6.1)).isEqualTo(KITCHEN);
        assertThat(clearlyIn(2.0, 6.1)).as("0.1 m past the line where the kitchen begins").isEqualTo(NONE);
        assertThat(room(2.0, 5.85)).isEqualTo(LIVING_ROOM);
        assertThat(clearlyIn(2.0, 5.85)).as("0.15 m before the line").isEqualTo(NONE);
        assertThat(clearlyIn(2.0, 6.4)).isEqualTo(KITCHEN);
        assertThat(clearlyIn(2.0, 5.6)).isEqualTo(LIVING_ROOM);
        assertThat(clearlyIn(7.0, 6.1)).as("just past the bedroom's end wall").isEqualTo(NONE);
        assertThat(room(3.85, 7.0)).as("0.15 m from the bathroom wall").isEqualTo(KITCHEN);
        assertThat(clearlyIn(3.85, 7.0)).isEqualTo(NONE);
        assertThat(clearlyIn(3.5, 7.0)).isEqualTo(KITCHEN);
    }

    /** Someone lying in the bedroom against its wall, read through the wall on the living-room side of it. */
    @Test
    void theBedIsSeenShortOfTheWallAndCountsAsTheBedroom() {
        assertThat(room(4.9, 0.9)).as("a reading just through the wall").isEqualTo(BEDROOM);
        assertThat(room(4.7, 1.3)).as("another reading just through the wall").isEqualTo(BEDROOM);
        assertThat(clearlyIn(4.7, 1.3)).as("and no arrival in the living room").isEqualTo(NONE);
        assertThat(clearlyIn(5.3, 1.0)).isEqualTo(BEDROOM);
        assertThat(clearlyIn(3.7, 1.2)).as("a spot well inside the living room there").isEqualTo(LIVING_ROOM);
        assertThat(clearlyIn(4.1, 0.8)).isEqualTo(LIVING_ROOM);
        assertThat(room(5.3, 4.2)).as("further from the window the wall stays where it is").isEqualTo(LIVING_ROOM);
    }

    @Test
    void withNoPlanNoSpotIsInAnyArea() {
        work.osmosis.homecontrol.home.Home.use(null);
        try {
            assertThat(room(2.0, 3.0)).isEqualTo(NONE);
            assertThat(FloorPlan.planned()).isFalse();
        } finally {
            work.osmosis.homecontrol.home.ExampleHome.useIt();
        }
    }
}
