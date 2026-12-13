package work.osmosis.homecontrol.lights;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.handover.Standby;

/**
 * The most used scenes: counted across the whole house so every round menu holds the same five, the last 90 days
 * only, always five, told when they change, and kept across restarts and deploys.
 */
class SceneUseTest {

    @TempDir
    Path dir;
    Instant now = Instant.parse("2026-12-06T12:00:00Z");

    Path file() {
        return dir.resolve("scene-use.json");
    }

    SceneUse use() {
        return new SceneUse(null, file(), () -> now, Standby.alone());
    }

    static void pick(SceneUse use, String room, String scene, int times) {
        for (int i = 0; i < times; i++) {
            use.picked(room, "room", scene);
        }
    }

    @Test
    void picksInEveryRoomAndTheWholeHomeAddUpToOneFiveForTheHouse() {
        SceneUse use = use();
        pick(use, "Kitchen", "tokyo", 2);
        pick(use, "Bedroom", "tokyo", 2);
        pick(use, "Kitchen", "nebula", 3);
        use.picked("Whole home", "all", "read");
        use.picked("Whole home", "all", "read");
        pick(use, "Living room", "read", 1);

        // Tokyo 4, Read 3 and Nebula 3 (equal counts in the scenes' own order), wherever they were picked.
        assertThat(use.top()).startsWith("tokyo", "read", "nebula").hasSize(SceneUse.SHOWN);
    }

    @Test
    void equalCountsKeepTheScenesOwnOrder() {
        SceneUse use = use();
        pick(use, "Kitchen", "tokyo", 1);
        pick(use, "Bedroom", "read", 1);
        pick(use, "Kitchen", "arctic", 1);

        // Read comes before Arctic aurora, which comes before Tokyo, in the list every room shows.
        assertThat(use.top()).startsWith("read", "arctic", "tokyo");
    }

    @Test
    void fewerThanFiveAreFilledUpWithTheFavouritesAndThenTheScenesOwnOrder() {
        SceneUse use = use();
        assertThat(use.top()).as("nothing used yet").containsExactly("relax", "concentrate", "blossom", "tropical", "energize");

        pick(use, "Kitchen", "nebula", 1);
        pick(use, "Bedroom", "concentrate", 1);
        assertThat(use.top()).as("two used: they lead, the favourites not yet there follow")
                .containsExactly("concentrate", "nebula", "relax", "blossom", "tropical");

        for (String id : List.of("relax", "blossom", "tropical", "tokyo")) {
            pick(use, "Kitchen", id, 2);
        }
        assertThat(use.top()).as("six used: the five most used, no filling").hasSize(5)
                .startsWith("relax", "tropical", "blossom", "tokyo").doesNotContain("energize");
    }

    @Test
    void aPickOlderThanNinetyDaysNoLongerCounts() throws Exception {
        SceneUse use = use();
        pick(use, "Kitchen", "nebula", 5);
        now = now.plus(Duration.ofDays(89));
        pick(use, "Bedroom", "tokyo", 1);
        assertThat(use.top()).as("after 89 days the old favourite still leads").startsWith("nebula", "tokyo");

        now = now.plus(Duration.ofDays(2));
        assertThat(use.top()).as("after 91 days it has dropped out").startsWith("tokyo").doesNotContain("nebula");

        pick(use, "Bedroom", "tokyo", 1);
        assertThat(Files.readString(file())).as("and the file no longer holds it").doesNotContain("nebula").contains("tokyo");
    }

    @Test
    void anUnknownSceneOrNoTargetIsNotCounted() {
        SceneUse use = use();
        use.picked("whatever the page called it", "all", "miami");
        use.picked("Kitchen", "room", "no such scene");
        use.picked(null, "room", "nebula");

        assertThat(use.top()).startsWith("miami").doesNotContain("nebula");
    }

    @Test
    void listenersHearWhenTheFiveChangeAndOnlyThen() {
        SceneUse use = use();
        AtomicInteger told = new AtomicInteger();
        use.listen(told::incrementAndGet);

        pick(use, "Kitchen", "relax", 1);
        assertThat(told).as("Relax already led the filled-up five").hasValue(0);

        pick(use, "Kitchen", "nebula", 1);
        assertThat(told).as("Nebula came in").hasValue(1);

        pick(use, "Bedroom", "nebula", 1);
        assertThat(told).as("Nebula went ahead of Relax").hasValue(2);

        pick(use, "Bedroom", "nebula", 1);
        assertThat(told).as("still the same five in the same order").hasValue(2);
    }

    @Test
    void thePicksSurviveARestart() {
        SceneUse before = use();
        pick(before, "Kitchen", "nebula", 2);
        pick(before, "Kitchen", "tokyo", 1);
        before.picked("Whole home", "all", "ruby");

        assertThat(use().top()).startsWith("nebula", "tokyo", "ruby");
    }

    @Test
    void theFirstStartCountsWhatTheLightsHistoryAlreadyHoldsAndLaterStartsDoNotCountItAgain() {
        LightLogTest.House2 house = new LightLogTest.House2();
        LightLog history = new LightLog(house, dir.resolve("history.jsonl"), () -> now);
        Lights lights = new Lights(house, history, 1000, 1000);
        LightLog.Source page = LightLog.Source.page("iPhone");
        for (String id : List.of("nebula", "tokyo", "nebula")) {
            lights.scene(new Lights.SceneRequest("Kitchen", "room", id), page);
            now = now.plus(Duration.ofSeconds(10));
        }
        lights.scene(new Lights.SceneRequest("Whole home", "all", "ruby"), page);
        now = now.plus(Duration.ofSeconds(10));
        // A rule putting a scene back is nobody's pick, and neither is a plain switch from the page.
        for (int i = 0; i < 4; i++) {
            lights.scene(new Lights.SceneRequest("Kitchen", "room", "blossom"), LightLog.Source.sensorRuleBack("someone came in"));
            now = now.plus(Duration.ofSeconds(10));
        }
        lights.apply(new Lights.Request("Kitchen", "room", false, null, null, null, null), page);
        now = now.plus(Duration.ofSeconds(10));

        SceneUse first = new SceneUse(history, file(), () -> now, Standby.alone());
        // The rule's Spring blossom counts for nothing: the favourites Relax and Concentrate fill up ahead of it.
        assertThat(first.top()).as("from the history").containsExactly("nebula", "tokyo", "ruby", "relax", "concentrate");

        // Counted again, Nebula's two picks would be four and still lead Tokyo's one plus two.
        SceneUse second = new SceneUse(history, file(), () -> now, Standby.alone());
        pick(second, "Kitchen", "tokyo", 2);
        assertThat(second.top()).as("the history is read once").startsWith("tokyo", "nebula");
    }

    @Test
    void onlyTheCopyThatHasTheHouseWritesAndACopyTakingOverReadsTheFileAgain() {
        Standby waits = mock(Standby.class);
        when(waits.active()).thenReturn(false);
        SceneUse waiting = new SceneUse(null, file(), () -> now, waits);
        AtomicInteger told = new AtomicInteger();
        waiting.listen(told::incrementAndGet);
        waiting.picked("Kitchen", "room", "nebula");
        assertThat(Files.exists(file())).as("a waiting copy writes nothing").isFalse();
        assertThat(waiting.top()).doesNotContain("nebula");

        SceneUse hasTheHouse = use();
        pick(hasTheHouse, "Kitchen", "tokyo", 2);
        assertThat(waiting.top()).as("not read yet").doesNotContain("tokyo");

        when(waits.active()).thenReturn(true);
        waiting.take();
        assertThat(waiting.top()).as("after taking the house over").startsWith("tokyo");
        assertThat(told).as("and its pages are told").hasPositiveValue();
        waiting.picked("Kitchen", "room", "nebula");
        assertThat(use().top()).as("and now it writes").startsWith("tokyo", "nebula");
    }
}
