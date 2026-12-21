package work.osmosis.homecontrol.lights;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.paho.client.mqttv3.IMqttToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.Test;
import work.osmosis.homecontrol.handover.Standby;

class MqttGatewayTest {

    /**
     * A connect that lands after the house was handed over is let go of. The client refuses a disconnect made from
     * its own callback thread (where connectComplete runs), so it has to happen elsewhere or the copy stays connected.
     */
    @Test
    void aConnectLandingAfterTheHandoverIsLetGoOf() throws Exception {
        Standby standby = mock(Standby.class);
        when(standby.active()).thenReturn(false);
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", standby);
        MqttAsyncClient client = mock(MqttAsyncClient.class);
        Thread callback = Thread.currentThread();
        AtomicBoolean letGo = new AtomicBoolean();
        when(client.isConnected()).thenReturn(true);
        when(client.disconnect(anyLong())).thenAnswer(i -> {
            if (Thread.currentThread() == callback) {
                throw new MqttException(MqttException.REASON_CODE_CLIENT_DISCONNECT_PROHIBITED);
            }
            letGo.set(true);
            return mock(IMqttToken.class);
        });
        Field f = MqttGateway.class.getDeclaredField("client");
        f.setAccessible(true);
        f.set(gw, client);

        gw.connectComplete(false, "tcp://127.0.0.1:1");

        verify(client, timeout(2000).times(1)).disconnect(anyLong());
        Thread.sleep(50);
        assertThat(letGo).as("disconnected from a thread the client allows").isTrue();
    }

    static final String FAILED_SET = "{\"level\":\"error\",\"message\":\"z2m: Publish 'set' 'color' to 'Kitchen 1' failed: "
            + "'Error: ZCL command 0x0000000000a00005/1 lightingColorCtrl.moveToColor failed (Timeout)'\"}";

    /**
     * A room could light up again by itself right after it was switched off: a bulb on a weak link
     * failed its messages, every order sent it meanwhile waited in Zigbee2MQTT, and they landed late, after the off.
     * Now nothing more goes to it until it answers; then only its newest order, which the room's off is part of.
     */
    @Test
    void aBulbThatCannotBeReachedGetsOnlyItsNewestOrderOnceItAnswers() throws Exception {
        Standby standby = mock(Standby.class);
        when(standby.active()).thenReturn(true);
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", standby);
        MqttAsyncClient client = mock(MqttAsyncClient.class);
        when(client.isConnected()).thenReturn(true);
        when(client.disconnect(anyLong())).thenReturn(mock(IMqttToken.class));
        List<String> sent = new ArrayList<>();
        when(client.publish(anyString(), any(byte[].class), anyInt(), anyBoolean())).thenAnswer(i -> {
            String topic = i.getArgument(0);
            String body = new String((byte[]) i.getArgument(1), StandardCharsets.UTF_8);
            if (topic.endsWith("/set") && !body.contains("execute_if_off")) {
                sent.add(topic + " " + body);
            }
            return null;
        });
        Field f = MqttGateway.class.getDeclaredField("client");
        f.setAccessible(true);
        f.set(gw, client);
        try {
            hear(gw, "bridge/devices", Zigbee2MqttTest.DEVICES);
            hear(gw, "bridge/groups", Zigbee2MqttTest.GROUPS);
            hear(gw, "Kitchen 1", "{\"state\":\"ON\",\"brightness\":200}");

            gw.send("Kitchen 1", new Change(null, null, null, "#ff0000", 0.5));
            assertThat(sent).hasSize(1);
            hear(gw, "bridge/logging", FAILED_SET);
            assertThat(gw.busy("Kitchen 1")).isTrue();

            // Taps while it cannot be reached: none of them is sent to it.
            gw.send("Kitchen 1", new Change(null, null, null, "#0000ff", 0.5));
            gw.send("Kitchen 1", new Change(null, 120, null, null, 0.5));
            assertThat(sent).hasSize(1);
            // The room is switched off: that goes to the room at once.
            gw.send("Kitchen", new Change(false, null, null, null, 0.5));
            assertThat(sent).hasSize(2).last().asString().startsWith("zigbee2mqtt/Kitchen/set").contains("OFF");
            // Zigbee2MQTT repeats the room's off as the bulb's state right away: that is not the bulb answering.
            hear(gw, "Kitchen 1", "{\"state\":\"OFF\"}");
            assertThat(sent).hasSize(2);
            assertThat(gw.busy("Kitchen 1")).isTrue();

            Thread.sleep(MqttGateway.ECHO_MS + 100);
            // An older order lands late and the bulb lights up: it answers, and gets the newest order, the off.
            hear(gw, "Kitchen 1", "{\"state\":\"ON\"}");
            assertThat(gw.busy("Kitchen 1")).isFalse();
            assertThat(sent).hasSize(3).last().asString().startsWith("zigbee2mqtt/Kitchen 1/set").contains("\"state\":\"OFF\"");
        } finally {
            gw.stop();
        }
    }

    static final String FAILED_GET = "{\"level\":\"error\",\"message\":\"z2m: Publish 'get' 'state' to 'Kitchen 1' failed: "
            + "'Error: ZCL command 0x0000000000a00005/1 genOnOff.read([\\\"onOff\\\"]) failed (Timeout)'\"}";

    /**
     * A bulb could light up by itself: it was off the network as its room was switched off, so it
     * missed the room's off without a word, and only the check after it failed. When it came back it was on, and
     * nothing told it off again. Now the order it missed goes to it once it answers.
     */
    @Test
    void aBulbThatMissedItsRoomsOrderGetsItWhenItAnswers() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        try {
            gw.send("Kitchen", new Change(false, null, null, null, 0.5));
            assertThat(sent).hasSize(1).last().asString().startsWith("zigbee2mqtt/Kitchen/set");
            // The check after the off cannot reach it.
            hear(gw, "bridge/logging", FAILED_GET);
            assertThat(gw.busy("Kitchen 1")).isTrue();
            Thread.sleep(MqttGateway.ECHO_MS + 100);
            // It comes back on the network, on.
            hear(gw, "Kitchen 1", "{\"state\":\"ON\"}");
            assertThat(sent).hasSize(2).last().asString().startsWith("zigbee2mqtt/Kitchen 1/set").contains("\"state\":\"OFF\"");
        } finally {
            gw.stop();
        }
    }

    /** Silent past the hold: the missed order goes then, and once more the moment the bulb is heard from. */
    @Test
    void aBulbSilentPastTheHoldGetsItsOrderAgainWhenHeardFrom() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        gw.holdMs = 200;
        try {
            gw.send("Kitchen", new Change(false, null, null, null, 0.5));
            hear(gw, "bridge/logging", FAILED_GET);
            Thread.sleep(600);
            assertThat(gw.busy("Kitchen 1")).isFalse();
            assertThat(sent).hasSize(2).last().asString().startsWith("zigbee2mqtt/Kitchen 1/set").contains("OFF");
            Thread.sleep(MqttGateway.ECHO_MS);
            hear(gw, "Kitchen 1", "{\"state\":\"ON\"}");
            assertThat(sent).hasSize(3).last().asString().startsWith("zigbee2mqtt/Kitchen 1/set").contains("OFF");
            // Only once.
            hear(gw, "Kitchen 1", "{\"state\":\"OFF\"}");
            assertThat(sent).hasSize(3);
        } finally {
            gw.stop();
        }
    }

    /** A newer order replaces what the bulb is owed: an old off never follows a later on. */
    @Test
    void aNewerOrderReplacesWhatTheBulbIsOwed() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        gw.holdMs = 200;
        try {
            gw.send("Kitchen", new Change(false, null, null, null, 0.5));
            hear(gw, "bridge/logging", FAILED_GET);
            Thread.sleep(600);
            gw.send("Kitchen", new Change(true, 200, null, null, 0.5));
            int n = sent.size();
            Thread.sleep(MqttGateway.ECHO_MS + 100);
            hear(gw, "Kitchen 1", "{\"state\":\"ON\"}");
            assertThat(sent).hasSize(n);
        } finally {
            gw.stop();
        }
    }

    static final String DARK = "{\"state\":\"OFF\",\"brightness\":144,"
            + "\"color_options\":{\"execute_if_off\":true},\"level_config\":{\"execute_if_off\":true}}";

    /**
     * A theme picked while the lights were off lit them in the old theme, then turned them to the new one. Now the
     * new colour and the lowest level go first, while the room is dark, and the switch-on only once Zigbee2MQTT says
     * it has sent them, so the room fades from dark straight into the new theme.
     */
    @Test
    void aThemePickedInTheDarkIsSetBeforeTheRoomSwitchesOn() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        try {
            hear(gw, "Kitchen 1", DARK);
            sent.clear();
            gw.send("Kitchen", new Change(true, 200, null, "#ff0000", 0.5));
            assertThat(sent).containsExactly(
                    "zigbee2mqtt/Kitchen/set {\"state\":null,\"brightness\":1,\"transition\":0}",
                    "zigbee2mqtt/Kitchen/set {\"color\":{\"x\":0.6987,\"y\":0.2995},\"transition\":0}");
            // Zigbee2MQTT says the room's state once per message it has sent.
            hear(gw, "Kitchen", "{\"state\":\"OFF\",\"brightness\":2}");
            assertThat(sent).hasSize(2);
            hear(gw, "Kitchen", "{\"color\":{\"x\":0.6987,\"y\":0.2995}}");
            // The colour is there already: the switch-on is one part, so it reaches the bulbs sooner.
            assertThat(sent).hasSize(3).last().asString()
                    .isEqualTo("zigbee2mqtt/Kitchen/set {\"state\":\"ON\",\"brightness\":200,\"transition\":0.5}");
        } finally {
            gw.stop();
        }
    }

    /** If Zigbee2MQTT never says, the switch-on goes anyway, a moment later. */
    @Test
    void theSwitchOnGoesAnywayIfZigbee2MqttStaysQuiet() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        try {
            hear(gw, "Kitchen 1", DARK);
            sent.clear();
            gw.send("Kitchen 1", new Change(true, 200, 300, null, 0.5));
            assertThat(sent).hasSize(2);
            Thread.sleep(MqttGateway.FIRST_STEPS_MS + 300);
            // Not heard sent, so the warmth goes along with it.
            assertThat(sent).hasSize(3).last().asString().contains("\"state\":\"ON\"").contains("color_temp");
        } finally {
            gw.stop();
        }
    }

    /** A slider dragged meanwhile joins the order waiting; switching off drops it. */
    @Test
    void ordersSentWhileTheFirstStepsAreOnTheirWayAddUp() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        try {
            hear(gw, "Kitchen 1", DARK);
            sent.clear();
            gw.send("Kitchen", new Change(true, 200, null, "#ff0000", 0.5));
            gw.send("Kitchen", new Change(null, 120, null, null, 0.5));
            // The colour is not sent again, and nothing is switched on yet.
            assertThat(sent).hasSize(2);
            hear(gw, "Kitchen", "{\"brightness\":2}");
            hear(gw, "Kitchen", "{\"color\":{\"x\":0.6987,\"y\":0.2995}}");
            assertThat(sent).hasSize(3).last().asString()
                    .isEqualTo("zigbee2mqtt/Kitchen/set {\"state\":\"ON\",\"brightness\":120,\"transition\":0.5}");

            hear(gw, "Kitchen 1", DARK);
            Thread.sleep(MqttGateway.SWITCHING_MS + 100);
            sent.clear();
            gw.send("Kitchen", new Change(true, 200, null, "#0000ff", 0.5));
            gw.send("Kitchen", new Change(false, null, null, null, 0.5));
            assertThat(sent).hasSize(3).last().asString().contains("\"state\":\"OFF\"");
            Thread.sleep(MqttGateway.FIRST_STEPS_MS + 300);
            assertThat(sent).hasSize(3);
        } finally {
            gw.stop();
        }
    }

    /**
     * Zigbee2MQTT sends one message after another: a whole home switched on from dark sent every bulb's first steps
     * together, and no switch-on could go before all of them, so nothing lit for almost two seconds. Only a few
     * orders send first steps at once; each next one goes as soon as one ahead of it has switched on.
     */
    @Test
    void onlyAFewOrdersSendTheirFirstStepsAtOnce() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        try {
            // A second Innr bulb, so three can be switched on.
            String bedroom = ",{\"ieee_address\":\"0x0000000000a00008\",\"type\":\"Router\",\"friendly_name\":\"Bedroom 1\","
                    + "\"disabled\":false,\"definition\":{\"model\":\"RB 287 C\",\"vendor\":\"Innr\",\"exposes\":[{\"type\":\"light\","
                    + "\"features\":[{\"name\":\"state\"},{\"name\":\"brightness\"},{\"name\":\"color_xy\"}]}]}}]";
            String devices = Zigbee2MqttTest.DEVICES.strip();
            hear(gw, "bridge/devices", devices.substring(0, devices.length() - 1) + bedroom);
            for (String b : List.of("Kitchen 1", "Living room L1", "Bedroom 1")) {
                hear(gw, b, DARK);
            }
            sent.clear();
            for (String b : List.of("Kitchen 1", "Living room L1", "Bedroom 1")) {
                gw.send(b, new Change(true, 200, null, "#ff0000", 0.5));
            }
            assertThat(sent).hasSize(4).noneMatch(m -> m.startsWith("zigbee2mqtt/Bedroom 1/"));
            hear(gw, "Kitchen 1", "{\"state\":\"OFF\",\"brightness\":2}");
            hear(gw, "Kitchen 1", "{\"color\":{\"x\":0.6987,\"y\":0.2995}}");
            assertThat(sent).hasSize(7);
            assertThat(sent.get(4)).isEqualTo("zigbee2mqtt/Kitchen 1/set {\"state\":\"ON\",\"brightness\":200,\"transition\":0.5}");
            assertThat(sent.subList(5, 7)).allMatch(m -> m.startsWith("zigbee2mqtt/Bedroom 1/set"));
            // One that cannot be heard from still lets the next go, once its wait is up.
            Thread.sleep(MqttGateway.FIRST_STEPS_MS + 300);
            assertThat(sent).hasSize(9).anyMatch(m -> m.startsWith("zigbee2mqtt/Living room L1/set {\"state\":\"ON\""));
        } finally {
            gw.stop();
        }
    }

    /** Each order's way to the lights is kept as a line to study later, by a thread of its own. */
    @Test
    void eachOrdersTimingsAreKept(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        java.nio.file.Path file = dir.resolve("timings.jsonl");
        LightTimings timings = new LightTimings(file);
        gw.setTimings(timings);
        try {
            hear(gw, "Kitchen 1", DARK);
            gw.send("Kitchen", new Change(true, 200, null, "#ff0000", 0.5));
            hear(gw, "Kitchen", "{\"state\":\"OFF\",\"brightness\":2}");
            hear(gw, "Kitchen", "{\"color\":{\"x\":0.6987,\"y\":0.2995}}");
            assertThat(sent).last().asString().contains("\"state\":\"ON\"");
            Thread.sleep(5);
            hear(gw, "Kitchen", "{\"state\":\"ON\",\"brightness\":200}");
            timings.stop();
            String line = java.nio.file.Files.readString(file);
            assertThat(line).startsWith("{\"at\":").contains("\"target\":\"Kitchen\"", "\"shade\":\"colour\"",
                    "\"firstSteps\":2", "\"firstStepsMs\":", "\"sentMs\":", "\"parts\":1", "\"heardMs\":",
                    "\"outcome\":\"heard\"").doesNotContain("firstStepsUnheard").hasLineCount(1);
        } finally {
            gw.stop();
        }
    }

    /** A bulb just switched on may still say off: a theme picked right after must not jump it while it fades up. */
    @Test
    void aBulbJustSwitchedOnGetsNoFirstSteps() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        try {
            hear(gw, "Kitchen 1", DARK);
            sent.clear();
            gw.send("Kitchen 1", new Change(true, null, null, null, 0.5));
            gw.send("Kitchen 1", new Change(true, 200, null, "#0000ff", 0.5));
            assertThat(sent).hasSize(2).noneMatch(m -> m.contains("\"transition\":0}"));
        } finally {
            gw.stop();
        }
    }

    /** Each bulb is told once per connection to take colour and level while off; a refusal holds none of its orders. */
    @Test
    void eachBulbIsToldOnceToTakeChangesWhileOff() throws Exception {
        List<String> sent = new ArrayList<>();
        List<String> settings = new ArrayList<>();
        // Wiring up hears Kitchen 1 say how it is, without the setting.
        MqttGateway gw = wired(sent, settings);
        try {
            hear(gw, "Kitchen 1", "{\"state\":\"OFF\"}");
            assertThat(settings).containsExactly("zigbee2mqtt/Kitchen 1/set "
                    + "{\"color_options\":{\"execute_if_off\":true},\"level_config\":{\"execute_if_off\":true}}");
            hear(gw, "bridge/logging", "{\"level\":\"error\",\"message\":\"z2m: Publish 'set' 'color_options' to 'Kitchen 1' "
                    + "failed: 'Error: Write failed (Unsupported attribute)'\"}");
            assertThat(gw.busy("Kitchen 1")).isFalse();
            // A new connection asks again, in case the bulb was reset meanwhile.
            gw.connectionLost(new RuntimeException("test"));
            hear(gw, "Kitchen 1", "{\"state\":\"OFF\"}");
            assertThat(settings).hasSize(2);
        } finally {
            gw.stop();
        }
    }

    private static MqttGateway wired(List<String> sent) throws Exception {
        return wired(sent, new ArrayList<>());
    }

    private static MqttGateway wired(List<String> sent, List<String> settings) throws Exception {
        Standby standby = mock(Standby.class);
        when(standby.active()).thenReturn(true);
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", standby);
        MqttAsyncClient client = mock(MqttAsyncClient.class);
        when(client.isConnected()).thenReturn(true);
        when(client.disconnect(anyLong())).thenReturn(mock(IMqttToken.class));
        when(client.publish(anyString(), any(byte[].class), anyInt(), anyBoolean())).thenAnswer(i -> {
            String topic = i.getArgument(0);
            String body = new String((byte[]) i.getArgument(1), StandardCharsets.UTF_8);
            if (topic.endsWith("/set")) {
                (body.contains("execute_if_off") ? settings : sent).add(topic + " " + body);
            }
            return null;
        });
        Field f = MqttGateway.class.getDeclaredField("client");
        f.setAccessible(true);
        f.set(gw, client);
        hear(gw, "bridge/devices", Zigbee2MqttTest.DEVICES);
        hear(gw, "bridge/groups", Zigbee2MqttTest.GROUPS);
        hear(gw, "Kitchen 1", "{\"state\":\"ON\",\"brightness\":200}");
        return gw;
    }

    @Test
    void ordersHeldForABulbAddUpAsItWouldHaveTakenThem() {
        Change c = MqttGateway.then(new Change(true, 200, null, "#ff0000", 0.5), new Change(null, 120, null, null, 0.5));
        assertThat(c).isEqualTo(new Change(true, 120, null, "#ff0000", 0.5));
        c = MqttGateway.then(c, new Change(null, null, 300, null, 0.5));
        assertThat(c).isEqualTo(new Change(true, 120, 300, null, 0.5));
        assertThat(MqttGateway.then(c, new Change(false, null, null, null, 0.5))).isEqualTo(new Change(false, null, null, null, 0.5));
        assertThat(MqttGateway.then(new Change(false, null, null, null, 0.5), new Change(null, 80, null, null, 0.5)))
                .isEqualTo(new Change(null, 80, null, null, 0.5));
    }

    private static void hear(MqttGateway gw, String topic, String payload) {
        gw.messageArrived("zigbee2mqtt/" + topic, new MqttMessage(payload.getBytes(StandardCharsets.UTF_8)));
    }
}
