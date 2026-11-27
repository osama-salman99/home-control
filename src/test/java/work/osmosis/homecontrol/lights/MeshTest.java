package work.osmosis.homecontrol.lights;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** A network map as Zigbee2MQTT gives it, for a made-up house of three rooms: eight bulbs, every figure invented. */
class MeshTest {

    static String exampleMap() {
        try (InputStream in = MeshTest.class.getResourceAsStream("/lights/networkmap.json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static Mesh mesh() {
        JsonNode reply = new ObjectMapper().readTree(exampleMap());
        return Mesh.read(reply.path("data").path("value"));
    }

    @Test
    void theBedroomHearsTheStickBadlyAndGetsThroughTheLivingRoom() {
        Mesh.Signal bedroom = mesh().signals(Set.of()).get("Bedroom 1");
        // Its own link to the stick reads 45 (one bar); through Living room 4 the weakest hop is 80.
        assertThat(bedroom.via()).isEqualTo("Living room 4");
        assertThat(bedroom.quality()).isEqualTo(80);
        assertThat(bedroom.bars()).isEqualTo(2);
    }

    @Test
    void withTheOtherRoomsCutAtTheWallTheBedroomIsLeftWithItsWeakDirectLink() {
        Set<String> cut = Set.of("Kitchen 1", "Kitchen 2",
                "Living room 1", "Living room 2", "Living room 3", "Living room 4");
        Map<String, Mesh.Signal> signals = mesh().signals(cut);
        assertThat(signals.get("Bedroom 1")).isEqualTo(new Mesh.Signal(1, 45, null));
        // The second bedroom bulb is heard even worse, so it leans on the first.
        assertThat(signals.get("Bedroom 2")).isEqualTo(new Mesh.Signal(1, 45, "Bedroom 1"));
        assertThat(signals).containsOnlyKeys("Bedroom 1", "Bedroom 2");
    }

    @Test
    void aBulbTheStickHearsWellIsDirectAndStrong() {
        assertThat(mesh().signals(Set.of()).get("Living room 2")).isEqualTo(new Mesh.Signal(4, 140, null));
    }

    @Test
    void aFarKitchenBulbGoesThroughItsNeighbour() {
        Mesh.Signal k2 = mesh().signals(Set.of()).get("Kitchen 2");
        // Straight to the stick it reads 50; its neighbour hears it at 180 and the stick at 100.
        assertThat(k2.via()).isEqualTo("Kitchen 1");
        assertThat(k2.bars()).isEqualTo(3);
    }

    @Test
    void everyBulbGetsASignal() {
        assertThat(mesh().signals(Set.of())).hasSize(8);
        assertThat(mesh().devices()).hasSize(8);
    }

    @Test
    void theHouseCarriesEachBulbsSignalAndNoneForOneCutAtTheWall() {
        Zigbee2Mqtt z = new Zigbee2Mqtt();
        z.accept("bridge/devices", Zigbee2MqttTest.DEVICES.getBytes(StandardCharsets.UTF_8));
        String map = """
                {"data":{"type":"raw","value":{"nodes":[
                  {"ieeeAddr":"0x0000000000a00002","friendlyName":"Coordinator","type":"Coordinator"},
                  {"ieeeAddr":"0x0000000000a00004","friendlyName":"Living room L1","type":"Router"},
                  {"ieeeAddr":"0x0000000000a00005","friendlyName":"Kitchen 1","type":"Router"}],
                 "links":[
                  {"source":{"ieeeAddr":"0x0000000000a00004"},"target":{"ieeeAddr":"0x0000000000a00002"},"lqi":134},
                  {"source":{"ieeeAddr":"0x0000000000a00002"},"target":{"ieeeAddr":"0x0000000000a00004"},"lqi":112},
                  {"source":{"ieeeAddr":"0x0000000000a00005"},"target":{"ieeeAddr":"0x0000000000a00002"},"lqi":40},
                  {"source":{"ieeeAddr":"0x0000000000a00002"},"target":{"ieeeAddr":"0x0000000000a00005"},"lqi":0},
                  {"source":{"ieeeAddr":"0x0000000000a00005"},"target":{"ieeeAddr":"0x0000000000a00004"},"lqi":150}]}},
                 "status":"ok"}
                """;
        assertThat(z.knowsTheMesh()).isFalse();
        assertThat(z.accept("bridge/response/networkmap", map.getBytes(StandardCharsets.UTF_8)))
                .isEqualTo(Zigbee2Mqtt.Heard.CHANGED);
        assertThat(z.knowsTheMesh()).isTrue();
        Light living = light(z, "Living room L1");
        Light kitchen = light(z, "Kitchen 1");
        assertThat(living.signal()).isEqualTo(3);
        assertThat(living.via()).isNull();
        // The bulb's zero for the stick means it did not measure it: the stick's 40 counts, but Living room is better.
        assertThat(kitchen.signal()).isEqualTo(3);
        assertThat(kitchen.via()).isEqualTo("Living room L1");

        z.accept("Living room L1/availability", "offline".getBytes(StandardCharsets.UTF_8));
        assertThat(light(z, "Living room L1").signal()).isNull();
        assertThat(light(z, "Kitchen 1").signal()).isEqualTo(1);
        assertThat(light(z, "Kitchen 1").via()).isNull();
    }

    @Test
    void aFailedOrUnfinishedMapChangesNothing() {
        Zigbee2Mqtt z = new Zigbee2Mqtt();
        z.accept("bridge/devices", Zigbee2MqttTest.DEVICES.getBytes(StandardCharsets.UTF_8));
        String failed = "{\"data\":{},\"status\":\"error\",\"error\":\"Timeout\"}";
        assertThat(z.accept("bridge/response/networkmap", failed.getBytes(StandardCharsets.UTF_8)))
                .isEqualTo(Zigbee2Mqtt.Heard.NOTHING);
        assertThat(z.knowsTheMesh()).isFalse();
        assertThat(light(z, "Kitchen 1").signal()).isNull();
    }

    private static Light light(Zigbee2Mqtt z, String name) {
        return z.house(Link.CONNECTED, Instant.EPOCH).lights().stream()
                .filter(l -> l.name().equals(name)).findFirst().orElseThrow();
    }
}
