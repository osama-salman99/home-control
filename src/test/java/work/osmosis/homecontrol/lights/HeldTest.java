package work.osmosis.homecontrol.lights;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.handover.Standby;

/**
 * In a room that follows the sensors, only they (and the page's own switch) turn its lights on or off. A scene, a
 * colour, a warmth or a level picked there on the page changes the lit bulbs; a dark bulb keeps it for when it comes on.
 */
class HeldTest {

    /** A kitchen of two bulbs that the sensors switch, and a hall of one that they do not. */
    static class House2 implements LightGateway {
        final Map<String, Boolean> on = new HashMap<>(Map.of("Kitchen 1", false, "Kitchen 2", false, "Hall 1", false));
        final List<String> sent = new ArrayList<>();
        final List<Change> changes = new ArrayList<>();
        final List<String> readied = new ArrayList<>();

        @Override
        public House house() {
            List<Light> lights = new ArrayList<>();
            for (String n : List.of("Kitchen 1", "Kitchen 2", "Hall 1")) {
                lights.add(new Light(n, "", "", true, true, true, 153, 556, on.get(n), 100, 370, "color_temp", "#ffffff", null, null, true));
            }
            return new House(Link.CONNECTED, Instant.EPOCH,
                    List.of(new Room("Kitchen", List.of("Kitchen 1", "Kitchen 2")), new Room("Hall", List.of("Hall 1"))), lights);
        }

        @Override
        public void send(String name, Change change) {
            sent.add(name);
            changes.add(change);
        }

        @Override
        public boolean ready(String room, int brightness, int warmth) {
            readied.add(room + " " + brightness + " " + warmth);
            return true;
        }

        @Override
        public void listen(Runnable onChange) {
        }
    }

    static final LightLog.Source PAGE = LightLog.Source.page("iPhone");
    static final LightLog.Source RULE = LightLog.Source.sensorRule("someone is in the kitchen");
    static final Scenes.Scene RELAX = Scenes.find("relax"), TOKYO = Scenes.find("tokyo");

    final House2 house = new House2();
    final Lights lights = following(new Lights(house, 30, 10));

    static Lights following(Lights lights) {
        lights.followedBy("Kitchen"::equals);
        return lights;
    }

    static Lights.Request on(String room) {
        return new Lights.Request(room, "room", true, null, null, null, null);
    }

    @Test
    void aScenePickedForADarkRoomLightsNothingAndIsKept() {
        List<Integer> told = new ArrayList<>();
        lights.listen(() -> told.add(lights.view().held().size()));
        assertThat(lights.scene(new Lights.SceneRequest("Kitchen", "room", "tokyo"), PAGE)).isEmpty();
        assertThat(house.sent).as("nobody is in the kitchen: it stays dark").isEmpty();
        Map<String, Held.Look> kept = lights.view().held();
        assertThat(kept.keySet()).containsExactlyInAnyOrder("Kitchen 1", "Kitchen 2");
        assertThat(kept.get("Kitchen 1").scene()).isEqualTo("tokyo");
        assertThat(kept.get("Kitchen 1").colour()).isEqualTo(TOKYO.colourFor(0, 2));
        assertThat(kept.get("Kitchen 2").colour()).isEqualTo(TOKYO.colourFor(1, 2));
        assertThat(lights.holds("Kitchen")).isTrue();
        assertThat(told).as("the page hears, though nothing at the house changed").containsExactly(2);
    }

    @Test
    void whateverSwitchesTheRoomOnNextLightsItInThatLook() {
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "tokyo"), PAGE);
        // The rule, as someone walks in, with the level for now: the colours picked come first.
        lights.apply(new Lights.Request("Kitchen", "room", true, 60, 300, null, null), RULE);
        assertThat(house.sent).containsExactly("Kitchen 1", "Kitchen 2");
        assertThat(house.changes).extracting(Change::on).containsOnly(true);
        assertThat(house.changes).extracting(Change::colour).containsExactly(TOKYO.colourFor(0, 2), TOKYO.colourFor(1, 2));
        assertThat(house.changes).extracting(Change::brightness).containsOnly(TOKYO.brightness());
        assertThat(house.changes).extracting(Change::warmth).containsOnly((Integer) null);
        assertThat(lights.view().held()).as("used once").isEmpty();
    }

    @Test
    void aWhiteSceneKeptByTheWholeRoomComesOnAsOneMessage() {
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "relax"), PAGE);
        assertThat(house.sent).isEmpty();
        assertThat(house.readied).as("left ready, so the switch-on has nothing to wait for")
                .containsExactly("Kitchen " + RELAX.brightness() + " " + RELAX.warmth());
        assertThat(lights.heldWhite("Kitchen")).containsExactly(RELAX.brightness(), RELAX.warmth());

        lights.apply(on("Kitchen"), PAGE);
        assertThat(house.sent).as("the page's own switch lights it, in the scene").containsExactly("Kitchen");
        assertThat(house.changes.get(0)).isEqualTo(new Change(true, RELAX.brightness(), RELAX.warmth(), null, Lights.FADE));
    }

    @Test
    void theLitBulbsChangeAndTheDarkOnesKeepIt() {
        house.on.put("Kitchen 1", true);
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "relax"), PAGE);
        assertThat(house.sent).containsExactly("Kitchen 1");
        assertThat(house.changes.get(0).warmth()).isEqualTo(RELAX.warmth());
        assertThat(lights.view().held().keySet()).containsExactly("Kitchen 2");
    }

    @Test
    void aRoomAllLitTakesASceneAsItAlwaysDid() {
        house.on.put("Kitchen 1", true);
        house.on.put("Kitchen 2", true);
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "relax"), PAGE);
        assertThat(house.sent).containsExactly("Kitchen");
        assertThat(lights.view().held()).isEmpty();
    }

    @Test
    void aColourOrAWarmthPickedForADarkRoomIsKeptToo() {
        lights.apply(new Lights.Request("Kitchen", "room", true, null, null, "#ff0000", null), PAGE);
        assertThat(house.sent).isEmpty();
        assertThat(lights.view().held().get("Kitchen 2").colour()).isEqualTo("#ff0000");

        lights.apply(new Lights.Request("Kitchen", "room", null, null, 400, null, null), PAGE);
        assertThat(house.sent).isEmpty();
        Held.Look kept = lights.view().held().get("Kitchen 2");
        assertThat(kept.warmth()).isEqualTo(400);
        assertThat(kept.colour()).as("a warmth takes the colour's place").isNull();

        // Lit by the rule at the level for now, in the warmth that was picked.
        lights.apply(new Lights.Request("Kitchen", "room", true, 60, 300, null, null), RULE);
        assertThat(house.sent).containsExactly("Kitchen");
        assertThat(house.changes.get(0)).isEqualTo(new Change(true, 60, 400, null, Lights.FADE));
    }

    @Test
    void thePagesDimmerIsKeptAsWellAndTheSwitchLightsItAtThatLevelInTheColoursKept() {
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "tokyo"), PAGE);
        assertThat(lights.apply(new Lights.Request("Kitchen", "room", null, 50, null, null, null), PAGE)).isEmpty();
        assertThat(house.sent).as("a level lights no room the sensors switch").isEmpty();
        assertThat(lights.view().held().get("Kitchen 1")).extracting(Held.Look::brightness, Held.Look::scene).containsExactly(50, "tokyo");

        lights.apply(on("Kitchen"), PAGE);
        assertThat(house.sent).containsExactly("Kitchen 1", "Kitchen 2");
        assertThat(house.changes).extracting(Change::brightness).containsOnly(50);
        assertThat(house.changes).extracting(Change::colour).containsExactly(TOKYO.colourFor(0, 2), TOKYO.colourFor(1, 2));
    }

    /**
     * The whole home's dimmer, dragged from bed, lit the empty kitchen and living room, and nothing switched them off
     * again: the rule only acts when someone comes in or leaves.
     */
    @Test
    void theWholeHomesDimmerLightsNoRoomTheSensorsSwitch() {
        house.on.put("Hall 1", true);
        lights.apply(new Lights.Request("all", "all", null, 3, null, null, null), PAGE);
        assertThat(house.sent).as("the kitchen is dark and empty: it stays dark").containsExactly("Hall");
        assertThat(lights.view().held().keySet()).containsExactlyInAnyOrder("Kitchen 1", "Kitchen 2");
        assertThat(lights.view().held().get("Kitchen 1")).isEqualTo(new Held.Look(3, null, null, null, lights.view().held().get("Kitchen 1").at()));

        // The rule, as someone walks in: at the level that was picked, in the warmth for the time of day.
        lights.apply(new Lights.Request("Kitchen", "room", true, 254, 300, null, null), RULE);
        assertThat(house.sent).containsExactly("Hall", "Kitchen");
        assertThat(house.changes.get(1)).isEqualTo(new Change(true, 3, 300, null, Lights.FADE));
        assertThat(lights.view().held()).as("used once").isEmpty();
    }

    @Test
    void aLevelGoesToTheLitBulbsAndTheDarkOnesKeepIt() {
        house.on.put("Kitchen 1", true);
        lights.apply(new Lights.Request("Kitchen", "room", null, 50, null, null, null), PAGE);
        assertThat(house.sent).containsExactly("Kitchen 1");
        assertThat(house.changes.get(0).on()).as("a level, not a switch").isNull();
        assertThat(lights.view().held().keySet()).containsExactly("Kitchen 2");
    }

    @Test
    void theRulesOwnLevelIsNotHeldBack() {
        // The rule dimming a room it lit (bedtime, the bedroom's 30 minutes) is no pick on the page.
        house.on.put("Kitchen 1", true);
        lights.apply(new Lights.Request("Kitchen", "room", null, 50, null, null, null), RULE);
        assertThat(house.sent).containsExactly("Kitchen");
        assertThat(lights.view().held()).isEmpty();
    }

    @Test
    void switchingADarkRoomOffKeepsWhatWasPicked() {
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "relax"), PAGE);
        lights.apply(new Lights.Request("Kitchen", "room", false, null, null, null, null), RULE);
        assertThat(lights.holds("Kitchen")).isTrue();
    }

    @Test
    void aRoomTheSensorsDoNotSwitchLightsUpAsItAlwaysDid() {
        lights.scene(new Lights.SceneRequest("Hall", "room", "relax"), PAGE);
        lights.apply(new Lights.Request("Hall", "room", true, null, null, "#00ff00", null), PAGE);
        assertThat(house.sent).containsExactly("Hall", "Hall");
        assertThat(lights.view().held()).isEmpty();
    }

    @Test
    void theWholeHomeLightsOnlyTheRoomsNobodySwitchesForYou() {
        lights.scene(new Lights.SceneRequest("all", "all", "relax"), PAGE);
        assertThat(house.sent).containsExactly("Hall");
        assertThat(lights.view().held().keySet()).containsExactlyInAnyOrder("Kitchen 1", "Kitchen 2");
    }

    @Test
    void oneBulbOfSuchARoomKeepsItsColourAsWell() {
        lights.apply(new Lights.Request("Kitchen 2", "light", true, null, null, "#00ff00", null), PAGE);
        assertThat(house.sent).isEmpty();
        assertThat(lights.view().held().keySet()).containsExactly("Kitchen 2");
        // Switched on by itself, it takes it; the other bulb is left alone.
        lights.apply(new Lights.Request("Kitchen 2", "light", true, null, null, null, null), PAGE);
        assertThat(house.sent).containsExactly("Kitchen 2");
        assertThat(house.changes.get(0).colour()).isEqualTo("#00ff00");
    }

    @Test
    void onlyAPickOnThePageIsHeldBack() {
        // The rule putting a scene back as someone walks in must light the room.
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "relax"), LightLog.Source.sensorRuleBack("someone is in the kitchen"));
        assertThat(house.sent).containsExactly("Kitchen");
    }

    @Test
    void aColourPickedOnceTheRoomNoLongerFollowsWinsOverWhatWasKept() {
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "tokyo"), PAGE);
        lights.followedBy(room -> false);
        lights.apply(new Lights.Request("Kitchen", "room", true, null, null, "#00ff00", null), PAGE);
        assertThat(house.sent).containsExactly("Kitchen");
        assertThat(house.changes.get(0).colour()).isEqualTo("#00ff00");
        assertThat(lights.view().held()).isEmpty();
    }

    @Test
    void aBulbLitBySomethingElseKeepsNothingMore() {
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "tokyo"), PAGE);
        house.on.put("Kitchen 1", true);
        assertThat(lights.view().held().keySet()).as("lit at the wall or by a remote: it shows what it shows").containsExactly("Kitchen 2");
    }

    @Test
    void aPickThatLitNothingIsNoLineOfTheHistoryAndTheRuleStillCountsAsItsOwn(@TempDir Path dir) {
        LightLog history = new LightLog(house, dir.resolve("history.jsonl"), Instant::now);
        Lights kept = following(new Lights(house, history, 30, 10));
        kept.scene(new Lights.SceneRequest("Kitchen", "room", "relax"), PAGE);
        assertThat(history.all()).as("no light changed").isEmpty();
        assertThat(kept.setByHand("Kitchen")).as("a dark room nobody switched: the rule may still light it ahead").isFalse();

        kept.apply(new Lights.Request("Kitchen", "room", true, 60, 300, null, null), LightLog.Source.sensorRulePicked("someone is in the kitchen"));
        LightLog.Event line = history.all().get(0);
        assertThat(line.scene()).as("the history names the scene it came on in").isEqualTo("relax");
        assertThat(line.brightness()).isEqualTo(RELAX.brightness());
        assertThat(kept.setByHand("Kitchen")).as("picked by hand: the level for the evening leaves it alone").isTrue();
    }

    @Test
    void aLookIsKeptForFourHours() {
        Held held = new Held();
        held.keep(Map.of("Kitchen 1", new Held.Look(200, null, "#ff0000", "tokyo", 1_000)));
        assertThat(held.of("Kitchen 1", 1_000 + Held.KEEP.toMillis() - 1)).isNotNull();
        assertThat(held.of("Kitchen 1", 1_000 + Held.KEEP.toMillis())).as("an afternoon's pick does not light the night").isNull();
        assertThat(held.all(1_000 + Held.KEEP.toMillis())).isEmpty();
    }

    @Test
    void aLevelPickedLaterGoesOnTopOfTheLookKept() {
        Held held = new Held();
        held.keep(Map.of("Kitchen 1", new Held.Look(200, null, "#ff0000", "tokyo", 1_000)));
        held.keep(Map.of("Kitchen 1", new Held.Look(80, null, null, null, 2_000)));
        assertThat(held.of("Kitchen 1", 2_000)).isEqualTo(new Held.Look(80, null, "#ff0000", "tokyo", 2_000));
        held.keep(Map.of("Kitchen 1", new Held.Look(null, 400, null, null, 3_000)));
        assertThat(held.of("Kitchen 1", 3_000)).as("a new warmth is a new look: the scene's name goes").isEqualTo(new Held.Look(80, 400, null, null, 3_000));
    }

    @Test
    void theNextReleasesCopyStillKnowsWhatWasPicked(@TempDir Path dir) {
        String file = dir.resolve("held.json").toString();
        Held first = new Held(file, Standby.alone());
        long now = System.currentTimeMillis();
        first.keep(Map.of("Kitchen 1", new Held.Look(200, null, "#ff0000", "tokyo", now)));
        Held next = new Held(file, Standby.alone());
        assertThat(next.of("Kitchen 1", now)).isEqualTo(new Held.Look(200, null, "#ff0000", "tokyo", now));
        first.drop(List.of("Kitchen 1"));
        next.take();
        assertThat(next.isEmpty()).as("used by the other copy meanwhile").isTrue();
    }
}
