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
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.paho.client.mqttv3.IMqttToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.Test;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.sensor.Reading;

class MqttGatewayTest {

    /**
     * A connect that lands after the house was handed over is let go of. The client refuses a disconnect made from
     * its own callback thread (where connectComplete runs), so it has to happen elsewhere or the copy stays connected.
     */
    @Test
    void aConnectLandingAfterTheHandoverIsLetGoOf() throws Exception {
        Standby standby = mock(Standby.class);
        when(standby.active()).thenReturn(false);
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", List.of(), 1, standby);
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

    /**
     * The further sensors are kept apart from the first: what they say reaches neither its reading nor its listeners,
     * which is what the lights rule goes by.
     */
    @Test
    void theFurtherSensorsNeverReachTheLightsRule() throws Exception {
        Standby standby = mock(Standby.class);
        when(standby.active()).thenReturn(true);
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/",
                List.of("sensor-2", "sensor-3/"), 1, standby);
        MqttAsyncClient client = mock(MqttAsyncClient.class);
        Field f = MqttGateway.class.getDeclaredField("client");
        f.setAccessible(true);
        f.set(gw, client);
        List<String> first = new ArrayList<>();
        List<Integer> further = new ArrayList<>();
        gw.watch(() -> first.add("heard"));
        gw.watchMore(further::add);

        gw.connectComplete(false, "tcp://127.0.0.1:1");
        org.mockito.ArgumentCaptor<String[]> topics = org.mockito.ArgumentCaptor.forClass(String[].class);
        verify(client).subscribe(topics.capture(), any(int[].class));
        assertThat(topics.getValue()).contains("sensor/status", "sensor-2/status", "sensor-3/sensor/+/state",
                "sensor-3/binary_sensor/+/state");

        arrive(gw, "sensor-2/status", "online");
        arrive(gw, "sensor-2/binary_sensor/ld2450_presence/state", "ON");
        assertThat(gw.more()).containsExactly(2, 3);
        assertThat(gw.more(2).tracker().presence()).isTrue();
        assertThat(gw.more(3)).isNull();
        assertThat(gw.sensor()).isNull();
        assertThat(first).isEmpty();
        assertThat(further).isNotEmpty().containsOnly(2);

        gw.connectionLost(new java.io.IOException("gone"));
        assertThat(gw.more(2).online()).isFalse();
    }

    /**
     * Every sensor is heard by both feeds at once. What the app reads and whoever listens for the lights get the one
     * that drives; the other is there to be read beside it and tells only its own listeners.
     */
    @Test
    void theFeedThatDrivesIsTheOneTheAppReadsAndTheOtherIsKeptBesideIt() throws Exception {
        Standby standby = mock(Standby.class);
        when(standby.active()).thenReturn(true);
        String whole = "{\"ms\":5000,\"p\":3,\"t\":[[-788,1620,-150,360],null,null]}";
        for (String drives : List.of("values", "readings")) {
            MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", List.of("sensor-2"), 1, drives, standby);
            List<String> first = new ArrayList<>();
            List<Integer> further = new ArrayList<>(), beside = new ArrayList<>();
            gw.watch(() -> first.add("heard"));
            gw.watchMore(further::add);
            gw.watchBeside(beside::add);
            assertThat(gw.twoFeeds()).isTrue();
            assertThat(gw.drives().word()).isEqualTo(drives);
            for (String sensor : List.of("sensor/", "sensor-2/")) {
                arrive(gw, sensor + "status", "online");
            }
            first.clear();
            further.clear();
            beside.clear();

            // A whole reading from each sensor: only the readings feed takes it.
            arrive(gw, "sensor/sensor/ld2450_frame/state", whole);
            arrive(gw, "sensor-2/sensor/ld2450_frame/state", whole);
            boolean readings = drives.equals("readings");
            assertThat(first).as(drives).hasSize(readings ? 1 : 0);
            assertThat(further).as(drives).hasSize(readings ? 1 : 0);
            assertThat(beside).as(drives).isEqualTo(readings ? List.of() : List.of(1, 2));
            assertThat(gw.sensor().tracker().targets()).as(drives).hasSize(readings ? 1 : 0);
            assertThat(gw.more(2).tracker().targets()).as(drives).hasSize(readings ? 1 : 0);
            assertThat(gw.beside(1).tracker().targets()).as(drives).hasSize(readings ? 0 : 1);
            assertThat(gw.beside(2).tracker().targets()).as(drives).hasSize(readings ? 0 : 1);

            // The same reading value by value: only the values feed takes it.
            first.clear();
            further.clear();
            beside.clear();
            arrive(gw, "sensor/sensor/ld2450_target-1_x/state", "-1500");
            arrive(gw, "sensor/sensor/ld2450_target-1_y/state", "2500");
            arrive(gw, "sensor-2/sensor/ld2450_target-1_x/state", "-1500");
            arrive(gw, "sensor-2/sensor/ld2450_target-1_y/state", "2500");
            assertThat(first).as(drives).hasSize(readings ? 0 : 2);
            assertThat(further).as(drives).isEqualTo(readings ? List.of() : List.of(2, 2));
            assertThat(beside).as(drives).isEqualTo(readings ? List.of(1, 1, 2, 2) : List.of());
            Reading values = readings ? gw.beside(1) : gw.sensor(), others = readings ? gw.sensor() : gw.beside(1);
            assertThat(values.tracker().targets()).extracting(Reading.Target::x).containsExactly(1.5);
            assertThat(others.tracker().targets()).extracting(Reading.Target::x).containsExactly(0.788);
            assertThat(gw.beside(7)).as("no such sensor").isNull();

            gw.connectionLost(new java.io.IOException("gone"));
            assertThat(gw.sensor().online()).isFalse();
            assertThat(gw.beside(1).online()).isFalse();
            assertThat(gw.beside(2).online()).isFalse();
        }
    }

    /** The hub's client drops its link when a message's handling throws: nothing about the other feed may cost the lights that. */
    @Test
    void aFaultInWhateverFollowsTheOtherFeedStaysThere() throws Exception {
        Standby standby = mock(Standby.class);
        when(standby.active()).thenReturn(true);
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", List.of("sensor-2"), 1, "values", standby);
        List<String> first = new ArrayList<>();
        List<Integer> beside = new ArrayList<>();
        gw.watchBeside(n -> {
            throw new IllegalStateException("broken");
        });
        gw.watchBeside(beside::add);
        gw.watch(() -> first.add("heard"));
        arrive(gw, "sensor/sensor/ld2450_frame/state", "{\"ms\":5000,\"p\":3,\"t\":[[-788,1620,-150,360],null,null]}");
        arrive(gw, "sensor/sensor/ld2450_target-1_x/state", "-1500");
        assertThat(beside).as("the next listener is still told").containsExactly(1);
        assertThat(first).as("and the feed the app goes by carries on").hasSize(1);
    }

    /** Nothing set: the app goes by each radar's whole reading; the values one by one only when the setting names them. */
    @Test
    void withNothingSetTheWholeReadingsDrive() throws Exception {
        String yml = new String(getClass().getResourceAsStream("/application.yml").readAllBytes(), StandardCharsets.UTF_8);
        assertThat(yml).contains("drives: ${HOME_SENSOR_DRIVES:readings}");
        var param = java.util.Arrays.stream(MqttGateway.class.getConstructors())
                .flatMap(c -> java.util.Arrays.stream(c.getParameters()))
                .map(q -> q.getAnnotation(org.springframework.beans.factory.annotation.Value.class))
                .filter(v -> v != null && v.value().contains("home.sensor.drives")).findFirst().orElseThrow();
        assertThat(param.value()).isEqualTo("${home.sensor.drives:readings}");
        assertThat(work.osmosis.homecontrol.sensor.Feed.named("")).isEqualTo(work.osmosis.homecontrol.sensor.Feed.READINGS);
        assertThat(work.osmosis.homecontrol.sensor.Feed.named("anything else")).isEqualTo(work.osmosis.homecontrol.sensor.Feed.READINGS);
        assertThat(work.osmosis.homecontrol.sensor.Feed.named(" Values ")).isEqualTo(work.osmosis.homecontrol.sensor.Feed.VALUES);
    }

    /**
     * A radar's whole reading is one message, so whoever listens is told once and finds all of it: never the new x
     * with the old y, as with the same values sent one by one.
     */
    @Test
    void aSensorsWholeReadingTellsItsListenersOnce() throws Exception {
        Standby standby = mock(Standby.class);
        when(standby.active()).thenReturn(true);
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/",
                List.of("sensor-2/"), 1, standby);
        arrive(gw, "sensor/status", "online");
        arrive(gw, "sensor-2/status", "online");
        List<List<work.osmosis.homecontrol.sensor.Reading.Target>> first = new ArrayList<>(), second = new ArrayList<>();
        gw.watch(() -> first.add(gw.sensor().tracker().targets()));
        gw.watchMore(n -> second.add(gw.more(n).tracker().targets()));

        arrive(gw, "sensor/sensor/ld2450_frame/state", "{\"ms\":1000,\"p\":3,\"t\":[[-788,1620,-150,360],[500,900,0,360],null]}");
        arrive(gw, "sensor-2/sensor/ld2450_frame/state", "{\"ms\":1000,\"p\":1,\"t\":[null,null,[300,2000,0,360]]}");
        arrive(gw, "sensor/sensor/ld2450_frame/state", "{\"ms\":1100,\"p\":3,\"t\":[[-700,1700,-150,360],[500,900,0,360],null]}");

        assertThat(first).hasSize(2);
        assertThat(first.get(0)).extracting(t -> t.x() + " " + t.y()).containsExactly("0.788 1.62", "-0.5 0.9");
        assertThat(first.get(1)).extracting(t -> t.x() + " " + t.y()).containsExactly("0.7 1.7", "-0.5 0.9");
        assertThat(second).hasSize(1);
        assertThat(second.get(0)).extracting(work.osmosis.homecontrol.sensor.Reading.Target::n).containsExactly(3);
    }

    /** Another sensor can hang in the living room: the rule then hears that one, and the first is one of the others. */
    @Test
    void theLivingRoomsSensorCanBeAnyOfThem() {
        Standby standby = mock(Standby.class);
        when(standby.active()).thenReturn(true);
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/",
                List.of("sensor-2", "sensor-3/"), 3, standby);
        List<String> followed = new ArrayList<>();
        List<Integer> others = new ArrayList<>();
        gw.watch(() -> followed.add("heard"));
        gw.watchMore(others::add);
        arrive(gw, "sensor/status", "online");
        assertThat(followed).isEmpty();
        assertThat(others).containsOnly(1);
        arrive(gw, "sensor-3/status", "online");
        assertThat(followed).isNotEmpty();
        assertThat(gw.sensor().online()).isTrue();
        assertThat(gw.number()).isEqualTo(3);
        assertThat(gw.more()).containsExactly(1, 2);
        assertThat(gw.more(1).online()).isTrue();

        MqttGateway wrong = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", List.of("sensor-2"), 3, standby);
        assertThat(wrong.number()).isEqualTo(1);
        assertThat(wrong.more()).containsExactly(2);
    }

    /** The State on {@code gw} with the watcher that makes the bulbs match it, as the app wires them; kept in {@code file} if given. */
    private static LightState watched(MqttGateway gw, java.nio.file.Path file) {
        LightState state = new LightState();
        state.keepIn(file);
        state.take();
        new LightWatcher(gw, state, System::currentTimeMillis);
        return state;
    }

    /** Decides {@code change} for the bulb or room {@code name}, as a rule or the page does. */
    private static void tell(MqttGateway gw, LightState state, String name, Change change) {
        House house = gw.house();
        state.change(Map.of(name, change), t -> house.room(t) != null ? house.room(t).lights() : List.of(t), System.currentTimeMillis());
    }

    private static void arrive(MqttGateway gw, String topic, String body) {
        gw.messageArrived(topic, new org.eclipse.paho.client.mqttv3.MqttMessage(body.getBytes(StandardCharsets.UTF_8)));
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
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", List.of(), 1, standby);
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
        LightState state = watched(gw, null);
        try {
            hear(gw, "bridge/devices", Zigbee2MqttTest.DEVICES);
            hear(gw, "bridge/groups", Zigbee2MqttTest.GROUPS);
            hear(gw, "Kitchen 1", "{\"state\":\"ON\",\"brightness\":200}");

            tell(gw, state, "Kitchen 1", new Change(null, null, null, "#ff0000", 0.5));
            assertThat(sent).hasSize(1);
            hear(gw, "bridge/logging", FAILED_SET);
            assertThat(gw.busy("Kitchen 1")).isTrue();

            // Taps while it cannot be reached: none of them is sent to it.
            tell(gw, state, "Kitchen 1", new Change(null, null, null, "#0000ff", 0.5));
            tell(gw, state, "Kitchen 1", new Change(null, 120, null, null, 0.5));
            assertThat(state.of("Kitchen 1")).as("what it should be is kept for when it answers")
                    .satisfies(w -> assertThat(w.owed()).isTrue()).satisfies(w -> assertThat(w.colour()).isEqualTo("#0000ff"))
                    .satisfies(w -> assertThat(w.brightness()).isEqualTo(120));
            assertThat(sent).hasSize(1);
            // The room is switched off: that goes to the room at once.
            tell(gw, state, "Kitchen", new Change(false, null, null, null, 0.5));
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
        LightState state = watched(gw, null);
        try {
            tell(gw, state, "Kitchen", new Change(false, null, null, null, 0.5));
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
        LightState state = watched(gw, null);
        gw.holdMs = 200;
        try {
            tell(gw, state, "Kitchen", new Change(false, null, null, null, 0.5));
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

    /**
     * A newer order replaces what the bulb is owed: an old off never follows a later on. Still not heard from when the
     * newer one went out, the bulb is owed that one now, and gets it when it answers.
     */
    @Test
    void aNewerOrderReplacesWhatTheBulbIsOwed() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        LightState state = watched(gw, null);
        gw.holdMs = 200;
        try {
            tell(gw, state, "Kitchen", new Change(false, null, null, null, 0.5));
            hear(gw, "bridge/logging", FAILED_GET);
            Thread.sleep(600);
            tell(gw, state, "Kitchen", new Change(true, 200, null, null, 0.5));
            int n = sent.size();
            Thread.sleep(MqttGateway.ECHO_MS + 100);
            hear(gw, "Kitchen 1", "{\"state\":\"ON\"}");
            assertThat(sent.subList(n, sent.size())).singleElement().asString().startsWith("zigbee2mqtt/Kitchen 1/set")
                    .contains("\"state\":\"ON\"").contains("200").doesNotContain("OFF");
            // Only once.
            hear(gw, "Kitchen 1", "{\"state\":\"ON\",\"brightness\":200}");
            assertThat(sent).hasSize(n + 1);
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
                    .isEqualTo("zigbee2mqtt/Kitchen/set {\"state\":\"ON\",\"brightness\":200,\"transition\":0.4}");
        } finally {
            gw.stop();
        }
    }

    /**
     * A room's bulbs are asked how they really are once its fade is over: Zigbee2MQTT shows a room's bulbs as told
     * whether they took the message or not, so a bulb left nearly dark would never be sent its order again.
     */
    @Test
    void aRoomsBulbsAreAskedHowTheyAreAfterTheFade() throws Exception {
        List<String> sent = new ArrayList<>();
        List<String> asked = new ArrayList<>();
        MqttGateway gw = wired(sent, new ArrayList<>(), asked);
        try {
            asked.clear();
            gw.send("Kitchen", new Change(true, 254, 156, null, 0.0));
            gw.send("Kitchen", new Change(null, 200, null, null, 0.0));
            assertThat(asked).isEmpty();
            Thread.sleep(MqttGateway.READ_BACK_MS + 400);
            // Once, for the newest order, and only for what it set (beside the usual check that the bulbs answer).
            asked.removeIf(a -> a.endsWith("/get {\"state\":\"\"}"));
            assertThat(asked).isNotEmpty().allMatch(a -> a.endsWith("/get {\"state\":\"\",\"brightness\":\"\"}"))
                    .anyMatch(a -> a.startsWith("zigbee2mqtt/Kitchen 1/get"));
            assertThat(asked.stream().distinct().count()).isEqualTo(asked.size());
        } finally {
            gw.stop();
        }
    }

    /** A dark room rises quickly and settles slowly: the second message slows the end down. A lit one only gets its new level. */
    @Test
    void aDarkRoomRisesQuicklyAndSettlesSlowly() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        try {
            hear(gw, "Kitchen 1", "{\"state\":\"OFF\",\"brightness\":200,\"color_mode\":\"color_temp\",\"color_temp\":300}");
            sent.clear();
            gw.send("Kitchen", new Change(true, 200, null, null, Lights.FADE));
            assertThat(sent).containsExactly("zigbee2mqtt/Kitchen/set {\"state\":\"ON\",\"brightness\":200,\"transition\":0.4}");
            Thread.sleep(Lights.RISES_MS + 200);
            assertThat(sent).hasSize(2).last().isEqualTo("zigbee2mqtt/Kitchen/set {\"state\":null,\"brightness\":200,\"transition\":0.5}");
            hear(gw, "Kitchen 1", "{\"state\":\"ON\",\"brightness\":200}");
            sent.clear();
            gw.send("Kitchen", new Change(null, 120, null, null, Lights.FADE));
            Thread.sleep(Lights.RISES_MS + 200);
            assertThat(sent).containsExactly("zigbee2mqtt/Kitchen/set {\"brightness\":120,\"transition\":0.5}");
        } finally {
            gw.stop();
        }
    }

    /**
     * A room left ready holds its warmth already. Sent again with the switch-on it goes out 200 ms later as a radio message of its own,
     * just when the end of the fade is slowed down, and the two reached the bulbs in any order.
     */
    @Test
    void aRoomThatHoldsItsWarmthComesOnWithTheSwitchOnAlone() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        try {
            hear(gw, "Kitchen 1", "{\"state\":\"OFF\",\"brightness\":25,\"color_mode\":\"color_temp\",\"color_temp\":500}");
            sent.clear();
            gw.send("Kitchen", new Change(true, 25, 500, null, Lights.FADE));
            Thread.sleep(Lights.RISES_MS + 200);
            assertThat(sent).containsExactly("zigbee2mqtt/Kitchen/set {\"state\":\"ON\",\"brightness\":25,\"transition\":0.4}",
                    "zigbee2mqtt/Kitchen/set {\"state\":null,\"brightness\":25,\"transition\":0.5}");
        } finally {
            gw.stop();
        }
    }

    /** Switched off, or sent another level, while it comes on: nothing of the older order follows. */
    @Test
    void aNewerOrderWhileARoomComesOnIsTheLastWord() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        try {
            hear(gw, "Kitchen 1", "{\"state\":\"OFF\",\"brightness\":200}");
            for (Change newer : List.of(new Change(false, null, null, null, Lights.FADE), new Change(null, 90, null, null, Lights.FADE))) {
                hear(gw, "Kitchen 1", "{\"state\":\"OFF\",\"brightness\":200}");
                Thread.sleep(MqttGateway.SWITCHING_MS + 100);
                sent.clear();
                gw.send("Kitchen", new Change(true, 200, null, null, Lights.FADE));
                gw.send("Kitchen 1", newer);
                Thread.sleep(Lights.RISES_MS + 200);
                assertThat(sent).hasSize(2).last().asString().startsWith("zigbee2mqtt/Kitchen 1/set");
            }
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
                    .isEqualTo("zigbee2mqtt/Kitchen/set {\"state\":\"ON\",\"brightness\":120,\"transition\":0.4}");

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

    /** Two more Innr bulbs beside the kitchen's and the living room's, all four dark. */
    private static void fourDark(MqttGateway gw) throws Exception {
        // Three turns, so four bulbs are enough to see one wait for its turn.
        gw.ahead = 3;
        StringBuilder more = new StringBuilder();
        for (int i = 1; i <= 2; i++) {
            more.append(",{\"ieee_address\":\"0x0000000000a0000").append(7 + i)
                    .append("\",\"type\":\"Router\",\"friendly_name\":\"Bedroom ").append(i)
                    .append("\",\"disabled\":false,\"definition\":{\"model\":\"RB 287 C\",\"vendor\":\"Innr\",")
                    .append("\"exposes\":[{\"type\":\"light\",\"features\":[{\"name\":\"state\"},")
                    .append("{\"name\":\"brightness\"},{\"name\":\"color_xy\"}]}]}}");
        }
        String devices = Zigbee2MqttTest.DEVICES.strip();
        hear(gw, "bridge/devices", devices.substring(0, devices.length() - 1) + more + "]");
        for (String b : FOUR) {
            hear(gw, b, DARK);
        }
    }

    static final List<String> FOUR = List.of("Kitchen 1", "Living room L1", "Bedroom 1", "Bedroom 2");

    /**
     * A whole home switched on from dark sent every bulb's first steps together, and no switch-on could go before all
     * of them, so nothing lit for almost two seconds. Only a few orders send first steps at once; each next one goes
     * as soon as one ahead of it has switched on, and is not sent again by the app's own check meanwhile.
     */
    @Test
    void onlyAFewOrdersSendTheirFirstStepsAtOnce() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        try {
            fourDark(gw);
            sent.clear();
            for (String b : FOUR) {
                gw.send(b, new Change(true, 200, null, "#ff0000", 0.5));
            }
            assertThat(sent).hasSize(6).noneMatch(m -> m.startsWith("zigbee2mqtt/Bedroom 2/"));
            assertThat(gw.busy("Bedroom 2")).isTrue();
            hear(gw, "Kitchen 1", "{\"state\":\"OFF\",\"brightness\":2}");
            hear(gw, "Kitchen 1", "{\"color\":{\"x\":0.6987,\"y\":0.2995}}");
            assertThat(sent).hasSize(9);
            assertThat(sent.get(6)).isEqualTo("zigbee2mqtt/Kitchen 1/set {\"state\":\"ON\",\"brightness\":200,\"transition\":0.5}");
            assertThat(sent.subList(7, 9)).allMatch(m -> m.startsWith("zigbee2mqtt/Bedroom 2/set"));
            assertThat(gw.busy("Kitchen 1")).isFalse();
            // One never heard from still switches on, once its wait is up.
            Thread.sleep(MqttGateway.FIRST_STEPS_MS + 300);
            assertThat(sent).anyMatch(m -> m.startsWith("zigbee2mqtt/Living room L1/set {\"state\":\"ON\""));
        } finally {
            gw.stop();
        }
    }

    /**
     * Kitchen bulbs that lost their first steps on the way kept their turn for the whole wait, so the bulbs behind
     * them stayed dark for seconds. Now a turn ends after a moment even unconfirmed, and the next order starts.
     */
    @Test
    void aBulbThatLostItsFirstStepsDoesNotKeepTheOthersDark() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        try {
            fourDark(gw);
            sent.clear();
            long start = System.currentTimeMillis();
            for (String b : FOUR) {
                gw.send(b, new Change(true, 200, null, "#ff0000", 0.5));
            }
            assertThat(sent).hasSize(6);
            // Nothing is ever confirmed: the fourth bulb still starts once a turn is up, before any wait is.
            while (sent.size() < 8 && System.currentTimeMillis() - start < MqttGateway.FIRST_STEPS_MS) {
                Thread.sleep(10);
            }
            List<String> now = List.copyOf(sent);
            assertThat(now).hasSizeGreaterThanOrEqualTo(8);
            assertThat(now.subList(6, 8)).allMatch(m -> m.startsWith("zigbee2mqtt/Bedroom 2/set"));
            assertThat(now).noneMatch(m -> m.contains("\"state\":\"ON\""));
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
        return wired(sent, settings, new ArrayList<>());
    }

    private static MqttGateway wired(List<String> sent, List<String> settings, List<String> asked) throws Exception {
        Standby standby = mock(Standby.class);
        when(standby.active()).thenReturn(true);
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", List.of(), 1, standby);
        MqttAsyncClient client = mock(MqttAsyncClient.class);
        when(client.isConnected()).thenReturn(true);
        when(client.disconnect(anyLong())).thenReturn(mock(IMqttToken.class));
        when(client.publish(anyString(), any(byte[].class), anyInt(), anyBoolean())).thenAnswer(i -> {
            String topic = i.getArgument(0);
            String body = new String((byte[]) i.getArgument(1), StandardCharsets.UTF_8);
            if (topic.endsWith("/set")) {
                (body.contains("execute_if_off") ? settings : sent).add(topic + " " + body);
            } else if (topic.endsWith("/get")) {
                asked.add(topic + " " + body);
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

    /** A copy of the app's gateway and State, the State wired to the gateway's watcher. */
    private record Copy(MqttGateway gw, LightState state) {

        void tell(String name, Change change) {
            MqttGatewayTest.tell(gw, state, name, change);
        }

        /** Hands the house over, as a release does: the link first, then what keeps the State. */
        void release() {
            gw.release();
            state.release();
        }
    }

    /** A copy of the app on the files in {@code dir}, that has just taken the house and heard which bulbs there are. */
    private static Copy copy(java.nio.file.Path dir, List<String> sent) throws Exception {
        MqttGateway gw = onFiles(dir, sent);
        // The State is taken before the link, as the app does it; the bulbs were heard of since.
        return new Copy(gw, watched(gw, dir.resolve("state.json")));
    }

    private static MqttGateway onFiles(java.nio.file.Path dir, List<String> sent) throws Exception {
        Standby standby = mock(Standby.class);
        when(standby.active()).thenReturn(true);
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", List.of(), 1, standby);
        gw.setMapFile(dir.resolve("map.json").toString());
        MqttAsyncClient client = mock(MqttAsyncClient.class);
        when(client.isConnected()).thenReturn(true);
        when(client.disconnect(anyLong())).thenReturn(mock(IMqttToken.class));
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
        gw.take();
        hear(gw, "bridge/devices", Zigbee2MqttTest.DEVICES);
        hear(gw, "bridge/groups", Zigbee2MqttTest.GROUPS);
        return gw;
    }

    /**
     * Switched off while one bulb was silent: that bulb is switched off when it answers, by whichever copy hears it.
     * What it should be is on the disk the moment it is decided, so a copy that crashes right then loses nothing either.
     */
    @Test
    void anOrderABulbMissedReachesItAfterARestart(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        for (boolean crash : new boolean[] {false, true}) {
            List<String> sent = new ArrayList<>(), next = new ArrayList<>(), third = new ArrayList<>();
            Copy a = copy(dir, sent);
            hear(a.gw(), "Kitchen 1", "{\"state\":\"ON\",\"brightness\":200}");
            a.tell("Kitchen", new Change(false, null, null, null, 0.5));
            hear(a.gw(), "bridge/logging", FAILED_GET);
            if (!crash) {
                a.release();
            }
            a.gw().stop();

            Copy b = copy(dir, next);
            assertThat(next).isEmpty();
            hear(b.gw(), "Kitchen 1", "{\"state\":\"ON\",\"brightness\":200}");
            assertThat(next).as("crash %s", crash).singleElement().asString().startsWith("zigbee2mqtt/Kitchen 1/set").contains("OFF");
            b.release();
            b.gw().stop();

            // It took it: the copy after that sends nothing.
            Copy c = copy(dir, third);
            hear(c.gw(), "Kitchen 1", "{\"state\":\"OFF\"}");
            assertThat(third).isEmpty();
            c.gw().stop();
        }
    }

    /**
     * The app stops between deciding and sending (a crash, the power): the copy that starts next reads what the room
     * should be and sends it, once it has heard the bulbs still show something else.
     */
    @Test
    void anOrderDecidedButNeverSentGoesOutFromTheNextCopy(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        LightState decided = new LightState();
        decided.keepIn(dir.resolve("state.json"));
        long now = System.currentTimeMillis();
        // Decided, and on the disk; nothing listens that would send it.
        decided.change(Map.of("Kitchen", new Change(false, null, null, null, 0.5)), t -> List.of("Kitchen 1", "Kitchen 2"), now);

        List<String> sent = new ArrayList<>();
        MqttGateway gw = onFiles(dir, sent);
        LightState state = new LightState();
        state.keepIn(dir.resolve("state.json"));
        state.take();
        LightWatcher watcher = new LightWatcher(gw, state, System::currentTimeMillis);
        hear(gw, "bridge/state", "{\"state\":\"online\"}");
        hear(gw, "Kitchen 1", "{\"state\":\"ON\",\"brightness\":200}");
        hear(gw, "Kitchen 2", "{\"state\":\"OFF\"}");
        assertThat(watcher.settle(now + 600)).as("too soon to tell").isEmpty();
        assertThat(watcher.settle(now + 1600)).containsExactly("Kitchen 1");
        assertThat(sent).singleElement().asString().startsWith("zigbee2mqtt/Kitchen 1/set").contains("OFF");
        gw.stop();
    }

    /** Never a light that switches by itself: what is older than a minute goes only to a bulb silent ever since. */
    @Test
    void anOldOrderLeftByAStoppedAppGoesOnlyToABulbThatWasSilentAllAlong(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        java.nio.file.Path file = dir.resolve("state.json");
        String left = "{\"bulbs\":{\"Kitchen 1\":{\"on\":false,\"at\":%1$d,\"tried\":%1$d,\"tries\":0,\"owed\":true,\"left\":false}}}";
        long tenMinutes = System.currentTimeMillis() - 600_000, fiveHours = System.currentTimeMillis() - 5 * 3_600_000L;
        String on = "{\"state\":\"ON\",\"brightness\":200}";

        java.nio.file.Files.writeString(file, left.formatted(tenMinutes));
        List<String> sent = new ArrayList<>();
        Copy heard = copy(dir, sent);
        hear(heard.gw(), "Kitchen 1", on);
        assertThat(sent).as("it answers: someone may have set it since").isEmpty();
        heard.gw().stop();

        java.nio.file.Files.writeString(file, left.formatted(tenMinutes));
        Copy newer = copy(dir, sent);
        hear(newer.gw(), "Kitchen 1/availability", "{\"state\":\"offline\"}");
        newer.tell("Kitchen 1", new Change(null, 90, null, null, 0.5));
        int n = sent.size();
        hear(newer.gw(), "Kitchen 1/availability", "{\"state\":\"online\"}");
        hear(newer.gw(), "Kitchen 1", on);
        assertThat(sent).as("something newer was asked").hasSize(n).noneMatch(m -> m.contains("OFF"));
        newer.gw().stop();

        sent.clear();
        java.nio.file.Files.writeString(file, left.formatted(fiveHours));
        Copy late = copy(dir, sent);
        hear(late.gw(), "Kitchen 1/availability", "{\"state\":\"offline\"}");
        hear(late.gw(), "Kitchen 1", on);
        assertThat(sent).as("hours ago").isEmpty();
        late.gw().stop();

        java.nio.file.Files.writeString(file, left.formatted(tenMinutes));
        Copy silent = copy(dir, sent);
        hear(silent.gw(), "Kitchen 1/availability", "{\"state\":\"offline\"}");
        hear(silent.gw(), "Kitchen 1/availability", "{\"state\":\"online\"}");
        hear(silent.gw(), "Kitchen 1", on);
        assertThat(sent).singleElement().asString().startsWith("zigbee2mqtt/Kitchen 1/set").contains("OFF");
        silent.gw().stop();
    }

    /**
     * The connection to the house drops while a bulb is owed its order. It used to be forgotten there; now it still
     * goes when the bulb is heard from again, by the same rule as after a restart.
     */
    @Test
    void anOrderOwedOutlastsADroppedConnection() throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = wired(sent);
        LightState state = watched(gw, null);
        try {
            tell(gw, state, "Kitchen", new Change(false, null, null, null, 0.5));
            hear(gw, "bridge/logging", FAILED_GET);
            gw.connectionLost(new RuntimeException("the tunnel dropped"));
            assertThat(state.of("Kitchen 1")).satisfies(w -> assertThat(w.owed() && w.left()).isTrue());
            hear(gw, "bridge/devices", Zigbee2MqttTest.DEVICES);
            hear(gw, "bridge/groups", Zigbee2MqttTest.GROUPS);
            // What the hub kept of the bulb from before says nothing of now.
            MqttMessage kept = new MqttMessage("{\"state\":\"OFF\"}".getBytes(StandardCharsets.UTF_8));
            kept.setRetained(true);
            gw.messageArrived("zigbee2mqtt/Kitchen 1", kept);
            assertThat(sent).hasSize(1);
            hear(gw, "Kitchen 1", "{\"state\":\"ON\"}");
            assertThat(sent).hasSize(2).last().asString().startsWith("zigbee2mqtt/Kitchen 1/set").contains("OFF");
        } finally {
            gw.stop();
        }
    }

    /** A theme's switch-on waits up to half a second for its colours: a release just then left the room dark. */
    @Test
    void aSwitchOnStillWaitingGoesBeforeTheHouseIsHandedOver(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        List<String> sent = new ArrayList<>();
        MqttGateway gw = onFiles(dir, sent);
        hear(gw, "Kitchen 1", DARK);
        gw.send("Kitchen 1", new Change(true, 200, null, "#ff0000", 0.5));
        assertThat(sent).isNotEmpty().noneMatch(m -> m.contains("\"ON\""));
        gw.release();
        assertThat(sent).last().asString().contains("\"ON\"");
        gw.stop();
    }

    @Test
    void theLightsSignalIsThereRightAfterARestart(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        MqttGateway gw = onFiles(dir, new ArrayList<>());
        hear(gw, "bridge/response/networkmap", MeshTest.exampleMap());
        Integer signal = gw.house().light("Kitchen 1").signal();
        assertThat(signal).isNotNull();
        for (int i = 0; i < 50 && !java.nio.file.Files.exists(dir.resolve("map.json")); i++) {
            Thread.sleep(20);
        }
        gw.stop();

        MqttGateway next = onFiles(dir, new ArrayList<>());
        assertThat(next.house().light("Kitchen 1").signal()).isEqualTo(signal);
        next.stop();

        // A map from before the last time it would have been read again is not shown as today's.
        java.nio.file.Files.setLastModifiedTime(dir.resolve("map.json"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 7 * 3_600_000L));
        MqttGateway later = onFiles(dir, new ArrayList<>());
        assertThat(later.house().light("Kitchen 1").signal()).isNull();
        later.stop();
    }

    /**
     * Whatever a device sends, the line to the hub stays up: an error thrown out of here makes the hub's client close
     * the connection, and a message the hub stores would close it again on every reconnect.
     */
    @Test
    void aMessageThatCannotBeReadNeverThrows() {
        Standby standby = mock(Standby.class);
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", List.of("sensor-2"), 1, standby);
        String huge = "9".repeat(330);
        for (String sensor : List.of("sensor/", "sensor-2/")) {
            arrive(gw, sensor + "sensor/ld2450_frame/state", "{\"ms\":1000,\"p\":99999999999,\"t\":[null,null,null]}");
            arrive(gw, sensor + "sensor/ld2450_frame/state", "{\"ms\":99999999999999999999,\"p\":0,\"t\":[null,null,null]}");
            arrive(gw, sensor + "sensor/ld2450_frame/state", "{\"ms\":1000,\"p\":0,\"t\":[[" + huge + ",1,1,1],null,null]}");
        }
        // The same from a bulb, a machine, the speaker and the backup network.
        arrive(gw, "zigbee2mqtt/Kitchen 1", "{\"state\":\"ON\",\"brightness\":99999999999,\"color_temp\":" + huge
                + ",\"color\":{\"x\":" + huge + ",\"y\":" + huge + "}}");
        arrive(gw, "laundry/washer/state", "{\"available\":true,\"state\":\"running\",\"minutesLeft\":99999999999}");
        arrive(gw, MqttGateway.SPEAKER_STATE, "{\"available\":true,\"volume\":" + huge + "}");
        arrive(gw, MqttGateway.BACKUP_STATE, "{\"on\":true,\"until\":" + huge + ",\"joined\":99999999999999999999}");
        // And one that throws for a reason nobody thought of yet: a listener that fails.
        gw.watch(() -> {
            throw new IllegalStateException("a listener failed");
        });
        arrive(gw, "sensor/binary_sensor/ld2450_presence/state", "ON");
        gw.stop();
    }
}
