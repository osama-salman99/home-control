package work.osmosis.homecontrol.placement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.home.ExampleHome;
import work.osmosis.homecontrol.sensor.Reading;

/** A walk through the example home, whose home file names the dots, with pretend sensors that face, lean and read a little otherwise than it says. */
class WalkTest {

    static final Placement LIVING = new Placement(1.0, 2.5, 1.5, 24, 2, 0.15, 0.9), OTHER = new Placement(5.1, 0.4, 2.3, 118, 2, 0.15, 0.85);

    final Placements placements = new Placements(new ObjectMapper(), "");
    final Random random = new Random(3);
    long now = PlacementTest.T0;
    /** Where the person is, or null for out of sight; and the sensors that are off. */
    double[] person;
    final List<Integer> off = new ArrayList<>();
    /** Whether the second sensor holds a frozen ghost far off whenever it does not see the person. */
    boolean ghost;
    final Map<Integer, Placement> hangs = new HashMap<>(Map.of(1, LIVING, 2, OTHER));

    @BeforeEach
    void hang() {
        ExampleHome.hanging(Map.of(1, LIVING, 2, OTHER));
    }

    Walk walk(Path dir) {
        return new Walk(placements, () -> List.of(1, 2), this::reading, 1, () -> now, dir, null);
    }

    Reading reading(int n) {
        List<Reading.Target> seen = new ArrayList<>();
        if (person != null) {
            double[] t = hangs.get(n).sees(person[0], person[1]);
            if (t[1] > 0.3 && Math.hypot(t[0], t[1]) < 7 && Math.abs(Math.atan2(t[0], t[1])) < Math.toRadians(62)) {
                seen.add(new Reading.Target(1, t[0] + random.nextGaussian() * 0.06, t[1] + random.nextGaussian() * 0.06, 0, 0.36));
            }
        }
        if (ghost && n == 2 && seen.isEmpty()) {
            seen.add(new Reading.Target(1, -2.4, 6.4, 0, 0.36));
        }
        return new Reading(!off.contains(n), Instant.ofEpochMilli(now), new Reading.Tracker(!seen.isEmpty(), false, false, seen), null, null);
    }

    void pass(Walk w, long ms) {
        for (long end = now + ms; now < end; ) {
            now += Walk.TICK;
            w.tick();
        }
    }

    /** Walks to the dot the page shows, says so and stays until it is read. */
    void stand(Walk w, boolean near) {
        Walk.View v = w.view();
        double[] from = person, to = {v.dots().get(v.at()).x(), v.dots().get(v.at()).z()};
        for (int i = 1; i <= 10 && from != null; i++) {
            person = new double[] {from[0] + (to[0] - from[0]) * i / 10, from[1] + (to[1] - from[1]) * i / 10};
            pass(w, 400);
        }
        person = to;
        pass(w, 1000);
        w.here(near);
        while (w.view().stage() == Walk.Stage.HOLDING) {
            pass(w, Walk.TICK);
        }
    }

    @Test
    void aWalkOverTheDotsPlacesBothSensors(@TempDir Path dir) throws Exception {
        Walk w = walk(dir);
        assertThat(w.view().stage()).isEqualTo(Walk.Stage.NONE);
        int count = w.view().dots().size();
        w.start();
        for (int i = 0; i < count; i++) {
            assertThat(w.view().at()).isEqualTo(i);
            stand(w, i == 1);
        }
        Walk.View v = w.view();
        assertThat(v.stage()).isEqualTo(Walk.Stage.DONE);
        assertThat(v.dots().get(0).stood()).isEqualTo(Walk.Stood.ON);
        assertThat(v.dots().get(1).stood()).isEqualTo(Walk.Stood.NEAR);
        // The last two are for sitting and lying: read for longer, kept, and no part of the placing.
        assertThat(v.dots().subList(count - 2, count)).extracting(Walk.Dot::pose).containsExactly(Walk.Pose.SIT, Walk.Pose.LIE);
        assertThat(v.dots().get(count - 2).name()).isEqualTo("the couch");
        assertThat(v.dots().getLast().stood()).isEqualTo(Walk.Stood.ON);
        assertThat(v.found()).as("%s", v).hasSize(2).allSatisfy(f -> {
            assertThat(f.placed()).as("%s", f).isTrue();
            assertThat(f.after()).as("%s", f).isLessThan(f.before()).isLessThan(0.3);
        });
        assertThat(turned(placements.current(), LIVING)).isLessThan(6);
        assertThat(turned(placements.others().get(2), OTHER)).isLessThan(6);
        assertThat(placements.state().recalibrations().getFirst().why()).isEqualTo("calibration walk");
        assertThat(placements.state().walked()).isEqualTo(now);
        try (var files = Files.list(dir)) {
            assertThat(files.filter(f -> !f.endsWith(Walk.OPEN))).singleElement().satisfies(f -> assertThat(Files.size(f)).isGreaterThan(1000));
        }
    }

    @Test
    void aNewReleaseInTheMiddleDoesNotCostTheWalk(@TempDir Path dir) throws Exception {
        Walk old = walk(dir);
        int count = old.view().dots().size();
        old.start();
        for (int i = 0; i < 4; i++) {
            stand(old, false);
        }
        // The fifth dot is being read when the house is handed over.
        person = new double[] {old.view().dots().get(4).x(), old.view().dots().get(4).z()};
        pass(old, 1000);
        old.here(false);
        pass(old, 1000);
        old.release();
        // The page may still reach the old copy for a moment: it shows the walk, and takes no step.
        assertThat(old.view().stage()).isEqualTo(Walk.Stage.HOLDING);
        assertThatThrownBy(() -> old.here(false)).isInstanceOf(Walk.Refused.class).hasMessageContaining("updating");
        assertThatThrownBy(old::stop).isInstanceOf(Walk.Refused.class);

        Walk next = walk(dir);
        next.take();
        Walk.View v = next.view();
        assertThat(v.stage()).isEqualTo(Walk.Stage.HOLDING);
        assertThat(v.at()).isEqualTo(4);
        assertThat(v.left()).as("read afresh").isEqualTo(v.seconds());
        assertThat(v.dots().subList(0, 4)).allSatisfy(d -> assertThat(d.stood()).isEqualTo(Walk.Stood.ON));
        while (next.view().stage() == Walk.Stage.HOLDING) {
            pass(next, Walk.TICK);
        }
        for (int i = 5; i < count; i++) {
            stand(next, false);
        }
        // The dots walked before the release count like the ones after it.
        assertThat(next.view().found()).as("%s", next.view()).hasSize(2).allSatisfy(f -> {
            assertThat(f.dots()).as("%s", f).isGreaterThanOrEqualTo(5);
            assertThat(f.placed()).as("%s", f).isTrue();
            assertThat(f.after()).as("%s", f).isLessThan(0.3);
        });
        // The result is handed over too, so the page still shows it after an update, until the person is done with it.
        next.release();
        Walk third = walk(dir);
        third.take();
        assertThat(third.view().stage()).isEqualTo(Walk.Stage.DONE);
        assertThat(third.view().found()).isEqualTo(next.view().found());
        third.stop();
        third.take();
        assertThat(third.view().stage()).isEqualTo(Walk.Stage.NONE);
    }

    @Test
    void aWalkLeftLongAgoIsNotTakenUp(@TempDir Path dir) {
        Walk old = walk(dir);
        old.start();
        stand(old, false);
        old.release();
        now += Walk.IDLE + 1000;
        Walk next = walk(dir);
        next.take();
        assertThat(next.view().stage()).isEqualTo(Walk.Stage.NONE);
        assertThat(Files.exists(dir.resolve(Walk.OPEN))).isFalse();
    }

    static double turned(Placement a, Placement b) {
        return Math.abs(Math.IEEEremainder(a.facing() - b.facing(), 360));
    }

    @Test
    void aSensorThatIsOffStaysWhereItWas() {
        off.add(2);
        Placement was = placements.others().get(2);
        Walk w = walk(null);
        w.start();
        while (w.view().stage() != Walk.Stage.DONE) {
            stand(w, false);
        }
        assertThat(w.view().found().get(1)).isEqualTo(new Walk.Found(2, 0, null, null, Walk.Outcome.UNSEEN));
        assertThat(placements.others().get(2)).isEqualTo(was);
        assertThat(w.view().found().get(0).placed()).isTrue();
    }

    @Test
    void aGhostBeyondASensorsReachDoesNotPullItOver() {
        ghost = true;
        Walk w = walk(null);
        w.start();
        while (w.view().stage() != Walk.Stage.DONE) {
            stand(w, false);
        }
        Walk.Found f = w.view().found().get(1);
        assertThat(f.placed()).as("%s", f).isTrue();
        assertThat(f.after()).as("%s", f).isLessThan(0.15);
        assertThat(turned(placements.others().get(2), OTHER)).as("%s", placements.others()).isLessThan(6);
        // The dots it only held the ghost on count as not seen by it.
        assertThat(f.dots()).isLessThan((int) w.view().dots().stream().filter(d -> d.pose() == Walk.Pose.STAND).count());
        assertThat(w.view().dots()).filteredOn(d -> d.pose() == Walk.Pose.STAND && d.seen().contains(2)).hasSize(f.dots());
    }

    @Test
    void skippingEveryDotChangesNothing() {
        Placement was = placements.current();
        Walk w = walk(null);
        w.start();
        while (w.view().stage() == Walk.Stage.GOING) {
            w.skip();
        }
        pass(w, 400);
        assertThat(w.view().stage()).isEqualTo(Walk.Stage.DONE);
        assertThat(w.view().dots()).allSatisfy(d -> assertThat(d.stood()).isEqualTo(Walk.Stood.NOT));
        assertThat(w.view().found()).allSatisfy(f -> assertThat(f.placed()).isFalse());
        assertThat(placements.current()).isEqualTo(was);
        assertThat(placements.state().recalibrations()).isEmpty();
        assertThat(placements.state().walked()).isNull();
    }

    @Test
    void waitsLongerForSomeoneNobodySees() {
        Walk w = walk(null);
        w.start();
        w.here(false);
        pass(w, Walk.HOLD + 2000);
        assertThat(w.view().stage()).isEqualTo(Walk.Stage.HOLDING);
        pass(w, Walk.HOLD_MOST - Walk.HOLD);
        assertThat(w.view().at()).isEqualTo(1);
        assertThat(w.view().dots().getFirst().seen()).isEmpty();
    }

    @Test
    void aSensorTheWalkCannotMakeSenseOfStaysWhereItWas() {
        // The second one sees someone else, somewhere else entirely, the whole time.
        Placement was = placements.others().get(2);
        Walk w = new Walk(placements, () -> List.of(1, 2), n -> {
            if (n == 1) {
                return reading(1);
            }
            List<Reading.Target> ghost = List.of(new Reading.Target(1, random.nextGaussian() * 2, 1 + random.nextDouble() * 4, 0, 0.36));
            return new Reading(true, Instant.ofEpochMilli(now), new Reading.Tracker(true, false, false, ghost), null, null);
        }, 1, () -> now, null, null);
        w.start();
        while (w.view().stage() != Walk.Stage.DONE) {
            stand(w, false);
        }
        assertThat(w.view().found().get(1).outcome()).as("%s", w.view().found()).isEqualTo(Walk.Outcome.MOVED);
        assertThat(placements.others().get(2)).isEqualTo(was);
        assertThat(w.view().found().get(0).placed()).isTrue();
    }

    @Test
    void sittingAndLyingTakeLongerAndSayHowLong() {
        Walk w = walk(null);
        w.start();
        assertThat(w.view().seconds()).isEqualTo(6);
        while (w.view().dots().get(w.view().at()).pose() == Walk.Pose.STAND) {
            w.skip();
        }
        assertThat(w.view().seconds()).isEqualTo(15);
        person = null;
        w.here(false);
        pass(w, 5000);
        assertThat(w.view().left()).isEqualTo(10);
        pass(w, 10_000);
        // Nobody saw them lying still: that is an answer too, and the walk goes on.
        assertThat(w.view().dots().get(w.view().at() - 1).stood()).isEqualTo(Walk.Stood.ON);
    }

    @Test
    void goesBackADotAndRefusesWhatMakesNoSense() {
        Walk w = walk(null);
        assertThatThrownBy(() -> w.here(false)).isInstanceOf(Walk.Refused.class);
        assertThatThrownBy(w::skip).isInstanceOf(Walk.Refused.class);
        w.start();
        assertThatThrownBy(w::back).isInstanceOf(Walk.Refused.class);
        stand(w, false);
        assertThat(w.view().at()).isEqualTo(1);
        w.back();
        assertThat(w.view().at()).isZero();
        assertThat(w.view().dots().getFirst().stood()).isNull();
        // Pressed too early: back while it is read is "not yet", on the same dot.
        w.here(false);
        w.back();
        assertThat(w.view().stage()).isEqualTo(Walk.Stage.GOING);
        assertThat(w.view().at()).isZero();
        w.stop();
        assertThat(w.view().stage()).isEqualTo(Walk.Stage.NONE);
    }

    @Test
    void isOverAfterTenQuietMinutes() {
        Walk w = walk(null);
        w.start();
        pass(w, Walk.IDLE + 1000);
        assertThat(w.view().stage()).isEqualTo(Walk.Stage.NONE);
    }

    /** Nobody told this copy to let go: it is simply gone, and the next one starts on the same folder. */
    @Test
    void aCrashInTheMiddleDoesNotCostTheWalk(@TempDir Path dir) {
        Walk old = walk(dir);
        int count = old.view().dots().size();
        old.start();
        for (int i = 0; i < 4; i++) {
            stand(old, false);
        }
        now += 30_000;
        Walk next = walk(dir);
        next.take();
        assertThat(next.view().stage()).isEqualTo(Walk.Stage.GOING);
        assertThat(next.view().at()).isEqualTo(4);
        for (int i = 4; i < count; i++) {
            stand(next, false);
        }
        assertThat(next.view().found()).as("%s", next.view()).hasSize(2).allSatisfy(f -> {
            assertThat(f.dots()).as("%s", f).isGreaterThanOrEqualTo(5);
            assertThat(f.placed()).as("%s", f).isTrue();
        });
        // Over for good once the person closes it.
        next.stop();
        Walk third = walk(dir);
        third.take();
        assertThat(third.view().stage()).isEqualTo(Walk.Stage.NONE);
    }

    /** The places take seconds to work out after the last dot; a release just then lost the whole walk. */
    @Test
    void aWalkWhosePlacesWereBeingWorkedOutIsWorkedOutAgain(@TempDir Path dir) throws Exception {
        Walk old = walk(dir);
        int count = old.view().dots().size();
        old.start();
        for (int i = 0; i < count - 1; i++) {
            stand(old, false);
        }
        // Skipping the last one leaves it at working them out, before the clock gets to it.
        old.skip();
        assertThat(old.view().stage()).isEqualTo(Walk.Stage.WORKING);
        old.release();
        pass(old, 1000);
        assertThat(placements.state().walked()).as("the copy that let go changes nothing any more").isNull();

        long done = now;
        now += Walk.IDLE + 60_000;
        Walk next = walk(dir);
        next.take();
        assertThat(next.view().stage()).isEqualTo(Walk.Stage.WORKING);
        pass(next, Walk.TICK);
        assertThat(next.view().stage()).isEqualTo(Walk.Stage.DONE);
        assertThat(next.view().found()).as("%s", next.view()).hasSize(2).allMatch(Walk.Found::placed);
        assertThat(placements.state().walked()).isLessThanOrEqualTo(done);

        // Gone once the places were in use but before the walk was seen to be done: nothing is done twice.
        List<Walk.Found> found = next.view().found();
        Path open = dir.resolve(Walk.OPEN);
        Files.writeString(open, Files.readString(open).replace("\"DONE\"", "\"WORKING\""));
        Walk third = walk(dir);
        third.take();
        pass(third, Walk.TICK);
        assertThat(third.view().stage()).isEqualTo(Walk.Stage.DONE);
        assertThat(third.view().found()).hasSize(2);
        assertThat(third.view().found().get(0).before()).isEqualTo(found.get(0).before());
        assertThat(placements.state().recalibrations().stream().filter(r -> r.why().equals("calibration walk")).count())
                .isEqualTo(1);
    }
}
