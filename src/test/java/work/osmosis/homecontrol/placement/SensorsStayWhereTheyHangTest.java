package work.osmosis.homecontrol.placement;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import work.osmosis.homecontrol.home.ExampleHome;

/**
 * The owner's rule: where a sensor hangs is theirs to say. Nothing the app works out moves one, however much better that
 * would fit; when the readings say one was moved, the owner is told and it stays put.
 */
class SensorsStayWhereTheyHangTest {

    final ObjectMapper json = new ObjectMapper();
    final WalkTest home = new WalkTest();
    /** How each is known to hang before anything is worked out. */
    final Map<Integer, Placement> before = new TreeMap<>();

    @TempDir
    Path dir;

    @BeforeEach
    void hang() {
        home.hang();
        // Kept by the placements themselves too, so this holds with a home file that says nothing of it.
        home.placements.walked(1, null, 0, 0, Map.of(2, new Placement(5.1, 0.4, 2.3, 130)));
        before.putAll(home.placements.all(1));
    }

    static void sameSpot(Placement now, Placement was) {
        assertThat(new double[] {now.x(), now.z(), now.height()}).as("%s", now).containsExactly(was.x(), was.z(), was.height());
    }

    void allWhereTheyHung(Placements p) {
        p.all(1).forEach((n, now) -> sameSpot(now, before.get(n)));
    }

    Walk.View walkTheHome() {
        Walk w = home.walk(dir);
        w.start();
        while (w.view().stage() != Walk.Stage.DONE) {
            home.stand(w, false);
        }
        return w.view();
    }

    static Placement shifted(Placement p, double x, double z, double up) {
        return new Placement(p.x() + x, p.z() + z, p.height() + up, p.facing(), p.lean(), p.offset(), p.bearing());
    }

    @Test
    void aWalkThatWouldFitBetterAThirdOfAMetreAwayAimsASensorAndLeavesItWhereItHangs() {
        home.hangs.put(1, shifted(WalkTest.LIVING, 0.3, 0, 0.1));
        home.hangs.put(2, shifted(WalkTest.OTHER, 0, 0.3, -0.1));
        Walk.View v = walkTheHome();
        assertThat(v.found()).as("%s", v.found()).allSatisfy(f -> assertThat(f.placed()).isTrue());
        assertThat(home.placements.all(1)).isNotEqualTo(before);
        allWhereTheyHung(home.placements);
    }

    @Test
    void aSensorAMetreFromWhereItIsSaidToHangIsReportedAndNotMoved() {
        home.hangs.put(2, shifted(WalkTest.OTHER, 0.6, 0.9, 0));
        Walk.View v = walkTheHome();
        assertThat(v.found().get(1).outcome()).as("%s", v.found()).isEqualTo(Walk.Outcome.MOVED);
        assertThat(v.found().get(0).placed()).as("%s", v.found()).isTrue();
        assertThat(home.placements.state().moved()).containsExactly(2);
        assertThat(home.placements.others().get(2)).isEqualTo(before.get(2));
        allWhereTheyHung(home.placements);
        // Hung back, and walked again: nothing left to say.
        home.hangs.put(2, WalkTest.OTHER);
        walkTheHome();
        assertThat(home.placements.state().moved()).isEmpty();
        allWhereTheyHung(home.placements);
    }

    @Test
    void aWalkFittedAgainMovesNothing() throws Exception {
        home.hangs.put(1, shifted(WalkTest.LIVING, 0.3, 0, 0));
        walkTheHome();
        Path file;
        try (var files = Files.list(dir)) {
            file = files.filter(f -> !f.endsWith(Walk.OPEN)).toList().getFirst();
        }
        // An older fit moved both, in the walk's file and in the kept places.
        ObjectNode n = (ObjectNode) json.readTree(Files.readString(file));
        n.put("fitter", 2);
        n.set("placement", json.valueToTree(shifted(WalkTest.LIVING, 0.3, 0.2, 0.1)));
        Files.writeString(file, json.writeValueAsString(n));
        Path kept = Files.createTempDirectory(dir, "places").resolve("places.json");
        Files.writeString(kept, json.writeValueAsString(Map.of("placement", shifted(WalkTest.LIVING, 0.3, 0.2, 0.1), "since", 0,
                "others", Map.of("2", shifted(WalkTest.OTHER, 0.3, 0, 0)), "walked", home.now, "fitter", 2)));
        Placements p = new Placements(json, kept.toString());
        // The home file wins from the first moment, over what the older release kept.
        allWhereTheyHung(p);
        Walk again = new Walk(p, () -> java.util.List.of(1, 2), home::reading, 1, () -> home.now, dir, null);
        home.now += Walk.SETTLE;
        again.refit();
        assertThat(p.state().fitter()).isEqualTo(WalkFit.VERSION);
        allWhereTheyHung(p);
        allWhereTheyHung(new Placements(json, kept.toString()));
    }

    @Test
    void theNightlyLookMovesNothingAndSaysWhichSeemsMoved() {
        ExampleHome.hanging(SelfCheckTest.WALKED);
        SelfCheckTest nights = new SelfCheckTest();
        nights.dir = dir;
        SelfCheck c = nights.check();
        nights.night(c);
        nights.hangs.put(3, shifted(SelfCheckTest.WALKED.get(3), 0.7, -0.7, 0));
        for (int i = 0; i < 6; i++) {
            nights.night(c);
            nights.placements.all(1).forEach((n, now) -> sameSpot(now, SelfCheckTest.WALKED.get(n)));
        }
        assertThat(c.wantsWalk()).as("%s", c.state()).isTrue();
        assertThat(c.moved()).as("%s", c.state()).containsExactly(3);
    }

    @Test
    void withNothingInTheHomeFileTheKeptSpotStandsAsItIs() {
        ExampleHome.useIt();
        Placement was = home.placements.current();
        home.placements.walked(2, shifted(was, 0.3, 0.3, 0.3), 8, 0.1, Map.of(2, shifted(before.get(2), 1, 1, 0), 7, was));
        home.placements.nudged(3, shifted(was, 0.05, 0, 0), 400, 0.1, Map.of());
        allWhereTheyHung(home.placements);
        assertThat(home.placements.others()).as("nobody said where the seventh hangs").doesNotContainKey(7);
    }
}
