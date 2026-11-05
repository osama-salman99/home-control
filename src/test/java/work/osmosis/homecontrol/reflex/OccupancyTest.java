package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.reflex.Labels.Label;
import work.osmosis.homecontrol.reflex.Labels.Strength;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.Reading;

class OccupancyTest {

    /** A sensor at x 3 on the window wall facing into the room, a metre up: a target at (tx, ty) is on the floor at (3 - tx, ty). */
    static final Placement INTO_ROOM = new Placement(3, 0, 1, 90);
    static final Instant NOW = Instant.parse("2026-11-05T20:00:00Z");
    static final long HOUR = 3_600_000;

    /** The sensor seeing people at these spots on the floor, {x, z} each, and the range radar's still energy near. */
    static Reading seeing(int stillNear, double[]... spots) {
        List<Reading.Target> t = new ArrayList<>();
        for (double[] s : spots) {
            t.add(new Reading.Target(t.size() + 1, 3 - s[0], s[1], 0, 0.36));
        }
        List<Integer> still = new ArrayList<>(Collections.nCopies(14, 0));
        still.set(1, stillNear);
        return new Reading(true, NOW, new Reading.Tracker(!t.isEmpty(), false, !t.isEmpty(), t),
                new Reading.Range(stillNear > 0, false, stillNear > 0, null, null, 0, stillNear, 0.75,
                        Collections.nCopies(14, 0), still), new Reading.Air(600.0, 20.0, 40.0, 1.0));
    }

    static final double[] SEAT = {2.5, 3.0}, IN_KITCHEN = {2.5, 7.5};

    @Test
    void aTargetCountsForTheRoomItIsInAndAsElsewhereForTheOther() {
        double[] living = Occupancy.features(seeing(0, IN_KITCHEN), INTO_ROOM, FloorPlan.Room.LIVING_ROOM);
        double[] kitchen = Occupancy.features(seeing(0, IN_KITCHEN), INTO_ROOM, FloorPlan.Room.KITCHEN);
        assertThat(living[0]).as("the constant").isEqualTo(1);
        assertThat(kitchen[1]).as("one in it").isEqualTo(1 / 3.0);
        assertThat(living[1]).isZero();
        assertThat(living[3]).as("one elsewhere").isEqualTo(1 / 3.0);
        assertThat(java.util.Arrays.stream(kitchen).boxed().toList()).hasSize(living.length).allMatch(v -> v >= 0 && v <= 1);
    }

    @Test
    void itLearnsWhatTellsTheYesesFromTheNoes() {
        List<double[]> x = new ArrayList<>();
        List<Boolean> y = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            x.add(new double[] {1, i % 2, (i % 3) / 2.0});
            y.add(i % 2 == 1);
        }
        double[] w = Occupancy.fit(x, y, Collections.nCopies(20, 1.0), Occupancy.PULL);
        assertThat(Occupancy.chance(w, new double[] {1, 1, 0})).isGreaterThan(0.8);
        assertThat(Occupancy.chance(w, new double[] {1, 0, 1})).isLessThan(0.2);
    }

    /** Scored only on stretches of time it did not learn from, against what the rule took the room to be then. */
    @Test
    void itIsScoredAgainstTheRuleOnMomentsItDidNotLearnFrom() {
        List<double[]> x = new ArrayList<>();
        List<Boolean> y = new ArrayList<>(), rule = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            x.add(new double[] {1, i % 2});
            y.add(i % 2 == 1);
            rule.add(i % 4 == 0 ? null : i % 4 == 1);
        }
        int[] s = Occupancy.score(x, y, Collections.nCopies(40, 1.0), rule);
        assertThat(s[0]).as("only where the rule's view is known").isEqualTo(30);
        assertThat(s[1]).as("the model, learnable").isEqualTo(30);
        assertThat(s[2]).as("the rule, right on two in three").isEqualTo(20);

        assertThat(s[3]).as("none was an answer to the phone's question").isZero();

        List<Boolean> asked = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            asked.add(i % 8 < 2);
        }
        int[] fair = Occupancy.score(x, y, Collections.nCopies(40, 1.0), rule, asked);
        assertThat(fair[3]).as("asked, and the rule's view known").isEqualTo(5);
        assertThat(fair[4]).isEqualTo(5);
        assertThat(fair[5]).as("the rule right only where it said yes").isEqualTo(5);
        assertThat(fair[0]).as("all of them still count overall").isEqualTo(30);

        List<Boolean> first = new ArrayList<>(Collections.nCopies(20, true));
        first.addAll(Collections.nCopies(20, false));
        int[] drift = Occupancy.score(x, first, Collections.nCopies(40, 1.0), Collections.nCopies(40, true));
        assertThat(drift[1]).as("what it never learned from cannot be got right by remembering it").isLessThan(40);
    }

    @Test
    void itGuessesEachRoomItHasLearnedAndSwitchesNothing(@TempDir Path dir) throws Exception {
        Labels labels = mock(Labels.class);
        History history = mock(History.class);
        List<Label> all = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            all.add(new Label(i, Reflex.ROOM, true, Strength.SAID, "said", seeing(30, SEAT)));
            all.add(new Label(i, Reflex.ROOM, false, Strength.SAID, "said", seeing(0, IN_KITCHEN)));
            all.add(new Label(i, Reflex.KITCHEN, true, Strength.SAID, "said", seeing(0, IN_KITCHEN)));
        }
        when(labels.all()).thenReturn(all);
        AtomicReference<Reading> now = new AtomicReference<>(seeing(0));
        Path file = dir.resolve("guesses.jsonl");
        Occupancy o = new Occupancy(labels, history, t -> INTO_ROOM, now::get, file, () -> NOW);

        o.train();
        assertThat(o.state().rooms()).as("the kitchen has never been said to be empty").containsOnlyKeys(Reflex.ROOM);
        assertThat(o.state().rooms().get(Reflex.ROOM).learnedFrom()).isEqualTo(8);
        assertThat(o.state().rooms().get(Reflex.ROOM).right()).isEqualTo(8);
        assertThat(o.state().rooms().get(Reflex.ROOM).scored()).as("the rule never acted").isZero();
        assertThat(o.state().rooms().get(Reflex.ROOM).saidIn()).isEqualTo(4);

        now.set(seeing(30, SEAT));
        o.onReading();
        o.onReading();
        now.set(seeing(0, IN_KITCHEN));
        o.onReading();
        assertThat(Files.readAllLines(file)).as("the first guess, then each change of mind only")
                .hasSize(3).last().asString().contains("\"present\":false");
        assertThat(Files.readAllLines(file).get(1)).contains("\"room\":\"Living room\"", "\"present\":true");
        verifyNoInteractions(history);
    }

    /** A light switched back on by hand is a rule miss by how it is found: it teaches the model but is not scored. */
    @Test
    void onlyAnswersGivenOnThePageAreScoredAgainstTheRule() {
        Labels labels = mock(Labels.class);
        List<Label> all = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            all.add(new Label(i * HOUR, Reflex.ROOM, true, Strength.SAID, "said", true, seeing(30, SEAT)));
            all.add(new Label(i * HOUR + 1, Reflex.ROOM, false, Strength.SAID, "said", false, seeing(0, IN_KITCHEN)));
            all.add(new Label(i * HOUR + 2, Reflex.ROOM, true, Strength.STRONG, "switched on again", false, seeing(30, SEAT)));
        }
        when(labels.all()).thenReturn(all);
        Occupancy o = new Occupancy(labels, mock(History.class), t -> INTO_ROOM, () -> null, null, () -> NOW);
        o.train();
        assertThat(o.state().rooms().get(Reflex.ROOM).learnedFrom()).isEqualTo(30);
        assertThat(o.state().rooms().get(Reflex.ROOM).scored()).isEqualTo(20);
        assertThat(o.state().rooms().get(Reflex.ROOM).ruleRight()).isEqualTo(20);
    }

    /** Moments minutes apart read almost the same: one is never guessed by a model that learned from the other. */
    @Test
    void itIsNotScoredOnMomentsBesideOnesItLearnedFrom() {
        Labels labels = mock(Labels.class);
        List<Label> all = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            long at = i * 20_000L;
            all.add(new Label(at, Reflex.ROOM, true, Strength.SAID, "said", true, seeing(30, SEAT)));
            all.add(new Label(at + 1, Reflex.ROOM, false, Strength.SAID, "said", false, seeing(0, IN_KITCHEN)));
        }
        when(labels.all()).thenReturn(all);
        Occupancy o = new Occupancy(labels, mock(History.class), t -> INTO_ROOM, () -> null, null, () -> NOW);
        o.train();
        assertThat(o.state().rooms().get(Reflex.ROOM).learnedFrom()).as("it still learns from them all").isEqualTo(20);
        assertThat(o.state().rooms().get(Reflex.ROOM).scored()).as("all from the same few minutes").isZero();
    }

    @Test
    void aLabelWithoutItsReadingIsLookedUpInTheRecording(@TempDir Path dir) {
        Labels labels = mock(Labels.class);
        History history = mock(History.class);
        List<Label> all = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            all.add(new Label(1000 + i, Reflex.KITCHEN, true, Strength.STRONG, "switched on"));
            all.add(new Label(2000 + i, Reflex.KITCHEN, false, Strength.SAID, "said", seeing(0, SEAT)));
            when(history.frames(1000 + i, 0)).thenReturn(List.of(new History.Frame(1000 + i, seeing(0, IN_KITCHEN))));
        }
        when(labels.all()).thenReturn(all);
        Occupancy o = new Occupancy(labels, history, t -> INTO_ROOM, () -> null, null, () -> NOW);
        o.train();
        assertThat(o.state().rooms()).containsOnlyKeys(Reflex.KITCHEN);
        assertThat(o.state().rooms().get(Reflex.KITCHEN).learnedFrom()).isEqualTo(6);
    }
}
