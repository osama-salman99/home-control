package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.lights.LightLog.Event;
import work.osmosis.homecontrol.reflex.Labels.Label;
import work.osmosis.homecontrol.reflex.Labels.Strength;

class LabelsTest {

    static final Map<String, List<String>> ROOMS = Map.of(
            "Living room", List.of("Living room 1", "Living room 2"), "Kitchen", List.of("Kitchen 1"));
    static final ObjectMapper JSON = new ObjectMapper();

    static Event rule(long at, String room, boolean on) {
        return new Event(at, "sensor", "why", room, "room", on, null, null, null, null, null);
    }

    static Event page(long at, String target, String kind, boolean on) {
        return new Event(at, "page", "iPhone", target, kind, on, null, null, null, null, null);
    }

    static Event atTheLight(long at, boolean on, String... bulbs) {
        return new Event(at, "outside", null, null, null, on, null, null, null, null, List.of(bulbs));
    }

    static List<JsonNode> lines(String... json) {
        return java.util.Arrays.stream(json).map(JSON::readTree).toList();
    }

    @Test
    void aRoomSwitchedBackOnSoonAfterTheRuleSwitchedItOffWasOccupied() {
        List<Label> l = Labels.fromLights(List.of(rule(1_000, "Living room", false), page(31_000, "Living room", "room", true)), ROOMS);
        assertThat(l).singleElement().satisfies(x -> {
            assertThat(x.room()).isEqualTo("Living room");
            assertThat(x.present()).isTrue();
            assertThat(x.strength()).isEqualTo(Strength.STRONG);
            assertThat(x.at()).as("the moment the rule was wrong").isEqualTo(1_000);
        });
    }

    @Test
    void aBulbSwitchedOnAtTheLightCountsForItsRoomOnly() {
        List<Label> l = Labels.fromLights(List.of(rule(1_000, "Kitchen", false), rule(2_000, "Living room", false),
                atTheLight(20_000, true, "Kitchen 1")), ROOMS);
        assertThat(l).singleElement().satisfies(x -> {
            assertThat(x.room()).isEqualTo("Kitchen");
            assertThat(x.present()).isTrue();
        });
    }

    @Test
    void theWholeHomeSwitchedOnIsOnlyLikely() {
        List<Label> l = Labels.fromLights(List.of(rule(1_000, "Living room", false), page(10_000, "All", "all", true)), ROOMS);
        assertThat(l).singleElement().extracting(Label::strength).isEqualTo(Strength.WEAK);
    }

    @Test
    void lateOrRepeatedChangesByHandSayNothing() {
        assertThat(Labels.fromLights(List.of(rule(0, "Living room", false),
                page(Labels.BACK_ON + 1, "Living room", "room", true)), ROOMS)).as("too late to be a correction").isEmpty();
        assertThat(Labels.fromLights(List.of(rule(0, "Living room", false), page(5_000, "Living room", "room", true),
                page(8_000, "Living room", "room", false), page(9_000, "Living room", "room", true)), ROOMS))
                .as("one correction per action of the rule").hasSize(1);
        assertThat(Labels.fromLights(List.of(page(5_000, "Living room", "room", true)), ROOMS))
                .as("the rule did nothing to correct").isEmpty();
        assertThat(Labels.fromLights(List.of(rule(0, "Living room", true), page(5_000, "Living room", "room", true)), ROOMS))
                .as("agreeing with the rule is no correction").isEmpty();
    }

    @Test
    void aRoomSwitchedOffSoonAfterTheRuleLitItWasLikelyEmpty() {
        List<Label> l = Labels.fromLights(List.of(rule(0, "Kitchen", true), page(20_000, "Kitchen", "room", false)), ROOMS);
        assertThat(l).singleElement().satisfies(x -> {
            assertThat(x.present()).isFalse();
            assertThat(x.strength()).isEqualTo(Strength.WEAK);
        });
        assertThat(Labels.fromLights(List.of(rule(0, "Kitchen", true), page(Labels.OFF_SOON + 1, "Kitchen", "room", false)), ROOMS))
                .as("off later is just leaving").isEmpty();
        assertThat(Labels.fromLights(List.of(rule(0, "Kitchen", true), page(5_000, "All", "all", false)), ROOMS))
                .as("switching everything off says nothing of one room").isEmpty();
    }

    @Test
    void eachLabelCarriesWhatTheRuleTookTheRoomToBeThen() {
        List<Event> events = List.of(rule(1_000, "Living room", true), rule(5_000, "Living room", false),
                page(6_000, "Living room", "room", true), rule(7_000, "Kitchen", true));
        List<Label> l = Labels.withRule(List.of(new Label(500, "Living room", true, Strength.SAID, "said"),
                new Label(2_000, "Living room", true, Strength.SAID, "said"),
                new Label(5_000, "Living room", true, Strength.STRONG, "switched back on"),
                new Label(9_000, "Living room", true, Strength.SAID, "said"),
                new Label(9_000, "Kitchen", true, Strength.SAID, "said")), events, ROOMS);
        assertThat(l).extracting(Label::rule).as("a change by hand is not the rule's view")
                .containsExactly(null, true, false, false, true);
    }

    @Test
    void anAnswerKeepsWhatTheRuleThoughtWhenItWasGiven() {
        List<Label> l = Labels.answers(lines(
                "{\"at\":\"2026-10-29T21:00:00Z\",\"said\":\"bedroom\",\"reflex\":{\"present\":true}}",
                "{\"at\":\"2026-11-04T21:00:00Z\",\"said\":\"bedroom\",\"reflex\":{\"present\":true,"
                        + "\"rooms\":{\"Living room\":{\"present\":false},\"Kitchen\":{\"present\":true}}}}"), JSON);
        assertThat(l).extracting(Label::room, Label::rule).containsExactly(
                org.assertj.core.groups.Tuple.tuple("Living room", true), org.assertj.core.groups.Tuple.tuple("Kitchen", null), org.assertj.core.groups.Tuple.tuple("Bedroom", null),
                org.assertj.core.groups.Tuple.tuple("Living room", false), org.assertj.core.groups.Tuple.tuple("Kitchen", true), org.assertj.core.groups.Tuple.tuple("Bedroom", null));
        assertThat(Labels.withRule(l, List.of(rule(0, "Kitchen", false)), ROOMS)).extracting(Label::rule)
                .as("what was kept wins over the lights").containsExactly(true, false, null, false, true, null);
    }

    @Test
    void theRuleSaysSomeoneIsThereWhileItHoldsTheRoomLit() {
        List<Label> l = Labels.answers(lines(
                "{\"at\":\"2026-10-29T21:00:00Z\",\"said\":\"here\",\"reflex\":{\"present\":false,\"keptOn\":\"still\"}}",
                "{\"at\":\"2026-11-04T21:00:00Z\",\"said\":\"bedroom\",\"reflex\":{\"rooms\":{"
                        + "\"Living room\":{\"present\":false,\"waiting\":true,\"keptOn\":null},"
                        + "\"Kitchen\":{\"present\":false,\"waiting\":false,\"keptOn\":\"still\"}}}}",
                "{\"at\":\"2026-11-04T22:00:00Z\",\"said\":\"bedroom\",\"reflex\":{\"rooms\":{"
                        + "\"Living room\":{\"present\":false,\"waiting\":false,\"keptOn\":null}}}}"), JSON);
        assertThat(l).extracting(Label::rule).as("kept on, counting down, kept on, then dark; the bedroom follows nothing yet")
                .containsExactly(true, true, true, null, false, null, null);
    }

    /** The bedroom's lights follow nothing, yet the sensors know someone lies in it: that is what an answer is scored on. */
    @Test
    void anAnswerIsScoredOnWhatTheSensorsSaidNotOnTheLights() {
        List<Label> l = Labels.answers(lines(
                "{\"at\":\"2026-12-27T10:52:22Z\",\"said\":\"bedroom\",\"reflex\":{\"auto\":{\"Living room\":true,\"Kitchen\":true,\"Bedroom\":false},\"rooms\":{"
                        + "\"Living room\":{\"present\":false,\"waiting\":true,\"keptOn\":\"still\",\"is\":\"UNKNOWN\"},"
                        + "\"Kitchen\":{\"present\":false,\"waiting\":true,\"keptOn\":null,\"is\":\"NOBODY\"},"
                        + "\"Bedroom\":{\"present\":false,\"waiting\":false,\"keptOn\":null,\"is\":\"SOMEONE\"}}}}",
                // Kept a day earlier, before the sensors' view was: the bedroom, which followed nothing, is not scored.
                "{\"at\":\"2026-12-27T10:25:49Z\",\"said\":\"bedroom\",\"reflex\":{\"auto\":{\"Living room\":true,\"Kitchen\":true,\"Bedroom\":false},\"rooms\":{"
                        + "\"Living room\":{\"present\":false},\"Kitchen\":{\"present\":false},\"Bedroom\":{\"present\":false}}}}"), JSON);
        assertThat(l).extracting(Label::room, Label::rule).containsExactly(
                org.assertj.core.groups.Tuple.tuple("Living room", true), org.assertj.core.groups.Tuple.tuple("Kitchen", false), org.assertj.core.groups.Tuple.tuple("Bedroom", true),
                org.assertj.core.groups.Tuple.tuple("Living room", false), org.assertj.core.groups.Tuple.tuple("Kitchen", false), org.assertj.core.groups.Tuple.tuple("Bedroom", null));
    }

    /** A spot marked for three days ago: the rule as it is when it is marked says nothing of then. */
    @Test
    void aSpotMarkedForThePastIsNotScoredAgainstTheRuleOfNow() {
        String reflex = ",\"reflex\":{\"rooms\":{\"Living room\":{\"present\":true},\"Kitchen\":{\"present\":false}}}}";
        List<Label> l = Labels.answers(lines(
                "{\"at\":\"2026-11-02T21:00:00Z\",\"noted\":\"2026-11-05T21:00:00Z\",\"said\":\"spot\",\"spot\":{\"x\":2.0,\"z\":3.0}" + reflex,
                "{\"at\":\"2026-11-05T21:00:00Z\",\"noted\":\"2026-11-05T21:00:00.400Z\",\"said\":\"spot\",\"spot\":{\"x\":2.0,\"z\":3.0}" + reflex), JSON);
        assertThat(l).extracting(Label::rule).containsExactly(null, null, null, true, false, null);
    }

    /** Tapping "Kitchen" switches the living room off under the rule's name; switching it back on is no rule miss. */
    @Test
    void theRuleFollowingAnAnswerIsNotCorrected() {
        Event told = new Event(1_000, "sensor", "you said you are not in it", "Living room", "room", false, null, null, null, null, null);
        assertThat(Labels.fromLights(List.of(told, page(40_000, "Living room", "room", true)), ROOMS)).isEmpty();
        assertThat(Labels.fromLights(List.of(rule(0, "Living room", false), told, page(40_000, "Living room", "room", true)), ROOMS))
                .as("nor the rule's own switch before it").isEmpty();
    }

    @Test
    void anAnswerToThePhonesQuestionIsMarkedAsAFairSample() {
        List<Label> l = Labels.answers(lines(
                "{\"at\":\"2026-11-05T09:03:00Z\",\"said\":\"kitchen\",\"asked\":\"2026-11-05T09:00:00Z\"}",
                "{\"at\":\"2026-11-05T10:00:00Z\",\"said\":\"kitchen\"}"), JSON);
        assertThat(l).extracting(Label::asked).containsExactly(true, true, true, false, false, false);
        assertThat(l.get(0).withRule(true).asked()).isTrue();
    }

    @Test
    void theOldButtonsSpeakOfTheLivingRoomOnly() {
        List<Label> l = Labels.answers(lines("{\"at\":\"2026-10-29T21:00:00Z\",\"said\":\"here\"}",
                "{\"at\":\"2026-10-29T21:05:00Z\",\"said\":\"away\"}"), JSON);
        assertThat(l).extracting(Label::room).containsExactly("Living room", "Living room");
        assertThat(l).extracting(Label::present).containsExactly(true, false);
        assertThat(l).extracting(Label::strength).containsOnly(Strength.SAID);
    }

    @Test
    void namingARoomSaysTheOthersWereEmpty() {
        assertThat(Labels.answers(lines("{\"at\":\"2026-11-01T21:00:00Z\",\"said\":\"kitchen\"}"), JSON))
                .extracting(Label::room, Label::present)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("Kitchen", true),
                        org.assertj.core.groups.Tuple.tuple("Living room", false), org.assertj.core.groups.Tuple.tuple("Bedroom", false));
        assertThat(Labels.answers(lines("{\"at\":\"2026-11-01T21:00:00Z\",\"said\":\"not in any\"}"), JSON))
                .extracting(Label::present).containsExactly(false, false, false);
    }

    @Test
    void aMarkedSpotCountsForTheRoomItIsIn() {
        List<Label> l = Labels.answers(lines("{\"at\":\"2026-11-01T21:00:00Z\",\"said\":\"spot\",\"spot\":{\"x\":2.0,\"z\":7.5}}",
                "{\"at\":\"2026-11-01T21:00:00Z\",\"said\":\"spot\",\"spot\":{\"x\":8.5,\"z\":7.0}}",
                "{\"said\":\"here\"}", "{\"at\":\"2026-11-01T21:00:00Z\",\"said\":\"something new\"}"), JSON);
        assertThat(l).as("the bathroom, a line with no time and an unknown answer say nothing")
                .extracting(Label::room, Label::present)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("Kitchen", true),
                        org.assertj.core.groups.Tuple.tuple("Living room", false), org.assertj.core.groups.Tuple.tuple("Bedroom", false));
    }

    @Test
    void beingInTheBedroomIsKnownFromAnAnswerOrAMark() {
        for (String said : List.of("\"said\":\"bedroom\"", "\"said\":\"spot\",\"spot\":{\"x\":7.0,\"z\":3.0}")) {
            assertThat(Labels.answers(lines("{\"at\":\"2026-11-01T21:00:00Z\"," + said + "}"), JSON))
                    .extracting(Label::room, Label::present).containsExactly(org.assertj.core.groups.Tuple.tuple("Living room", false),
                            org.assertj.core.groups.Tuple.tuple("Kitchen", false), org.assertj.core.groups.Tuple.tuple("Bedroom", true));
        }
        // Once the rule has a view of the bedroom, it is read like the others'.
        assertThat(Labels.answers(lines("{\"at\":\"2026-12-28T21:00:00Z\",\"said\":\"bedroom\",\"reflex\":{\"rooms\":"
                + "{\"Bedroom\":{\"present\":true}}}}"), JSON)).last().extracting(Label::rule).isEqualTo(true);
    }
}
