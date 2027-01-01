package work.osmosis.homecontrol.sensor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.sensor.TestWalk.Step;
import work.osmosis.homecontrol.sensor.TestWalk.Tap;
import work.osmosis.homecontrol.sensor.TestWalk.Where;

class TestWalkTest {

    /** A clock the test moves by hand. */
    static class Hand extends Clock {
        long ms = 1_800_000_000_000L;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(ms);
        }

        @Override
        public long millis() {
            return ms;
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dir;
    final Hand clock = new Hand();
    final long walk = clock.ms;

    private TestWalk walks() {
        return new TestWalk(JSON, dir.toString(), clock);
    }

    /** A tap of {@code step}, made {@code late} ms before it is sent; the phone's clock runs 250 ms behind the server's. */
    private Tap tap(int step, long late) {
        return new Tap(walk, step, clock.ms - 250 - late, clock.ms - 250);
    }

    private List<JsonNode> lines() throws Exception {
        return Files.readAllLines(dir.resolve("walk-" + walk + ".jsonl")).stream().map(JSON::readTree).toList();
    }

    @Test
    void eachTapIsOneLineSayingWhereTheOwnerIsFromThenOn() throws Exception {
        TestWalk w = walks();
        assertThat(w.view().last()).isNull();
        assertThat(w.tap(tap(0, 0)).taps()).isEqualTo(1);
        clock.ms += 12_000;
        assertThat(w.tap(tap(1, 40)).taps()).isEqualTo(2);

        List<JsonNode> lines = lines();
        assertThat(lines).hasSize(2);
        JsonNode second = lines.get(1);
        assertThat(second.path("what").asString()).isEqualTo("tap");
        assertThat(second.path("key").asString()).isEqualTo("into-kitchen");
        assertThat(second.path("where").asString()).isEqualTo("KITCHEN");
        assertThat(second.path("pose").asString()).isEqualTo("WALK");
        assertThat(second.path("at").asLong()).isEqualTo(clock.ms);
        assertThat(second.path("sentAt").asLong()).isEqualTo(clock.ms - 250);
        assertThat(second.path("clientAt").asLong()).isEqualTo(clock.ms - 290);
        assertThat(w.view().last()).isEqualTo(new TestWalk.Last(walk, 2, TestWalk.STEPS.size(), false));
    }

    /** The answer to a tap can get lost on the way: the phone sends it again, and it must not count twice. */
    @Test
    void theSameTapSentAgainIsWrittenOnce() throws Exception {
        TestWalk w = walks();
        Tap first = tap(0, 0);
        w.tap(first);
        clock.ms += 3000;
        assertThat(w.tap(new Tap(walk, 0, first.clientAt(), clock.ms - 250)).taps()).isEqualTo(1);
        assertThat(lines()).hasSize(1);
    }

    @Test
    void aTapForAnotherStepIsRefusedWithWhereTheWalkIs() throws Exception {
        TestWalk w = walks();
        w.tap(tap(0, 0));
        assertThatThrownBy(() -> w.tap(tap(2, 0))).isInstanceOf(TestWalk.Refused.class)
                .satisfies(e -> assertThat(((TestWalk.Refused) e).taps()).isEqualTo(1));
        // The first step again, but tapped at another moment: not the same tap.
        clock.ms += 5000;
        assertThatThrownBy(() -> w.tap(tap(0, 0))).isInstanceOf(TestWalk.Refused.class);
        assertThatThrownBy(() -> w.tap(tap(TestWalk.STEPS.size(), 0))).isInstanceOf(TestWalk.Refused.class);
        assertThat(lines()).hasSize(1);
    }

    /** Nothing of a walk lives in memory: a new copy of the app goes on from the file. */
    @Test
    void aRestartInTheMiddleOfAWalkLosesNothing() throws Exception {
        TestWalk before = walks();
        before.tap(tap(0, 0));
        clock.ms += 10_000;
        Tap second = tap(1, 0);
        before.tap(second);

        TestWalk after = walks();
        assertThat(after.view().last()).isEqualTo(new TestWalk.Last(walk, 2, TestWalk.STEPS.size(), false));
        // The tap whose answer the restart swallowed is sent again, and the next one follows.
        clock.ms += 2000;
        assertThat(after.tap(new Tap(walk, 1, second.clientAt(), clock.ms - 250)).taps()).isEqualTo(2);
        assertThat(after.tap(tap(2, 0)).taps()).isEqualTo(3);
        assertThat(lines()).hasSize(3);
    }

    @Test
    void theLastTapCanBeTakenBackOnce() throws Exception {
        TestWalk w = walks();
        w.tap(tap(0, 0));
        w.tap(tap(1, 0));
        assertThat(w.back(tap(1, 0)).taps()).isEqualTo(1);
        // Asked again: already done.
        assertThat(w.back(tap(1, 0)).taps()).isEqualTo(1);
        assertThat(lines()).hasSize(3);
        assertThat(lines().get(2).path("what").asString()).isEqualTo("back");
        assertThatThrownBy(() -> w.back(tap(3, 0))).isInstanceOf(TestWalk.Refused.class);
        // And the step is tapped again.
        clock.ms += 4000;
        assertThat(w.tap(tap(1, 0)).taps()).isEqualTo(2);
        assertThatThrownBy(() -> walks().back(new Tap(walk + 1, -1, clock.ms, clock.ms))).isInstanceOf(TestWalk.Refused.class);
    }

    @Test
    void aStoppedWalkTakesNoMoreTaps() throws Exception {
        TestWalk w = walks();
        w.tap(tap(0, 0));
        assertThat(w.stop(tap(0, 0)).stopped()).isTrue();
        assertThat(w.stop(tap(0, 0)).stopped()).isTrue();
        assertThat(lines()).hasSize(2);
        assertThatThrownBy(() -> w.tap(tap(1, 0))).isInstanceOf(TestWalk.Refused.class);
        assertThat(walks().view().last().stopped()).isTrue();
        // Stopping a walk that never began writes nothing.
        w.stop(new Tap(walk + 5, 0, clock.ms, clock.ms));
        assertThat(Files.exists(dir.resolve("walk-" + (walk + 5) + ".jsonl"))).isFalse();
    }

    @Test
    void tapsThatDoNotFitAWalkOfNowAreRefused() {
        TestWalk w = walks();
        long now = clock.ms;
        for (Tap bad : List.of(
                new Tap(null, 0, now, now), new Tap(walk, null, now, now), new Tap(walk, 0, null, now), new Tap(walk, 0, now, null),
                // A walk from this morning, and one from tomorrow.
                new Tap(now - 3 * 3_600_000L, 0, now, now), new Tap(now + 600_000, 0, now + 600_000, now + 600_000),
                // Tapped after it was sent, before the walk began, or sent an hour late.
                new Tap(walk, 0, now + 5000, now), new Tap(walk, 0, walk - 60_000, now), new Tap(walk, 0, now, now + 3_600_000L),
                new Tap(walk, -1, now, now))) {
            assertThatThrownBy(() -> w.tap(bad)).as(String.valueOf(bad)).isInstanceOf(TestWalk.Refused.class);
        }
        assertThat(dir.toFile().list()).isEmpty();
    }

    @Test
    void aDayTakesOnlySoManyWalks() {
        TestWalk w = walks();
        for (int i = 0; i < TestWalk.MAX_WALKS_A_DAY; i++) {
            long start = clock.ms;
            w.tap(new Tap(start, 0, start, start));
            clock.ms += 1000;
        }
        long start = clock.ms;
        assertThatThrownBy(() -> w.tap(new Tap(start, 0, start, start))).isInstanceOf(TestWalk.Refused.class);
        assertThat(dir.toFile().list()).hasSize(TestWalk.MAX_WALKS_A_DAY);
    }

    @Test
    void withNoFolderNothingIsKept() {
        TestWalk w = new TestWalk(JSON, "", clock);
        assertThat(w.view().steps()).isEqualTo(TestWalk.STEPS);
        assertThat(w.view().last()).isNull();
        assertThatThrownBy(() -> w.tap(tap(0, 0))).isInstanceOf(TestWalk.Refused.class);
    }

    /** The route can be walked: each step is in the room before it or the one next door, and every place is visited. */
    @Test
    void theRouteOnlyGoesThroughDoorsThatExist() {
        Map<Where, Set<Where>> doors = Map.of(
                Where.BEDROOM, Set.of(Where.LIVING_ROOM),
                Where.LIVING_ROOM, Set.of(Where.BEDROOM, Where.KITCHEN),
                Where.KITCHEN, Set.of(Where.LIVING_ROOM, Where.BATHROOM, Where.OUTSIDE),
                Where.BATHROOM, Set.of(Where.KITCHEN),
                Where.OUTSIDE, Set.of(Where.KITCHEN));
        Set<String> keys = new HashSet<>();
        Set<Where> visited = new HashSet<>();
        Where at = TestWalk.STEPS.get(0).where();
        for (Step s : TestWalk.STEPS) {
            assertThat(keys.add(s.key())).as(s.key()).isTrue();
            assertThat(s.where() == at || doors.get(at).contains(s.where())).as(s.key()).isTrue();
            assertThat(s.seconds() > 0 == !s.during().isEmpty()).as(s.key()).isTrue();
            assertThat(s.tap().length()).as(s.key()).isLessThanOrEqualTo(24);
            at = s.where();
            visited.add(at);
        }
        assertThat(visited).containsExactlyInAnyOrder(Where.values());
    }
}
