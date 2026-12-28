package work.osmosis.homecontrol.placement;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** The last walk, fitted again when a release brings a better way of fitting: a pretend walk through the example home. */
class WalkAgainTest {

    /** How an older fit is made to have left the sensors: well off. */
    static final Placement OFF_LIVING = new Placement(1.0, 2.5, 1.5, 60), OFF_OTHER = new Placement(5.1, 0.4, 2.3, 90);

    @TempDir
    Path dir;

    final ObjectMapper json = new ObjectMapper();
    final WalkTest home = new WalkTest();
    /** The finished walk's file, and when it was finished. */
    Path file;
    long walked;

    @BeforeEach
    void walkOnce() throws Exception {
        home.hang();
        Walk w = home.walk(dir);
        w.start();
        while (w.view().stage() != Walk.Stage.DONE) {
            home.stand(w, false);
        }
        walked = home.placements.state().walked();
        try (var files = Files.list(dir)) {
            file = files.filter(f -> !f.endsWith(Walk.OPEN)).toList().getFirst();
        }
    }

    /** Makes the walk's file what a release from before the second way of fitting left. */
    void older() throws Exception {
        ObjectNode n = (ObjectNode) json.readTree(Files.readString(file));
        n.remove("sensors");
        n.remove("fitter");
        n.remove("found");
        Files.writeString(file, json.writeValueAsString(n));
    }

    /** The places as that release kept them: put wrong by its fit, a few seconds after the file, naming no way of fitting. */
    Placements places(Placement living, Placement other) throws Exception {
        Path kept = Files.createTempDirectory(dir, "places").resolve("places.json");
        Files.writeString(kept, json.writeValueAsString(Map.of("placement", living, "since", 0, "others", Map.of("2", other), "walked", walked + 3000)));
        return new Placements(json, kept.toString());
    }

    /** The app starting a day later. */
    Walk started(Placements p) {
        home.now = Math.max(home.now, walked + 86_400_000L);
        return new Walk(p, () -> List.of(1, 2), home::reading, 1, () -> home.now, dir, null);
    }

    void settle(Walk w) {
        home.now += Walk.SETTLE;
        w.refit();
    }

    @Test
    void aWalkFittedAnOlderWayIsFittedAgainOnce() throws Exception {
        older();
        Placements p = places(OFF_LIVING, OFF_OTHER);
        Walk w = started(p);
        w.refit();
        assertThat(p.current()).as("not before every part has its files").isEqualTo(OFF_LIVING);
        settle(w);
        assertThat(WalkTest.turned(p.current(), WalkTest.LIVING)).as("%s", p.current()).isLessThan(6);
        assertThat(WalkTest.turned(p.others().get(2), WalkTest.OTHER)).as("%s", p.others()).isLessThan(6);
        // The walk is as old as it was, so the monthly reminder still comes when it should.
        assertThat(p.state().walked()).isEqualTo(walked + 3000);
        assertThat(p.state().fitter()).isEqualTo(WalkFit.VERSION);
        assertThat(p.state().recalibrations().getFirst().at()).isEqualTo(home.now);
        JsonNode n = json.readTree(Files.readString(file));
        assertThat(n.path("at").longValue()).isEqualTo(walked);
        assertThat(n.path("fitter").intValue()).isEqualTo(WalkFit.VERSION);
        assertThat(n.path("found")).hasSize(2);
        assertThat(n.path("heard").size()).isGreaterThan(100);
        // A nightly correction since, and another start: left alone.
        Placement nudged = new Placement(1.0, 2.5, 1.5, 25, 3, 0.15, 0.9);
        p.nudged(home.now, nudged, 400, 0.2, Map.of());
        settle(w);
        settle(started(p));
        assertThat(p.current()).isEqualTo(nudged);
        assertThat(p.state().fitter()).isEqualTo(WalkFit.VERSION);
    }

    @Test
    void itIsNotAppliedTwiceWhenOnlyTheWalksFileIsOld() throws Exception {
        older();
        // The places say they come from the new way: the walk's own file could not be written then.
        Placement living = home.placements.current();
        settle(started(home.placements));
        assertThat(home.placements.current()).isSameAs(living);
        assertThat(home.placements.state().recalibrations()).hasSize(1);
    }

    @Test
    void aSensorTheNewFitDoesNotPlaceGoesBackToHowItFacedBefore() throws Exception {
        older();
        // Everything the second sensor said came from beyond its reach.
        ObjectNode n = (ObjectNode) json.readTree(Files.readString(file));
        n.path("heard").forEach(h -> {
            if (h.path("sensor").intValue() == 2) {
                ((ObjectNode) h).set("people", json.valueToTree(new double[][] {{1, -2.4, 6.4}}));
            }
        });
        Placement said = new Placement(5.1, 0.4, 2.3, 125);
        n.set("others", json.valueToTree(Map.of("2", said)));
        Files.writeString(file, json.writeValueAsString(n));
        Placements p = places(OFF_LIVING, OFF_OTHER);
        settle(started(p));
        assertThat(p.others().get(2)).isEqualTo(said);
        assertThat(WalkTest.turned(p.current(), WalkTest.LIVING)).isLessThan(6);
    }

    @Test
    void aWalkFittedTheNewWayIsLeftAlone() throws Exception {
        String before = Files.readString(file);
        Placements p = places(OFF_LIVING, OFF_OTHER);
        settle(started(p));
        assertThat(p.current()).isEqualTo(OFF_LIVING);
        assertThat(p.others().get(2)).isEqualTo(OFF_OTHER);
        assertThat(p.state().fitter()).isNull();
        assertThat(Files.readString(file)).isEqualTo(before);
    }

    @Test
    void itWaitsForAWalkThatIsGoingOnAndForTheHouse() throws Exception {
        older();
        Placements p = places(OFF_LIVING, OFF_OTHER);
        Walk w = started(p);
        w.start();
        settle(w);
        assertThat(p.current()).as("someone is walking").isEqualTo(OFF_LIVING);
        w.stop();
        w.release();
        settle(w);
        assertThat(p.current()).as("the other copy has the house").isEqualTo(OFF_LIVING);
        w.take();
        settle(w);
        assertThat(WalkTest.turned(p.current(), WalkTest.LIVING)).isLessThan(6);
    }

    @Test
    void aFileThatCannotBeReadOrNoneChangesNothing() throws Exception {
        Files.writeString(file, "{\"at\": 5, \"living\"");
        Placements p = places(OFF_LIVING, OFF_OTHER);
        settle(started(p));
        assertThat(Files.readString(file)).isEqualTo("{\"at\": 5, \"living\"");
        assertThat(p.current()).isEqualTo(OFF_LIVING);
        Files.delete(file);
        settle(started(p));
        assertThat(p.current()).isEqualTo(OFF_LIVING);
        assertThat(p.state().walked()).isEqualTo(walked + 3000);
    }
}
