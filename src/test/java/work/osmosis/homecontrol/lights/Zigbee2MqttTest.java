package work.osmosis.homecontrol.lights;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Fed the messages Zigbee2MQTT really sends (shapes from its 2.x bridge topics). */
class Zigbee2MqttTest {

    static final String DEVICES = """
            [{"ieee_address":"0x0000000000a00002","type":"Coordinator","friendly_name":"Coordinator","definition":null},
             {"ieee_address":"0x0000000000a00004","type":"Router","friendly_name":"Living room L1","disabled":false,
              "definition":{"model":"LCA022","vendor":"Philips","exposes":[
                {"type":"light","features":[{"name":"state","type":"binary"},
                  {"name":"brightness","type":"numeric","value_min":0,"value_max":254},
                  {"name":"color_temp","type":"numeric","value_min":153,"value_max":500},
                  {"name":"color_xy","type":"composite"},{"name":"color_hs","type":"composite"}]},
                {"type":"enum","name":"effect"}]}},
             {"ieee_address":"0x0000000000a00005","type":"Router","friendly_name":"Kitchen 1","disabled":false,
              "definition":{"model":"RB 287 C","vendor":"Innr","exposes":[
                {"type":"light","features":[{"name":"state","type":"binary"},
                  {"name":"brightness","type":"numeric"},
                  {"name":"color_temp","type":"numeric","value_min":200,"value_max":454},
                  {"name":"color_xy","type":"composite"}]}]}},
             {"ieee_address":"0x0000000000a00006","type":"Router","friendly_name":"hall/spot","disabled":false,
              "definition":{"model":"X","vendor":"Y","exposes":[{"type":"light","features":[{"name":"state"}]}]}},
             {"ieee_address":"0x0000000000a00007","type":"EndDevice","friendly_name":"Hall sensor","disabled":false,
              "definition":{"model":"Z","vendor":"Y","exposes":[{"type":"binary","name":"occupancy"}]}}]
            """;
    static final String GROUPS = """
            [{"id":1,"friendly_name":"Living room","members":[{"ieee_address":"0x0000000000a00004","endpoint":11}],"scenes":[]},
             {"id":2,"friendly_name":"Kitchen","members":[{"ieee_address":"0x0000000000a00005","endpoint":1},
               {"ieee_address":"0x0000000000a00005","endpoint":2}],"scenes":[]}]
            """;

    Zigbee2Mqtt z;

    @BeforeEach
    void setUp() {
        z = new Zigbee2Mqtt();
    }

    private Zigbee2Mqtt.Heard say(String topic, String payload) {
        return z.accept(topic, payload.getBytes(StandardCharsets.UTF_8));
    }

    private House house() {
        return z.house(Link.CONNECTED, Instant.EPOCH);
    }

    @Test
    void readsTheBulbsAndRooms() {
        assertThat(say("bridge/devices", DEVICES)).isEqualTo(Zigbee2Mqtt.Heard.BULBS);
        say("bridge/groups", GROUPS);
        House h = house();
        // Only lights, sorted, and not the one whose name would clash with the topics.
        assertThat(h.lights()).extracting(Light::name).containsExactly("Kitchen 1", "Living room L1");
        Light kitchen = h.light("Kitchen 1");
        assertThat(kitchen.canColour()).isTrue();
        assertThat(kitchen.warmthMin()).isEqualTo(200);
        assertThat(kitchen.warmthMax()).isEqualTo(454);
        assertThat(kitchen.on()).isNull();
        assertThat(h.rooms()).extracting(Room::name).containsExactly("Living room", "Kitchen");
        // A bulb listed twice (two endpoints) counts once.
        assertThat(h.room("Kitchen").lights()).containsExactly("Kitchen 1");
    }

    @Test
    void roomsArriveBeforeTheBulbs() {
        say("bridge/groups", GROUPS);
        say("bridge/devices", DEVICES);
        assertThat(house().room("Living room").lights()).containsExactly("Living room L1");
    }

    @Test
    void keepsWhatABulbSaidBefore() {
        say("bridge/devices", DEVICES);
        assertThat(say("Living room L1", "{\"state\":\"ON\",\"brightness\":200,\"color_temp\":370,\"color_mode\":\"color_temp\"}"))
                .isEqualTo(Zigbee2Mqtt.Heard.CHANGED);
        say("Living room L1", "{\"brightness\":40}");
        Light l = house().light("Living room L1");
        assertThat(l.on()).isTrue();
        assertThat(l.brightness()).isEqualTo(40);
        assertThat(l.warmth()).isEqualTo(370);
        assertThat(l.shade()).isEqualTo(Colours.fromMired(370));
    }

    @Test
    void aColourIsShownAsTheBulbGivesItOff() {
        say("bridge/devices", DEVICES);
        double[] xy = Colours.toBulb("#ff0000", Colours.INNR);
        say("Kitchen 1", "{\"state\":\"ON\",\"color_mode\":\"xy\",\"color\":{\"x\":" + xy[0] + ",\"y\":" + xy[1] + "}}");
        String shade = house().light("Kitchen 1").shade();
        int v = Integer.parseInt(shade.substring(1), 16);
        assertThat((v >> 16) & 255).isEqualTo(255);
        assertThat((v >> 8) & 255).isLessThan(40);
        assertThat(v & 255).isLessThan(40);
    }

    @Test
    void availabilityAndTheBridge() {
        say("bridge/devices", DEVICES);
        say("Kitchen 1/availability", "{\"state\":\"offline\"}");
        say("Living room L1/availability", "online");
        assertThat(house().light("Kitchen 1").online()).isFalse();
        assertThat(house().light("Living room L1").online()).isTrue();
        say("bridge/state", "{\"state\":\"online\"}");
        assertThat(z.bridgeOnline()).isTrue();
        say("bridge/state", "offline");
        assertThat(z.bridgeOnline()).isFalse();
    }

    static final String FAILED_GET = "{\"level\":\"error\",\"message\":\"z2m: Publish 'get' 'state' to 'Kitchen 1' failed: "
            + "'Error: ZCL command 0x0000000000a00005/1 genOnOff.read([\\\"onOff\\\"]) failed (Data request failed)'\"}";

    /**
     * A room cut at the wall right after it was switched on: the page would show it on for two minutes, while
     * Zigbee2MQTT pings one bulb at a time. The bulb that fails the app's own check shows as not answering.
     */
    @Test
    void aBulbThatFailsTheCheckAfterAChangeShowsAsNotAnswering() {
        say("bridge/devices", DEVICES);
        say("bridge/groups", GROUPS);
        say("Kitchen 1/availability", "{\"state\":\"online\"}");
        say("Kitchen 1", "{\"state\":\"ON\",\"brightness\":254}");
        assertThat(z.toCheck("Kitchen")).containsExactly("Kitchen 1");

        z.checking("Kitchen 1", Instant.now());
        assertThat(say("bridge/logging", FAILED_GET)).isEqualTo(Zigbee2Mqtt.Heard.CHANGED);
        assertThat(house().light("Kitchen 1").online()).isFalse();
        assertThat(z.checked("Kitchen 1")).as("still quiet, so asked again later").isTrue();

        // Asked again, and no failure this time: it answered.
        z.checking("Kitchen 1", Instant.now());
        assertThat(z.checked("Kitchen 1")).isFalse();
        assertThat(house().light("Kitchen 1").online()).isTrue();
    }

    @Test
    void zigbee2mqttsOwnWordReplacesTheCheck() {
        say("bridge/devices", DEVICES);
        say("bridge/groups", GROUPS);
        say("Kitchen 1/availability", "online");
        z.checking("Kitchen 1", Instant.now());
        say("bridge/logging", FAILED_GET);
        assertThat(house().light("Kitchen 1").online()).isFalse();
        say("Kitchen 1/availability", "online");
        assertThat(house().light("Kitchen 1").online()).isTrue();
        assertThat(z.checked("Kitchen 1")).as("nothing left to ask").isFalse();
        // Once Zigbee2MQTT calls a bulb offline, the app stops asking it.
        say("Kitchen 1/availability", "offline");
        assertThat(z.toCheck("Kitchen")).isEmpty();
    }

    @Test
    void aFailureNobodyAskedAboutIsNotBelieved() {
        say("bridge/devices", DEVICES);
        say("Kitchen 1/availability", "online");
        // The many questions sent on connecting can fail on a busy mesh; only the check after a change counts.
        assertThat(say("bridge/logging", FAILED_GET)).isEqualTo(Zigbee2Mqtt.Heard.NOTHING);
        assertThat(house().light("Kitchen 1").online()).isTrue();
        assertThat(say("bridge/logging", "{\"level\":\"error\",\"message\":\"Publish 'get' 'state' to 'Hall sensor' failed\"}"))
                .isEqualTo(Zigbee2Mqtt.Heard.NOTHING);
    }

    @Test
    void ignoresWhatIsNotABulbsState() {
        say("bridge/devices", DEVICES);
        assertThat(say("Kitchen 1/set", "{\"state\":\"OFF\"}")).isEqualTo(Zigbee2Mqtt.Heard.NOTHING);
        assertThat(say("bridge/logging", "{\"level\":\"info\"}")).isEqualTo(Zigbee2Mqtt.Heard.NOTHING);
        assertThat(say("Kitchen 1", "not json")).isEqualTo(Zigbee2Mqtt.Heard.NOTHING);
        assertThat(say("Kitchen 1", "")).isEqualTo(Zigbee2Mqtt.Heard.NOTHING);
        assertThat(say("Hall sensor", "{\"occupancy\":true}")).isEqualTo(Zigbee2Mqtt.Heard.NOTHING);
        assertThat(house().light("Kitchen 1").on()).isNull();
    }

    @Test
    void forgetsStatesWhenTheConnectionDrops() {
        say("bridge/devices", DEVICES);
        say("Kitchen 1", "{\"state\":\"ON\"}");
        z.forgetStates();
        assertThat(house().light("Kitchen 1").on()).isNull();
        assertThat(house().lights()).hasSize(2);
    }

    @Test
    void buildsTheMessageZigbee2MqttTakes() {
        assertThat(Zigbee2Mqtt.payload(new Change(true, 120, 370, null, 2.0), Colours.HUE_C))
                .isEqualTo("{\"state\":\"ON\",\"brightness\":120,\"color_temp\":370,\"transition\":2.0}");
        // No change goes out without a fade, nor with one quicker than half a second.
        // A colour goes as the bulb's own deepest red, not the screen's red that an Innr bulb shows pinkish.
        assertThat(Zigbee2Mqtt.payload(new Change(null, null, null, "#ff0000", null), Colours.INNR))
                .isEqualTo("{\"color\":{\"x\":0.6987,\"y\":0.2995},\"transition\":0.5}");
        assertThat(Zigbee2Mqtt.payload(new Change(false, null, null, null, 0.0), Colours.HUE_C))
                .isEqualTo("{\"state\":\"OFF\",\"transition\":0.5}");
    }

    @Test
    void aLitRoomGetsItsLevelAndWarmthAtOnceButABulbSwitchedOnGetsOneMessage() {
        say("bridge/devices", DEVICES);
        say("bridge/groups", GROUPS);
        Change scene = new Change(true, 200, 300, null, null);
        say("Kitchen 1", "{\"state\":\"OFF\"}");
        // Off: one message, so Zigbee2MQTT switches the bulb on before it sends the warmth.
        assertThat(z.payloads("Kitchen", scene)).containsExactly(
                "{\"state\":\"ON\",\"brightness\":200,\"color_temp\":300,\"transition\":0.5}");
        say("Kitchen 1", "{\"state\":\"ON\"}");
        // Lit: two messages, so the warmth does not wait 200 ms behind the level.
        assertThat(z.payloads("Kitchen", scene)).containsExactly(
                "{\"state\":\"ON\",\"brightness\":200,\"transition\":0.5}",
                "{\"color_temp\":300,\"transition\":0.5}");
        assertThat(z.payloads("Kitchen 1", new Change(null, 90, null, "#ff0000", null))).hasSize(2);
        // Nothing to split: a level alone, a colour alone, or switching off.
        assertThat(z.payloads("Kitchen", new Change(null, 90, null, null, null))).hasSize(1);
        assertThat(z.payloads("Kitchen", new Change(null, null, 300, null, null))).hasSize(1);
        assertThat(z.payloads("Kitchen", new Change(false, null, null, null, null))).hasSize(1);
        // A bulb nobody has heard from yet counts as not lit.
        assertThat(z.payloads("Living room", scene)).hasSize(1);
    }

    static final String BOTH = """
            [{"id":3,"friendly_name":"Both","members":[{"ieee_address":"0x0000000000a00004","endpoint":11},
               {"ieee_address":"0x0000000000a00005","endpoint":1}],"scenes":[]}]
            """;

    /**
     * A theme picked while the lights were off lit them in the old theme first, then turned them to the new one.
     * Now the new colour and the lowest level are set while they are dark, so the switch-on fades straight into it.
     */
    @Test
    void aRoomSwitchedOnFromDarkGetsItsColourAndLevelSetFirst() {
        say("bridge/devices", DEVICES);
        say("bridge/groups", BOTH);
        say("Kitchen 1", "{\"state\":\"OFF\",\"brightness\":144}");
        say("Living room L1", "{\"state\":\"OFF\",\"brightness\":1}");
        Change red = new Change(true, 200, null, "#ff0000", 0.5);
        // All of the room is off: both settings go to the room, each as its own message, at once.
        Map<String, List<String>> first = z.firstSteps("Both", red, b -> false);
        assertThat(first).containsOnlyKeys("Both");
        assertThat(first.get("Both")).hasSize(2);
        assertThat(first.get("Both").get(0)).isEqualTo("{\"state\":null,\"brightness\":1,\"transition\":0}");
        assertThat(first.get("Both").get(1)).startsWith("{\"color\":{\"x\":").endsWith("},\"transition\":0}");
        // A warm white goes as its warmth.
        assertThat(z.firstSteps("Both", new Change(true, 200, 400, null, 0.5), b -> false).get("Both"))
                .contains("{\"color_temp\":400,\"transition\":0}");
        // One bulb lit: only the dark one is set, so the lit one does not jump.
        say("Living room L1", "{\"state\":\"ON\"}");
        assertThat(z.firstSteps("Both", red, b -> false)).containsOnlyKeys("Kitchen 1");
        // A bulb just told to switch on counts as lit even before Zigbee2MQTT says so.
        assertThat(z.firstSteps("Both", red, b -> b.equals("Kitchen 1"))).isEmpty();
        // Nothing goes first when nothing is switched on, or when all of it is lit.
        say("Living room L1", "{\"state\":\"OFF\"}");
        assertThat(z.firstSteps("Both", new Change(false, null, null, null, 0.5), b -> false)).isEmpty();
        assertThat(z.firstSteps("Both", new Change(null, null, null, "#ff0000", 0.5), b -> false)).isEmpty();
        say("Kitchen 1", "{\"state\":\"ON\"}");
        say("Living room L1", "{\"state\":\"ON\"}");
        assertThat(z.firstSteps("Both", red, b -> false)).isEmpty();
    }

    /** Each step sent first is waited for, with the room still dark: a room holding the look lights at once. */
    @Test
    void aDarkRoomAlreadyHoldingTheLookGetsNothingFirst() {
        say("bridge/devices", DEVICES);
        say("bridge/groups", BOTH);
        say("Kitchen 1", "{\"state\":\"OFF\",\"brightness\":144,\"color_temp\":447,\"color_mode\":\"color_temp\"}");
        say("Living room L1", "{\"state\":\"OFF\",\"brightness\":144,\"color_temp\":447,\"color_mode\":\"color_temp\"}");
        assertThat(z.firstSteps("Both", new Change(true, 144, 447, null, 0.5), b -> false)).isEmpty();
        // A level close by: the bulbs come on at their own and move the rest within the fade.
        assertThat(z.firstSteps("Both", new Change(true, 127, 447, null, 0.5), b -> false)).isEmpty();
        // Another warmth is still set first, and alone.
        assertThat(z.firstSteps("Both", new Change(true, 144, 300, null, 0.5), b -> false).get("Both"))
                .containsExactly("{\"color_temp\":300,\"transition\":0}");
        // A level far from theirs is still lowered first.
        assertThat(z.firstSteps("Both", new Change(true, 20, 447, null, 0.5), b -> false).get("Both"))
                .containsExactly("{\"state\":null,\"brightness\":1,\"transition\":0}");
        // One bulb left showing a colour does not hold the warmth, whatever number it still gives for it.
        say("Kitchen 1", "{\"state\":\"OFF\",\"brightness\":144,\"color_temp\":447,\"color_mode\":\"xy\"}");
        assertThat(z.firstSteps("Both", new Change(true, 144, 447, null, 0.5), b -> false).get("Both"))
                .containsExactly("{\"color_temp\":447,\"transition\":0}");
    }

    @Test
    void aDarkRoomIsLeftReadyOnlyForWhatItsBulbsDoNotHold() {
        say("bridge/devices", DEVICES);
        say("bridge/groups", BOTH);
        // A Hue bulb faded off sits at the lowest level; the Innr one keeps the level and warmth it had.
        say("Living room L1", "{\"state\":\"OFF\",\"brightness\":1,\"color_temp\":447,\"color_mode\":\"color_temp\"}");
        say("Kitchen 1", "{\"state\":\"OFF\",\"brightness\":254,\"color_temp\":366,\"color_mode\":\"color_temp\"}");
        assertThat(z.readySteps("Both", 144, 447)).containsExactly(
                "{\"state\":null,\"brightness\":144,\"transition\":0}", "{\"color_temp\":447,\"transition\":0}");
        say("Kitchen 1", "{\"state\":\"OFF\",\"brightness\":144,\"color_temp\":447,\"color_mode\":\"color_temp\"}");
        assertThat(z.readySteps("Both", 144, 447)).containsExactly("{\"state\":null,\"brightness\":144,\"transition\":0}");
        say("Living room L1", "{\"state\":\"OFF\",\"brightness\":144,\"color_temp\":447,\"color_mode\":\"color_temp\"}");
        assertThat(z.readySteps("Both", 144, 447)).as("held already").isEmpty();
        assertThat(z.firstSteps("Both", new Change(true, 144, 447, null, 0.5), b -> false)).as("and then nothing goes first").isEmpty();
        // A lit bulb would jump to the level: the room is left alone. So is one that has not said how it is.
        say("Living room L1", "{\"state\":\"ON\",\"brightness\":20}");
        assertThat(z.readySteps("Both", 144, 447)).isEmpty();
        assertThat(z.readySteps("Nowhere", 144, 447)).isEmpty();
    }

    /** A Hue bulb ends at 454 and says 447 there: asked for the night's 500 it holds all it can. */
    @Test
    void aBulbAtItsWarmestHoldsAnyWarmthBeyondIt() {
        say("bridge/devices", DEVICES);
        say("bridge/groups", BOTH);
        say("Kitchen 1", "{\"state\":\"OFF\",\"brightness\":25,\"color_temp\":447,\"color_mode\":\"color_temp\"}");
        say("Living room L1", "{\"state\":\"OFF\",\"brightness\":25,\"color_temp\":500,\"color_mode\":\"color_temp\"}");
        Change night = new Change(true, 25, 500, null, 0.5);
        assertThat(z.readySteps("Both", 25, 500)).isEmpty();
        assertThat(z.firstSteps("Both", night, b -> false)).isEmpty();
        assertThat(z.holdsShade("Both", night)).isTrue();
        // Within its range a bulb is taken at its word.
        assertThat(z.holdsShade("Kitchen 1", new Change(true, 25, 440, null, 0.5))).isFalse();
        say("Kitchen 1", "{\"state\":\"OFF\",\"brightness\":25,\"color_temp\":370,\"color_mode\":\"color_temp\"}");
        assertThat(z.holdsShade("Both", night)).isFalse();
    }

    @Test
    void theLevelIsLoweredFirstOnlyWhenABulbIsLeftAboveIt() {
        say("bridge/devices", DEVICES);
        say("bridge/groups", GROUPS);
        // A Hue bulb faded off sits at the lowest level already; a plain switch-on brings back the level it had.
        say("Living room L1", "{\"state\":\"OFF\",\"brightness\":1}");
        assertThat(z.firstSteps("Living room L1", new Change(true, 200, 300, null, 0.5), b -> false))
                .containsExactly(Map.entry("Living room L1", List.of("{\"color_temp\":300,\"transition\":0}")));
        assertThat(z.firstSteps("Living room L1", new Change(true, 200, null, null, 0.5), b -> false)).isEmpty();
        assertThat(z.firstSteps("Living room L1", new Change(true, null, null, null, 0.5), b -> false)).isEmpty();
        // An Innr bulb keeps its level while off, so it would come on at it and then move.
        say("Kitchen 1", "{\"state\":\"OFF\",\"brightness\":144}");
        assertThat(z.firstSteps("Kitchen 1", new Change(null, 90, null, null, 0.5), b -> false))
                .containsExactly(Map.entry("Kitchen 1", List.of("{\"state\":null,\"brightness\":1,\"transition\":0}")));
    }

    @Test
    void aBulbIsToldToTakeColourAndLevelWhileOffUntilItDoes() {
        say("bridge/devices", DEVICES);
        assertThat(z.executeIfOff("Kitchen 1")).as("not heard from yet").isNull();
        say("Kitchen 1", "{\"state\":\"OFF\",\"level_config\":{\"on_level\":\"previous\"}}");
        assertThat(z.executeIfOff("Kitchen 1"))
                .isEqualTo("{\"color_options\":{\"execute_if_off\":true},\"level_config\":{\"execute_if_off\":true}}");
        say("Kitchen 1", "{\"color_options\":{\"execute_if_off\":true}}");
        assertThat(z.executeIfOff("Kitchen 1")).isEqualTo("{\"level_config\":{\"execute_if_off\":true}}");
        say("Kitchen 1", "{\"level_config\":{\"on_level\":\"previous\",\"execute_if_off\":true}}");
        assertThat(z.executeIfOff("Kitchen 1")).isNull();
        // Each bulb is asked on its own.
        say("Living room L1", "{\"state\":\"OFF\"}");
        assertThat(z.executeIfOff("Living room L1")).isNotNull();
    }

    @Test
    void aBulbRefusingThatSettingIsNotCountedAsUnreachable() {
        String refused = "{\"level\":\"error\",\"message\":\"z2m: Publish 'set' 'level_config' to 'Kitchen 1' failed: "
                + "'Error: Write 0x0000000000a00005/1 genLevelCtrl failed (Unsupported attribute)'\"}";
        assertThat(Zigbee2Mqtt.failedBulb(refused.getBytes(StandardCharsets.UTF_8))).isNull();
        assertThat(Zigbee2Mqtt.failedBulb(MqttGatewayTest.FAILED_SET.getBytes(StandardCharsets.UTF_8))).isEqualTo("Kitchen 1");
    }
}
