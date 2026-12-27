package work.osmosis.homecontrol.placement;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.home.ExampleHome;

class PlacementTest {

    /** Where the example home says the sensor first stood. */
    static final Placement START = new Placement(1.0, 2.5, 1.5, 10);
    static final Placement MOVED = new Placement(5.0, 5.5, 2.5, -135);
    /** The first one, faced another way by a walk. */
    static final Placement AIMED = new Placement(1.0, 2.5, 1.5, -135, 2, 0.2, 0.8);
    static final long T0 = Instant.parse("2026-10-01T10:00:00Z").toEpochMilli();
    static final long HOUR = 3_600_000;

    @Test
    void theTrackerAndTheFloorAgreeAlsoForOneThatLeans() {
        for (Placement p : new Placement[] {MOVED, new Placement(5.0, 5.5, 2.5, -135, 9), new Placement(5.0, 5.5, 2.5, -135, -12),
                new Placement(5.0, 5.5, 2.5, -135, -3, 0.2, 0.75)}) {
            double[] t = p.sees(3.5, 2.5), f = p.floor(t[0], t[1]);
            assertThat(f[0]).as("%s", p).isCloseTo(3.5, Offset.offset(1e-9));
            assertThat(f[1]).as("%s", p).isCloseTo(2.5, Offset.offset(1e-9));
        }
    }

    @Test
    void whatTheTrackerReadsWrongIsPutRightFirst() {
        // On the floor's own level, so distances are what they are: 3 m ahead read as 2.8, 45 degrees read as 60.
        Placement p = new Placement(0, 0, 1, 0, 0, 0.2, 0.75);
        assertThat(p.floor(0, 2.8)[0]).isCloseTo(3, Offset.offset(1e-9));
        double[] side = p.floor(2.8 * Math.sin(Math.toRadians(60)), 2.8 * Math.cos(Math.toRadians(60)));
        assertThat(side[0]).isCloseTo(3 * Math.sqrt(0.5), Offset.offset(1e-9));
        assertThat(side[1]).isCloseTo(3 * Math.sqrt(0.5), Offset.offset(1e-9));
        assertThat(p.sees(-2, 0.5)[1]).as("behind it stays behind it").isNegative();
    }

    @Test
    void leaningShiftsWhereSomeoneIsSeenSideways() {
        Placement level = new Placement(0, 0, 2.4, 0), leans = new Placement(0, 0, 2.4, 0, 10);
        assertThat(level.sees(3, 0)[0]).isCloseTo(0, Offset.offset(1e-9));
        // Straight ahead and 1.4 m below: a sensor whose right side dips has them to its right.
        assertThat(leans.sees(3, 0)[0]).isCloseTo(1.4 * Math.sin(Math.toRadians(10)), Offset.offset(1e-9));
    }

    @Test
    void keepsEverySensorsPlaceAcrossARestart(@TempDir Path dir) {
        String file = dir.resolve("placement.json").toString();
        Placements a = new Placements(new ObjectMapper(), file);
        assertThat(a.current()).isEqualTo(START);
        Placement second = new Placement(4, 0.3, 2.3, 120, 8);
        ExampleHome.hanging(Map.of(2, second));
        a.walked(T0, AIMED, 6, 0.123, Map.of(2, second));

        Placements b = new Placements(new ObjectMapper(), file);
        assertThat(b.current()).isEqualTo(AIMED);
        assertThat(b.others()).containsEntry(2, second);
        assertThat(b.state().walked()).isEqualTo(T0);
        assertThat(b.state().recalibrations()).singleElement().satisfies(r -> {
            assertThat(r.spots()).isEqualTo(6);
            assertThat(r.error()).isEqualTo(0.12);
        });
        // Turned right round: what it saw before the walk was seen facing as it did then.
        assertThat(b.at(T0 - 1)).isEqualTo(START);
        assertThat(b.at(T0)).isEqualTo(AIMED);
    }

    @Test
    void aSmallCorrectionHoldsFromWhenItWasHungThere() {
        Placements p = new Placements(new ObjectMapper(), "");
        p.walked(T0, AIMED, 6, 0.1, Map.of());
        Placement finer = new Placement(1.0, 2.5, 1.5, -130, 4, 0.2, 0.8);
        p.walked(T0 + HOUR, finer, 6, 0.1, Map.of());
        assertThat(p.at(T0 + 1)).isEqualTo(finer);
        assertThat(p.at(T0 - 1)).isEqualTo(START);
        assertThat(p.state().since()).isEqualTo(T0);
    }

    @Test
    void aWalkThatLeavesTheLivingRoomsSensorAloneStillPlacesTheOthers() {
        Placements p = new Placements(new ObjectMapper(), "");
        boolean[] told = {false};
        p.watch(() -> told[0] = true);
        ExampleHome.hanging(Map.of(3, MOVED));
        p.walked(T0, null, 1, 0, Map.of(3, MOVED));
        assertThat(p.current()).isEqualTo(START);
        assertThat(p.state().recalibrations()).isEmpty();
        assertThat(p.others()).containsEntry(3, MOVED);
        assertThat(told[0]).isTrue();
        // A walk that found every sensor right as it was still counts as a calibration, and moves nothing.
        told[0] = false;
        p.walked(T0 + HOUR, null, 0, 0, Map.of());
        assertThat(p.state().walked()).isEqualTo(T0 + HOUR);
        assertThat(told[0]).isFalse();
    }

    /** The file as it was written before the lean, the other sensors and the walk: read as it is, the rest dropped. */
    @Test
    void readsTheFileFromBeforeTheWalk(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("placement.json");
        Files.writeString(file, """
                {"placement": {"x": 5.0, "z": 5.5, "height": 2.5, "facing": -135.0}, "since": 1759312800000,
                 "relearn": null, "check": {"at": 1759312800000, "spots": 5, "error": 0.2, "moved": false},
                 "recalibrations": [{"at": 1759312800000, "movedAt": 1759312800000, "why": "you said you had moved it",
                  "from": {"x": 1.0, "z": 2.5, "height": 1.5, "facing": 10.0},
                  "to": {"x": 5.0, "z": 5.5, "height": 2.5, "facing": -135.0}, "spots": 4, "error": 0.12}]}""");
        Placements p = new Placements(new ObjectMapper(), file.toString());
        assertThat(p.current()).isEqualTo(MOVED);
        assertThat(p.state().recalibrations()).hasSize(1);
        assertThat(p.others()).isEmpty();
        assertThat(p.state().walked()).isNull();
    }
}
