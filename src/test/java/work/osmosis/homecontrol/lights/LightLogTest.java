package work.osmosis.homecontrol.lights;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LightLogTest {

    /** A house whose bulbs do what they are sent, and that can also be changed "at the light". */
    static class House2 implements LightGateway {
        final List<Light> bulbs = new ArrayList<>(List.of(bulb("Kitchen 1", false, 100, true), bulb("Kitchen 2", false, 100, true)));

        static Light bulb(String name, Boolean on, Integer brightness, Boolean online) {
            return new Light(name, "", "", true, true, false, 250, 454, on, brightness, 300, "color_temp", "#ffffff", null, null, online);
        }

        @Override
        public House house() {
            return new House(Link.CONNECTED, Instant.EPOCH, List.of(new Room("Kitchen", List.of("Kitchen 1", "Kitchen 2"))), List.copyOf(bulbs));
        }

        /** Bulbs no message reaches for now, and who is told of that. */
        final java.util.Set<String> cut = new java.util.HashSet<>();
        Reach reach;

        @Override
        public void reach(Reach reach) {
            this.reach = reach;
        }

        @Override
        public boolean unreachable(String bulb) {
            return cut.contains(bulb);
        }

        @Override
        public void send(String name, Change change) {
            for (int i = 0; i < bulbs.size(); i++) {
                Light l = bulbs.get(i);
                if ((name.equals("Kitchen") || l.name().equals(name)) && !cut.contains(l.name())) {
                    set(i, change.on() != null ? change.on() : l.on(), change.brightness() != null ? change.brightness() : l.brightness(), l.online());
                }
            }
        }

        void set(int i, Boolean on, Integer brightness, Boolean online) {
            bulbs.set(i, bulb(bulbs.get(i).name(), on, brightness, online));
        }

        @Override
        public void listen(Runnable onChange) {
        }
    }

    @TempDir
    Path dir;
    Instant now = Instant.parse("2026-11-02T20:00:00Z");
    House2 house;
    LightLog log;
    Lights lights;

    @BeforeEach
    void setUp() {
        house = new House2();
        log = new LightLog(house, dir.resolve("history.jsonl"), () -> now);
        lights = new Lights(house, log, 30, 10);
        log.hear();
    }

    /** A guest's account id. */
    static final String ALICE = "3f2b8c1e-7a4d-4e9b-9c0a-5d6e7f8091a2";

    List<LightLog.Event> all() {
        return log.between(0, Long.MAX_VALUE);
    }

    void later(Duration d) {
        now = now.plus(d);
        log.tick();
    }

    @Test
    void eachChangeIsKeptWithWhatMadeIt() {
        lights.apply(new Lights.Request("Kitchen", "room", true, null, null, null, null), LightLog.Source.sensorRule("someone is in the kitchen"));
        log.hear();
        later(Duration.ofSeconds(5));
        lights.apply(new Lights.Request("Kitchen 1", "light", false, null, null, null, null), LightLog.Source.page("iPhone"));
        log.hear();
        later(Duration.ofSeconds(5));

        assertThat(all()).extracting(LightLog.Event::source, LightLog.Event::detail, LightLog.Event::target, LightLog.Event::on)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("page", "iPhone", "Kitchen 1", false),
                        org.assertj.core.groups.Tuple.tuple("sensor", "someone is in the kitchen", "Kitchen", true));
    }

    @Test
    void aDraggedSliderIsOneLine() throws Exception {
        for (int b = 50; b <= 200; b += 30) {
            lights.apply(new Lights.Request("Kitchen", "room", null, b, null, null, null), LightLog.Source.page("Mac"));
            now = now.plusMillis(200);
        }
        later(Duration.ofSeconds(4));
        assertThat(all()).singleElement().satisfies(e -> {
            assertThat(e.brightness()).isEqualTo(200);
            assertThat(e.detail()).isEqualTo("Mac");
        });
        assertThat(Files.readAllLines(dir.resolve("history.jsonl"))).hasSize(1);
    }

    @Test
    void aChangeNothingHereSentIsKeptAsMadeAtTheLight() {
        house.set(0, true, 254, true);
        log.hear();
        assertThat(all()).singleElement().satisfies(e -> {
            assertThat(e.source()).isEqualTo("outside");
            assertThat(e.lights()).containsExactly("Kitchen 1");
            assertThat(e.on()).isTrue();
        });
    }

    @Test
    void whatTheBulbsReportAfterOurChangeIsNotCountedTwice() {
        lights.apply(new Lights.Request("Kitchen", "room", true, null, null, null, null), LightLog.Source.page(null));
        now = now.plusSeconds(1);
        log.hear();
        later(Duration.ofSeconds(4));
        assertThat(all()).extracting(LightLog.Event::source).containsExactly("page");

        // Long after, a remote switches them off: that one is the light's own.
        now = now.plus(LightLog.OURS);
        house.set(0, false, 100, true);
        house.set(1, false, 100, true);
        log.hear();
        assertThat(all().get(0)).satisfies(e -> {
            assertThat(e.source()).isEqualTo("outside");
            assertThat(e.lights()).containsExactly("Kitchen 1", "Kitchen 2");
            assertThat(e.on()).isFalse();
        });
    }

    @Test
    void aBulbsFirstReportIsNotAChange() {
        // After a restart the bulbs are known before their states are: off arriving after "not reported yet" is not news.
        house.set(0, null, null, true);
        house.set(1, null, null, null);
        LightLog fresh = new LightLog(house, dir.resolve("fresh.jsonl"), () -> now);
        fresh.hear();
        house.set(0, false, 254, true);
        house.set(1, false, 254, true);
        fresh.hear();
        assertThat(fresh.between(0, Long.MAX_VALUE)).isEmpty();
    }

    /** After a restart the hub's last word on a dark bulb came first, then the bulb's own: the room counted as set by hand. */
    @Test
    void theLevelADarkBulbKeepsIsNoChangeByHand() {
        house.set(1, false, 25, true);
        LightLog fresh = new LightLog(house, dir.resolve("fresh.jsonl"), () -> now);
        fresh.hear();
        house.set(1, false, 144, true);
        fresh.hear();
        assertThat(fresh.between(0, Long.MAX_VALUE)).isEmpty();
        assertThat(new Lights(house, fresh, 30, 10).setByHand("Kitchen")).isFalse();
        // Switched on at the wall, it is.
        house.set(1, true, 144, true);
        fresh.hear();
        assertThat(fresh.between(0, Long.MAX_VALUE)).extracting(LightLog.Event::source).containsExactly("outside");
    }

    @Test
    void aBulbThatStopsAnsweringIsKept() {
        house.set(1, false, 100, false);
        log.hear();
        house.set(1, false, 100, true);
        log.hear();
        assertThat(all()).extracting(LightLog.Event::source, LightLog.Event::detail)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("light", "answering again"),
                        org.assertj.core.groups.Tuple.tuple("light", "stopped answering"));
    }

    @Test
    void aBulbThatStopsAnsweringSaysWhetherItWasLit() {
        house.set(0, true, 254, true);
        house.set(1, false, 100, true);
        log.hear();
        house.set(0, true, 254, false);
        log.hear();
        now = now.plusSeconds(30);
        house.set(1, false, 100, false);
        log.hear();
        assertThat(all().stream().filter(e -> e.source().equals("light")).toList())
                .extracting(LightLog.Event::detail, LightLog.Event::on)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("stopped answering", false),
                        org.assertj.core.groups.Tuple.tuple("stopped answering", true));
    }

    @Test
    void theDeviceIsReadFromTheBrowser() {
        assertThat(LightLog.Source.device("Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) CriOS/141")).isEqualTo("iPhone");
        assertThat(LightLog.Source.device("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Chrome/141")).isEqualTo("Mac");
        assertThat(LightLog.Source.device(null)).isNull();
    }

    @Test
    void aGuestsChangeIsKeptUnderTheirAccountIdAndTheOwnersLineIsAsBefore() throws Exception {
        lights.apply(new Lights.Request("Kitchen", "room", true, 40, null, null, null), LightLog.Source.page("iPhone", ALICE));
        log.hear();
        later(Duration.ofSeconds(5));
        lights.apply(new Lights.Request("Kitchen", "room", true, 40, null, null, null), LightLog.Source.page("iPhone"));
        log.hear();
        later(Duration.ofSeconds(5));

        assertThat(all()).extracting(LightLog.Event::by).containsExactly(null, ALICE);
        assertThat(all()).extracting(LightLog.Event::user).containsOnlyNulls();
        List<String> lines = Files.readAllLines(dir.resolve("history.jsonl"));
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).contains("\"by\":\"" + ALICE + "\"").doesNotContain("user");
        assertThat(lines.get(1)).doesNotContain("user")
                .isEqualTo("{\"at\":" + now.minusSeconds(5).toEpochMilli()
                        + ",\"source\":\"page\",\"detail\":\"iPhone\",\"target\":\"Kitchen\",\"kind\":\"room\",\"on\":true,\"brightness\":40}");
    }

    @Test
    void aGuestsAccountIdIsStillThereAfterARestartAndALineFromBeforeIdsIsReadAsItWas() throws Exception {
        String old = "{\"at\":" + now.minusSeconds(60).toEpochMilli()
                + ",\"source\":\"page\",\"detail\":\"iPhone\",\"target\":\"Kitchen\",\"kind\":\"room\",\"on\":false,\"user\":\"alice\"}";
        Files.writeString(dir.resolve("history.jsonl"), old + "\n");
        lights.apply(new Lights.Request("Kitchen", "room", true, 40, null, null, null), LightLog.Source.page("iPhone", ALICE));
        log.hear();
        later(Duration.ofSeconds(5));

        log = restarted();
        assertThat(all()).extracting(LightLog.Event::by, LightLog.Event::user)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(ALICE, null), org.assertj.core.groups.Tuple.tuple(null, "alice"));
        assertThat(Files.readAllLines(dir.resolve("history.jsonl")).get(0)).as("the old line, untouched").isEqualTo(old);
        assertThat(all().get(0).shownAs("alice")).extracting(LightLog.Event::user, LightLog.Event::by)
                .containsExactly("alice", null);
    }

    @Test
    void aGuestsAskIsNeverMergedIntoTheOwners() {
        lights.apply(new Lights.Request("Kitchen", "room", null, 30, null, null, null), LightLog.Source.page("iPhone"));
        lights.apply(new Lights.Request("Kitchen", "room", null, 60, null, null, null), LightLog.Source.page("iPhone", ALICE));
        later(Duration.ofSeconds(5));
        assertThat(all()).extracting(LightLog.Event::by, LightLog.Event::brightness)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(ALICE, 60), org.assertj.core.groups.Tuple.tuple(null, 30));
    }

    /**
     * A bulb that missed its room's off is sent it again once it answers, a while later. It going dark then is the app's
     * doing: it used to be kept as a change by hand, and the rules then left the room as someone's own setting.
     */
    @Test
    void aBulbSentWhatItShouldBeOnceItAnswersIsNotAChangeByHand() {
        lights.apply(new Lights.Request("Kitchen", "room", true, 200, null, null, null), LightLog.Source.sensorRule("someone is in the kitchen"));
        log.hear();
        later(Duration.ofSeconds(20));
        house.cut.add("Kitchen 1");
        lights.apply(new Lights.Request("Kitchen", "room", false, null, null, null, null), LightLog.Source.sensorRule("nobody is in the kitchen"));
        house.reach.unreachable("Kitchen 1");
        log.hear();
        later(Duration.ofSeconds(40));
        assertThat(house.house().light("Kitchen 1").on()).as("it missed the off").isTrue();

        house.cut.clear();
        house.reach.heard("Kitchen 1");
        log.hear();
        later(Duration.ofSeconds(5));
        assertThat(house.house().light("Kitchen 1").on()).as("sent it again").isFalse();
        assertThat(all()).extracting(LightLog.Event::source).containsOnly("sensor");
        assertThat(lights.setByHand("Kitchen")).isFalse();
    }

    /** The next copy of the app, on the same file. */
    private LightLog restarted() {
        LightLog next = new LightLog(house, dir.resolve("history.jsonl"), () -> now);
        next.take();
        next.hear();
        return next;
    }

    /** The evening's dim takes half a minute; across a release its last part read as set by hand, and stopped the rule. */
    @Test
    void aFadeStillRunningAtARestartIsNotTakenForAChangeByHand() {
        lights.apply(new Lights.Request("Kitchen", "room", true, 200, null, null, 30.0), LightLog.Source.sensorRule("evening"));
        later(Duration.ofSeconds(5));
        house.set(0, true, 120, true);
        log.release();
        now = now.plusSeconds(2);
        LightLog next = restarted();
        now = now.plusSeconds(10);
        house.set(0, true, 180, true);
        next.hear();
        assertThat(next.between(0, Long.MAX_VALUE)).extracting(LightLog.Event::source).containsExactly("sensor");
        assertThat(new Lights(house, next, 30, 10).setByHand("Kitchen")).isFalse();

        // Once it is over, a change is someone's again.
        now = now.plusSeconds(60);
        house.set(0, false, 180, true);
        next.hear();
        assertThat(new Lights(house, next, 30, 10).setByHand("Kitchen")).isTrue();
    }

    @Test
    void theNewestLineSurvivesACrashAndIsKeptOnce() throws Exception {
        lights.apply(new Lights.Request("Kitchen", "room", true, 80, null, null, null), LightLog.Source.page("iPhone"));
        // Gone within the three seconds a line is held for the next step of a slider.
        now = now.plusSeconds(1);
        log = restarted();
        assertThat(all()).singleElement().satisfies(e -> assertThat(e.detail()).isEqualTo("iPhone"));
        later(Duration.ofSeconds(5));
        log = restarted();
        assertThat(all()).hasSize(1);
        assertThat(Files.readAllLines(dir.resolve("history.jsonl"))).hasSize(1);
    }
}
