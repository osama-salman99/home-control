package work.osmosis.homecontrol.lights;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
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
}
