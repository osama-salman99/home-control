package work.osmosis.homecontrol.lights;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.eclipse.paho.client.mqttv3.IMqttActionListener;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.IMqttToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.backup.BackupGateway;
import work.osmosis.homecontrol.backup.BackupWifi;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.sensor.LivingSensor;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.SensorGateway;
import work.osmosis.homecontrol.laundry.LaundryGateway;
import work.osmosis.homecontrol.laundry.Machine;
import work.osmosis.homecontrol.speaker.Speaker;
import work.osmosis.homecontrol.speaker.SpeakerGateway;

/**
 * The real house: Zigbee2MQTT on the Pi, through the Pi's message hub, reached over the tunnel.
 *
 * <p>It reads the bulbs, the rooms and their states, and publishes only to {@code <base>/<name>/set} and
 * {@code <base>/<name>/get} for names Zigbee2MQTT itself reported, plus, every few hours, a request for the
 * network map (which only reads how well the bulbs hear each other). The hub's own access list on the Pi holds it
 * to the same, so even a broken app could not do more than switch lights.
 *
 * <p>The same connection carries the speaker: the Pi's speaker bridge reports to {@code speaker/state} and
 * takes commands on {@code speaker/set}. It also listens to the radar sensor's readings under
 * the sensor's prefix ({@code home.mqtt.sensor-topic}); the hub lets it read those and nothing else of the sensor, and it sends the sensor nothing.
 */
@Component
@ConditionalOnProperty(name = "home.gateway", havingValue = "mqtt", matchIfMissing = true)
public class MqttGateway implements LightGateway, SpeakerGateway, SensorGateway, LaundryGateway, BackupGateway, MqttCallbackExtended, Handover {

    private static final Logger log = LoggerFactory.getLogger(MqttGateway.class);
    /** How often to try again while the Pi cannot be reached. */
    static final long RETRY_SECONDS = 15;
    static final String SPEAKER_STATE = "speaker/state";
    static final String SPEAKER_SET = "speaker/set";
    static final String BACKUP_STATE = "backup-wifi/state";
    static final String BACKUP_SET = "backup-wifi/set";
    /** The Pi's laundry bridge reports each machine on {@code laundry/<id>/state} and takes commands on {@code laundry/<id>/set}. */
    static final String LAUNDRY = "laundry/";
    /** The radar sensor's topic prefix, ending in a slash. */
    private final String SENSOR;
    static final List<String> MACHINES = List.of("washer", "dryer");
    /** How often to read the network map again: which bulb hears which barely changes, and each read keeps the bulbs busy. */
    static final long MAP_HOURS = 6;
    /** How long after connecting to read it the first time, once the bulbs have said how they are. */
    static final long FIRST_MAP_SECONDS = 90;

    /**
     * How long after the last change to a bulb or room its bulbs are asked whether they answer: a slider sends many
     * changes in a row, and one check after the last is enough.
     */
    static final long CHECK_AFTER_MS = 1500;
    /** Between one bulb's question and the next, so a whole home's worth does not crowd the mesh at once. */
    static final long CHECK_GAP_MS = 150;
    /** How long Zigbee2MQTT may take to say a bulb did not answer: it gives up on a bulb after 10 s. */
    static final long CHECK_WAIT_MS = 15_000;
    /** How often a bulb that did not answer is asked again, until it does or Zigbee2MQTT calls it offline itself. */
    static final long RECHECK_MS = 30_000;
    /** How many times it is asked again: by then Zigbee2MQTT's own pings have long reached it. */
    static final int RECHECKS = 10;

    /**
     * A bulb Zigbee2MQTT could not get a message to is sent nothing more until it is heard from again, or this long has
     * passed. Each message to it waited its turn in Zigbee2MQTT for up to 10 s, so the orders sent meanwhile (taps, the
     * check that it answers, the app's own repeats) piled up and landed half a minute late, after newer ones: a room
     * just switched off could light up again on its own. Its newest order is kept instead and sent once it answers.
     */
    static final long HOLD_MS = 30_000;
    /**
     * How recent a bulb's last order must be to count as missed when it then cannot be reached. A room's order goes out
     * as one broadcast that a bulb off the network misses without a word; only the check after it fails. A bulb that
     * drops off the network for a while as its room is switched off would otherwise come back on and stay on. Now
     * that order is resent once it answers.
     */
    static final long MISSED_MS = 60_000;
    /** Zigbee2MQTT repeats a room's order at once as each member's state: that is not the bulb answering. */
    static final long ECHO_MS = 1500;

    private final String url;
    private final String username;
    private final String password;
    private final String base;
    private final Standby standby;
    private final Zigbee2Mqtt model = new Zigbee2Mqtt();
    /** The check waiting to start for each bulb or room just changed. */
    private final Map<String, ScheduledFuture<?>> checks = new ConcurrentHashMap<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    /** Guards the maps below. */
    private final Object orders = new Object();
    /** Bulbs a message could not reach, and when Zigbee2MQTT said so. */
    private final Map<String, Long> failing = new HashMap<>();
    /** The newest order for each of those, sent when it answers. */
    private final Map<String, Change> held = new HashMap<>();
    /** When each room was last sent an order, to tell its members' echo from their answer. */
    private final Map<String, Long> roomSent = new HashMap<>();
    /** The last order each bulb was sent, alone or with its room, and when. */
    private final Map<String, Order> last = new HashMap<>();
    /** Orders sent to a bulb that was still silent: sent again the next time it is heard from. */
    private final Map<String, Change> owed = new HashMap<>();
    /**
     * Orders the copy before had not got to a bulb, by bulb, until that bulb is heard from. One no older than
     * {@link #MISSED_MS} then goes. An older one, up to {@link #LEFT_MS}, goes only to a bulb that has been silent all
     * along ({@link #silent}): any other was heard while no copy listened, and may have been set since by someone.
     */
    private final Map<String, Order> left = new HashMap<>();
    /** Of those, the bulbs Zigbee2MQTT called offline, or could not reach, on this connection. */
    private final Set<String> silent = new HashSet<>();
    static final long LEFT_MS = Held.KEEP.toMillis();
    /** How soon after an order the orders are on the disk, for an app that crashes. */
    static final long KEEP_AFTER_MS = 1000;
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Where the orders above are kept, and the last network map; nowhere unless given. */
    private volatile Path ordersFile, mapFile;
    /** This copy has the house, so the orders' file is its to write; and whether a write is on its way. */
    private boolean mine, keeping;
    /** When the network map was last read, and last asked for. */
    private volatile long mapAt, mapAsked;
    /** How long orders are held for a bulb that cannot be reached (a field so a test can shorten it). */
    long holdMs = HOLD_MS;
    /** Orders whose first steps (see {@link Zigbee2Mqtt#firstSteps}) are on their way, by the name they go to. */
    private final Map<String, Waiting> waiting = new LinkedHashMap<>();
    /** Rooms coming on, by name: the message that slows the end of it down, still to go (see {@link Lights#RISE}). */
    private final Map<String, ScheduledFuture<?>> settling = new HashMap<>();
    /** Bulbs just sent a switch-on, and when: Zigbee2MQTT shows them on only once it has sent it. */
    private final Map<String, Long> switching = new HashMap<>();
    /** Bulbs told on this connection to take colour and level while off. */
    private final Set<String> toldIfOff = ConcurrentHashMap.newKeySet();
    /**
     * The longest an order waits for its first steps. Zigbee2MQTT says it sent them about 200 ms after a bulb's
     * (Hue) to 300-480 ms (Innr in the kitchen); one it never confirms was mostly lost on the way, so past this the
     * order goes anyway, and a bulb that missed them only fades through its old colour as before.
     */
    static final long FIRST_STEPS_MS = 500;
    /**
     * How long an order's first steps hold one of the {@link #AHEAD} turns. One not confirmed by then still waits
     * for them (up to {@link #FIRST_STEPS_MS}), but lets the next order start: a bulb that lost its message no
     * longer keeps every other bulb dark behind it.
     */
    static final long TURN_MS = 350;
    /** How long a bulb sent a switch-on counts as on even if Zigbee2MQTT does not show it yet. */
    static final long SWITCHING_MS = 2000;
    /**
     * How many orders may have first steps on their way at once; the rest wait their turn. A whole home's first
     * steps sent together (two per bulb) kept every switch-on behind all of them: nothing lit for almost two
     * seconds. A few at a time, the first bulbs light at once and the others follow; two at a time made the kitchen's
     * five bulbs, each needing three messages on a slow part of the mesh, light one after another. Timed in the
     * house (a colour scene from dark, nine bulbs, three tries each), the last bulb lit after about 1.12 s at two,
     * 0.90 s at three, 0.89 s at four, 0.82 s at six and 0.90 s with no limit: six was the fastest.
     */
    static final int AHEAD = 6;
    /** {@link #AHEAD}, unless a measurement tries another (see {@link TurnMeasure}). */
    volatile int ahead = AHEAD;

    /** An order held back until Zigbee2MQTT has sent its first steps: how many it still has to send, per name. */
    private static final class Waiting {
        Change change;
        final Map<String, List<String>> sent = new HashMap<>();
        final Map<String, Integer> left = new HashMap<>();
        long deadline;
        ScheduledFuture<?> fallback;
        /** Nothing sent yet: waiting for its turn (see {@link #AHEAD}). */
        boolean queued;
        /** Its colour or warmth goes ahead to the whole of its name, so the switch-on need not carry it again. */
        boolean shadeAhead;
        /** Its turn ended (see {@link #TURN_MS}) before its first steps were all confirmed: it no longer holds one. */
        boolean late;
        long turnEnds;
        ScheduledFuture<?> turn;
    }

    record Order(Change change, long at) {
    }

    /** The orders' file: what each bulb was sent last, within {@link #MISSED_MS}, and what has not reached it. */
    record Kept(Map<String, Order> last, Map<String, Order> left) {
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFiles(@Value("${home.lights.orders-file:}") String orders, @Value("${home.lights.network-map-file:}") String map) {
        this.ordersFile = orders.isBlank() ? null : Path.of(orders);
        this.mapFile = map.isBlank() ? null : Path.of(map);
    }

    /** Goes on with the orders the copy before left, and with the last network map while it is no older than a new one would be. */
    private void pickUp() {
        synchronized (orders) {
            mine = true;
            left.clear();
            silent.clear();
            Path file = ordersFile;
            if (file != null && Files.exists(file)) {
                try {
                    Kept k = JSON.readValue(Files.readString(file, StandardCharsets.UTF_8), Kept.class);
                    long now = System.currentTimeMillis();
                    k.last().forEach((b, o) -> {
                        if (now - o.at() <= MISSED_MS) {
                            last.put(b, o);
                        }
                    });
                    k.left().forEach((b, o) -> {
                        if (now - o.at() <= LEFT_MS) {
                            left.put(b, o);
                        }
                    });
                } catch (IOException | RuntimeException e) {
                    log.warn("Could not read the orders bulbs still have to take in {}: {}", file, e.getMessage());
                }
            }
        }
        Path map = mapFile;
        if (map != null && !model.knowsTheMesh() && Files.exists(map)) {
            try {
                long at = Files.getLastModifiedTime(map).toMillis();
                if (System.currentTimeMillis() - at < TimeUnit.HOURS.toMillis(MAP_HOURS)) {
                    model.accept(Zigbee2Mqtt.NETWORK_MAP_REPLY, Files.readAllBytes(map));
                    mapAt = at;
                }
            } catch (IOException | RuntimeException e) {
                log.warn("Could not read the network map in {}: {}", map, e.getMessage());
            }
        }
    }

    /** Writes the orders within {@link #KEEP_AFTER_MS}; called with {@link #orders} held. */
    private void keepSoon() {
        if (ordersFile == null || !mine || keeping) {
            return;
        }
        keeping = true;
        schedule(() -> {
            synchronized (orders) {
                keeping = false;
                keepOrders();
            }
        }, KEEP_AFTER_MS);
    }

    /** Called with {@link #orders} held. */
    private void keepOrders() {
        if (ordersFile == null || !mine) {
            return;
        }
        long now = System.currentTimeMillis();
        Map<String, Order> sent = new HashMap<>(last), waits = new HashMap<>(left);
        sent.values().removeIf(o -> now - o.at() > MISSED_MS);
        for (Map<String, Change> m : List.of(owed, held)) {
            m.forEach((b, c) -> waits.put(b, new Order(c, last.containsKey(b) ? last.get(b).at() : now)));
        }
        write(ordersFile, JSON.writeValueAsBytes(new Kept(sent, waits)));
    }

    private static void write(Path file, byte[] bytes) {
        try {
            if (file.toAbsolutePath().getParent() != null) {
                Files.createDirectories(file.toAbsolutePath().getParent());
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, bytes);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.warn("Could not write {}: {}", file, e.getMessage());
        }
    }

    /** {@code bulb} said how it is: what the copy before could not get to it joins what it is owed, or is out of date. */
    private void heardAgain(String bulb) {
        synchronized (orders) {
            long now = System.currentTimeMillis();
            if (left.isEmpty() || !left.containsKey(bulb) || echo(bulb, now)) {
                return;
            }
            Order o = left.remove(bulb);
            boolean all = silent.remove(bulb);
            if (now - o.at() <= MISSED_MS || all && now - o.at() <= LEFT_MS) {
                (failing.containsKey(bulb) ? held : owed).merge(bulb, o.change(), (h, c) -> then(c, h));
            } else {
                log.info("Dropping an order {} never took: it was heard since", bulb);
            }
            keepSoon();
        }
    }

    /**
     * How long after a room's fade ends each of its bulbs is asked how it really is. A message to a room goes to all
     * its bulbs at once with no answer from any of them, and Zigbee2MQTT then shows each bulb as told, whether it took
     * the message or not: the bedroom once stayed nearly dark after a theme for the whole home while Zigbee2MQTT
     * said it was at full. Asked, the bulb says its real state and level, so a bulb that ended up wrong is sent its
     * order again a moment later (see {@code Lights.settle}).
     */
    static final long READ_BACK_MS = 1500;
    /** The asking still to come after each room's latest order, by room. */
    private final Map<String, ScheduledFuture<?>> readBacks = new ConcurrentHashMap<>();

    /** Where each order's timings go (see {@link LightTimings}); none in tests unless given. */
    private volatile LightTimings timings;
    /** Orders not yet heard at the lights, by the name they went to, with how long each step took. */
    private final Map<String, Timing> timing = new HashMap<>();
    /** How long an order sent is waited for at the lights before its line is kept without it. */
    static final long HEARD_WITHIN_MS = 10_000;

    /** One order's way to the lights, as times since it reached the app ({@code -1}: not yet). */
    private static final class Timing {
        final String name;
        final Change change;
        final long at;
        long began = -1, firstDone = -1, sent = -1;
        int first, parts;
        boolean queued, fallback;
        ScheduledFuture<?> timeout;

        Timing(String name, Change change, long at) {
            this.name = name;
            this.change = change;
            this.at = at;
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTimings(LightTimings timings) {
        this.timings = timings;
    }
    private final LivingSensor sensor = new LivingSensor();
    private final List<Runnable> sensorListeners = new CopyOnWriteArrayList<>();
    /** The number of the sensor above, the one the living room goes by. */
    private final int sensorNumber;
    /** The other sensors by number, each with its topic prefix. */
    private final Map<Integer, Further> further = new LinkedHashMap<>();
    private final List<IntConsumer> furtherListeners = new CopyOnWriteArrayList<>();

    private record Further(String prefix, LivingSensor sensor) {
    }

    private final Map<String, Machine> laundry = new ConcurrentHashMap<>();
    private final List<Runnable> laundryListeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mqtt-retry");
        t.setDaemon(true);
        return t;
    });

    private volatile MqttAsyncClient client;
    private volatile boolean connecting;
    private volatile Link link;
    private volatile Instant since = Instant.now();
    private volatile Speaker speaker;
    /** The Pi's own Wi-Fi, as the Pi last said; the hub keeps the last word, so it comes with every connection. */
    private volatile BackupWifi.State backup;
    /** Said once per outage, not every fifteen seconds. */
    private volatile boolean toldUnreachable;

    @org.springframework.beans.factory.annotation.Autowired
    public MqttGateway(@Value("${home.mqtt.url:}") String url,
                       @Value("${home.mqtt.username:}") String username,
                       @Value("${home.mqtt.password:}") String password,
                       @Value("${home.mqtt.base-topic:zigbee2mqtt}") String base,
                       @Value("${home.mqtt.sensor-topic:sensor/}") String sensorTopic,
                       @Value("${home.mqtt.more-sensor-topics:}") List<String> moreSensorTopics,
                       @Value("${home.mqtt.living-room-sensor:1}") int livingRoomSensor, Standby standby) {
        this.url = url.trim();
        List<String> sensors = new ArrayList<>(List.of(prefix(sensorTopic)));
        moreSensorTopics.stream().filter(t -> !t.isBlank()).map(MqttGateway::prefix).forEach(sensors::add);
        boolean known = livingRoomSensor >= 1 && livingRoomSensor <= sensors.size();
        if (!known) {
            log.warn("There is no sensor {} to follow in the living room; following sensor 1", livingRoomSensor);
        }
        this.sensorNumber = known ? livingRoomSensor : 1;
        this.SENSOR = sensors.get(sensorNumber - 1);
        for (int n = 1; n <= sensors.size(); n++) {
            if (n != sensorNumber) {
                further.put(n, new Further(sensors.get(n - 1), new LivingSensor()));
            }
        }
        this.standby = standby;
        this.username = username;
        this.password = password;
        this.base = base;
        this.link = this.url.isEmpty() ? Link.NOT_SET_UP : Link.CONNECTING;
    }

    private static String prefix(String topic) {
        String t = topic.trim();
        return t.endsWith("/") ? t : t + "/";
    }

    /** What the app reads of a sensor. */
    private static List<String> sensorTopics(String prefix) {
        return List.of(prefix + "status", prefix + "sensor/+/state", prefix + "binary_sensor/+/state",
                prefix + "select/ld2412_distance_resolution/state");
    }

    /** The hub is out of reach, so no sensor can be heard. */
    private void sensorsOffline() {
        sensor.offline();
        sensorListeners.forEach(Runnable::run);
        further.forEach((number, f) -> {
            f.sensor().offline();
            furtherListeners.forEach(l -> l.accept(number));
        });
    }

    @PostConstruct
    void start() {
        if (url.isEmpty()) {
            log.info("No address for the Pi's message hub (HOME_MQTT_URL): the house shows as not set up");
            return;
        }
        try {
            client = new MqttAsyncClient(url, "home-control-vps", new MemoryPersistence());
            client.setCallback(this);
        } catch (MqttException e) {
            log.warn("Cannot use the message hub address {}: {}", url, e.getMessage());
            setLink(Link.UNREACHABLE);
            return;
        }
        if (standby.active()) {
            pickUp();
        }
        timer.scheduleWithFixedDelay(this::connect, 0, RETRY_SECONDS, TimeUnit.SECONDS);
        // By the map's own age, which a restart does not change.
        timer.scheduleWithFixedDelay(() -> {
            if (System.currentTimeMillis() - Math.max(mapAt, mapAsked) >= TimeUnit.HOURS.toMillis(MAP_HOURS)) {
                askNetworkMap();
            }
        }, 10, 10, TimeUnit.MINUTES);
    }

    /** Asks for the network map, for each light's signal; only the copy that holds the house asks. */
    private void askNetworkMap() {
        MqttAsyncClient c = client;
        if (c == null || !c.isConnected() || !standby.active()) {
            return;
        }
        try {
            publish(base + "/" + Zigbee2Mqtt.NETWORK_MAP, Zigbee2Mqtt.askNetworkMap());
            mapAsked = System.currentTimeMillis();
        } catch (IllegalStateException e) {
            log.debug("Could not ask for the network map: {}", e.getMessage());
        }
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
        MqttAsyncClient c = client;
        if (c != null) {
            try {
                if (c.isConnected()) {
                    c.disconnect(1000).waitForCompletion(1500);
                }
                c.close(true);
            } catch (MqttException e) {
                log.debug("Closing the hub connection: {}", e.getMessage());
            }
        }
    }

    private void connect() {
        MqttAsyncClient c = client;
        if (c == null || c.isConnected() || connecting || !standby.active()) {
            return;
        }
        MqttConnectOptions o = new MqttConnectOptions();
        o.setCleanSession(true);
        o.setAutomaticReconnect(false);
        o.setConnectionTimeout(10);
        o.setKeepAliveInterval(30);
        o.setMaxInflight(64);
        o.setUserName(username);
        o.setPassword(password.toCharArray());
        connecting = true;
        try {
            c.connect(o, null, new IMqttActionListener() {
                @Override
                public void onSuccess(IMqttToken token) {
                    connecting = false;
                }

                @Override
                public void onFailure(IMqttToken token, Throwable e) {
                    connecting = false;
                    unreachable(e);
                }
            });
        } catch (MqttException e) {
            connecting = false;
            unreachable(e);
        }
    }

    @Override
    public boolean link() {
        return true;
    }

    /**
     * Lets go of the hub, and forgets what it said, as if the connection had dropped. Orders still waiting for their
     * first steps go before that; those a bulb has not taken are left for the other copy.
     */
    @Override
    public void release() {
        MqttAsyncClient c = client;
        if (c == null) {
            return;
        }
        synchronized (orders) {
            try {
                while (c.isConnected() && !waiting.isEmpty()) {
                    finish(waiting.keySet().iterator().next(), false);
                }
            } catch (IllegalStateException e) {
                log.debug("Could not send the orders still waiting: {}", e.getMessage());
            }
            keepOrders();
            // From here on the file is the other copy's.
            mine = false;
        }
        try {
            if (c.isConnected()) {
                c.disconnect(1000).waitForCompletion(1500);
            }
        } catch (MqttException e) {
            log.debug("Letting go of the hub connection: {}", e.getMessage());
        }
        model.forgetStates();
        forgetOrders();
        Speaker s = speaker;
        if (s != null) {
            speaker = s.unreachable();
        }
        sensorsOffline();
        setLink(Link.CONNECTING);
    }

    /** Connects at once rather than at the next retry. */
    @Override
    public void take() {
        pickUp();
        timer.execute(this::connect);
    }

    private void unreachable(Throwable e) {
        if (!toldUnreachable) {
            log.warn("Cannot reach the Pi's message hub at {}: {}", url, e == null ? "no reason given" : e.getMessage());
            toldUnreachable = true;
        }
        setLink(Link.UNREACHABLE);
    }

    @Override
    public void connectComplete(boolean reconnect, String serverUri) {
        if (!standby.active()) {
            // A connect that was already on its way when the house was handed over. Let go from the retry thread: the
            // client refuses to disconnect from its own callback, which this is, and would stay connected but deaf.
            timer.execute(this::release);
            return;
        }
        log.info("Connected to the Pi's message hub");
        toldUnreachable = false;
        List<String> listen = new ArrayList<>(List.of(base + "/bridge/state", base + "/bridge/devices", base + "/bridge/groups",
                base + "/+", base + "/+/availability", base + "/bridge/logging", base + "/" + Zigbee2Mqtt.NETWORK_MAP_REPLY, SPEAKER_STATE, LAUNDRY + "+/state",
                BACKUP_STATE));
        listen.addAll(sensorTopics(SENSOR));
        further.values().forEach(f -> listen.addAll(sensorTopics(f.prefix())));
        String[] topics = listen.toArray(String[]::new);
        try {
            client.subscribe(topics, new int[topics.length]);
        } catch (MqttException e) {
            log.warn("Could not listen to Zigbee2MQTT: {}", e.getMessage());
        }
        // Until Zigbee2MQTT says it is running (its state is kept by the hub, so it comes at once).
        setLink(Link.HOME_OFFLINE);
        if (!model.knowsTheMesh()) {
            timer.schedule(this::askNetworkMap, FIRST_MAP_SECONDS, TimeUnit.SECONDS);
        }
    }

    @Override
    public void connectionLost(Throwable cause) {
        model.forgetStates();
        forgetOrders();
        Speaker s = speaker;
        if (s != null) {
            speaker = s.unreachable();
        }
        sensorsOffline();
        if (!laundry.isEmpty()) {
            laundry.replaceAll((id, m) -> Machine.unreachable(id));
            laundryListeners.forEach(Runnable::run);
        }
        unreachable(cause);
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) {
        if (topic.startsWith(SENSOR)) {
            if (sensor.accept(topic.substring(SENSOR.length()), message.getPayload(), message.isRetained())) {
                sensorListeners.forEach(Runnable::run);
            }
            return;
        }
        for (Map.Entry<Integer, Further> e : further.entrySet()) {
            String prefix = e.getValue().prefix();
            if (topic.startsWith(prefix)) {
                if (e.getValue().sensor().accept(topic.substring(prefix.length()), message.getPayload(), message.isRetained())) {
                    furtherListeners.forEach(l -> l.accept(e.getKey()));
                }
                return;
            }
        }
        if (topic.startsWith(LAUNDRY) && topic.endsWith("/state")) {
            String id = topic.substring(LAUNDRY.length(), topic.length() - "/state".length());
            if (MACHINES.contains(id)) {
                laundry.put(id, Machine.parse(id, message.getPayload(), System.currentTimeMillis()));
                laundryListeners.forEach(Runnable::run);
            }
            return;
        }
        if (topic.equals(BACKUP_STATE)) {
            backup = BackupWifi.State.parse(message.getPayload());
            return;
        }
        if (topic.equals(SPEAKER_STATE)) {
            speaker = Speaker.parse(message.getPayload());
            changed();
            return;
        }
        if (!topic.startsWith(base + "/")) {
            return;
        }
        String sub = topic.substring(base.length() + 1);
        if (sub.equals("bridge/logging")) {
            String bulb = Zigbee2Mqtt.failedBulb(message.getPayload());
            if (bulb != null) {
                failed(bulb);
            }
        } else if (model.isBulb(sub)) {
            if (!message.isRetained()) {
                heardAgain(sub);
            }
            answered(sub);
        }
        Zigbee2Mqtt.Heard heard = model.accept(sub, message.getPayload());
        if (sub.endsWith("/availability")) {
            String bulb = sub.substring(0, sub.length() - "/availability".length());
            synchronized (orders) {
                if (left.containsKey(bulb) && model.isAway(bulb)) {
                    silent.add(bulb);
                }
            }
        } else if (sub.equals(Zigbee2Mqtt.NETWORK_MAP_REPLY) && heard == Zigbee2Mqtt.Heard.CHANGED) {
            mapAt = System.currentTimeMillis();
            Path map = mapFile;
            if (map != null) {
                byte[] reply = message.getPayload();
                timer.execute(() -> write(map, reply));
            }
        }
        if (!sub.contains("/") && message.getPayload().length > 0) {
            // A bulb's or a room's state: Zigbee2MQTT says it once it has sent all of a message to it.
            heardAt(sub);
            firstStepSent(sub);
            if (heard == Zigbee2Mqtt.Heard.CHANGED) {
                tellIfOff(sub);
            }
        }
        if (heard == Zigbee2Mqtt.Heard.NOTHING) {
            return;
        }
        if (topic.equals(base + "/bridge/state")) {
            setLink(Boolean.TRUE.equals(model.bridgeOnline()) ? Link.CONNECTED : Link.HOME_OFFLINE);
        }
        if (heard == Zigbee2Mqtt.Heard.BULBS) {
            // Bulbs only say how they are when something changes, so ask each one now.
            for (String name : model.bulbNames()) {
                publish(base + "/" + name + "/get", Zigbee2Mqtt.askAll());
            }
        }
        changed();
    }

    @Override
    public void deliveryComplete(IMqttDeliveryToken token) {
    }

    @Override
    public House house() {
        return model.house(link, since);
    }

    @Override
    public void send(String name, Change change) {
        long now = System.currentTimeMillis();
        synchronized (orders) {
            noSettling(name);
            timed(name, change, now);
            List<String> members = model.members(name);
            for (String b : members.isEmpty() ? List.of(name) : members) {
                last.merge(b, new Order(change, now), (o, n) -> now - o.at() <= MISSED_MS
                        ? new Order(then(o.change(), n.change()), now) : n);
                owed.remove(b);
                left.remove(b);
            }
            keepSoon();
            if (failing.containsKey(name)) {
                held.merge(name, change, MqttGateway::then);
                done(name, "held", now);
                return;
            }
            publishAll(name, change);
            if (!members.isEmpty()) {
                roomSent.put(name, now);
                // A room's order goes to all its bulbs at once, but one still being held for would miss it, or have
                // it overtaken by its own older orders landing late: it gets it again when it answers.
                for (String m : members) {
                    if (failing.containsKey(m)) {
                        held.merge(m, change, MqttGateway::then);
                    }
                }
            }
        }
        checkSoon(name);
    }

    /**
     * How long after an order to a bulb its room is not made ready: a bulb still fading off counts as on to itself,
     * and a level sent to it then would stop the fade and leave it lit.
     */
    static final long READY_AFTER_MS = 4000;

    @Override
    public boolean ready(String room, int brightness, int warmth) {
        long now = System.currentTimeMillis();
        synchronized (orders) {
            if (link != Link.CONNECTED || busy(room)) {
                return false;
            }
            for (String m : model.members(room)) {
                Order o = last.get(m);
                if (failing.containsKey(m) || switching.containsKey(m) || o != null && now - o.at() < READY_AFTER_MS) {
                    return false;
                }
            }
            List<String> steps = model.readySteps(room, brightness, warmth);
            try {
                for (String s : steps) {
                    publish(base + "/" + room + "/set", s);
                }
            } catch (IllegalStateException e) {
                return false;
            }
            return !steps.isEmpty();
        }
    }

    @Override
    public boolean busy(String name) {
        synchronized (orders) {
            if (failing.containsKey(name)) {
                return true;
            }
            for (String t : waiting.keySet()) {
                if (overlap(t, name)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Sends {@code change} to {@code name}; the caller holds {@link #orders}. A change that switches on bulbs that are
     * off first sets their new colour and lowest level while they stay dark, and goes itself once Zigbee2MQTT has
     * sent those, so they fade from dark straight into it rather than coming on in what they showed last. A newer
     * order for the same name waiting meanwhile joins the one held back; one for a name that shares bulbs with it
     * lets it go first, so the newer one is never undone by it. Only {@link #AHEAD} orders send first steps at once.
     */
    private void publishAll(String name, Change change) {
        Waiting w = waiting.remove(name);
        if (w != null) {
            cancel(w);
            change = then(w.change, change);
            if (w.queued) {
                w = null;
            }
        }
        for (String other : List.copyOf(waiting.keySet())) {
            if (overlap(other, name)) {
                finish(other, false);
            }
        }
        Waiting next = new Waiting();
        next.change = change;
        if (w == null && inFlight() >= ahead) {
            if (model.firstSteps(name, change, switchingNow()).isEmpty()) {
                publishNow(name, change);
            } else {
                next.queued = true;
                waiting.put(name, next);
                Timing t = timing.get(name);
                if (t != null) {
                    t.queued = true;
                }
            }
            return;
        }
        begin(name, next, w);
    }

    /** Sends the first steps of {@code next}, or the order itself when none are needed; {@code prior} it joins. */
    private void begin(String name, Waiting next, Waiting prior) {
        long now = System.currentTimeMillis();
        Map<String, List<String>> first = model.firstSteps(name, next.change, switchingNow());
        if (first.isEmpty()) {
            publishNow(name, next.change);
            return;
        }
        next.deadline = prior != null ? prior.deadline : now + FIRST_STEPS_MS;
        next.turnEnds = prior != null ? prior.turnEnds : now + TURN_MS;
        next.late = prior != null && prior.late;
        Timing timed = timing.get(name);
        if (timed != null && timed.began < 0) {
            timed.began = now;
        }
        next.shadeAhead = first.size() == 1 && first.containsKey(name)
                && (next.change.warmth() != null || next.change.colour() != null);
        first.forEach((t, messages) -> {
            List<String> before = prior == null ? List.of() : prior.sent.getOrDefault(t, List.of());
            int left = prior == null ? 0 : prior.left.getOrDefault(t, 0);
            for (String m : messages) {
                // A slider's next level keeps the colour already set: it is not sent again.
                if (!before.contains(m)) {
                    publish(base + "/" + t + "/set", m);
                    left++;
                    if (timed != null) {
                        timed.first++;
                    }
                }
            }
            next.sent.put(t, messages);
            if (left > 0) {
                next.left.put(t, left);
            }
        });
        if (next.left.isEmpty()) {
            publishNow(name, next.shadeAhead ? withoutShade(next.change) : next.change);
            return;
        }
        waiting.put(name, next);
        next.fallback = schedule(() -> {
            synchronized (orders) {
                if (waiting.get(name) == next) {
                    finish(name, false);
                }
            }
        }, Math.max(0, next.deadline - now));
        if (!next.late) {
            next.turn = schedule(() -> {
                synchronized (orders) {
                    if (waiting.get(name) == next) {
                        next.late = true;
                        beginNext();
                    }
                }
            }, Math.max(0, next.turnEnds - now));
        }
    }

    private static void cancel(Waiting w) {
        if (w.fallback != null) {
            w.fallback.cancel(false);
        }
        if (w.turn != null) {
            w.turn.cancel(false);
        }
    }

    private int inFlight() {
        int n = 0;
        for (Waiting w : waiting.values()) {
            if (!w.queued && !w.late) {
                n++;
            }
        }
        return n;
    }

    /** Lets the next orders waiting their turn send their first steps, while fewer than {@link #AHEAD} are. */
    private void beginNext() {
        while (inFlight() < ahead) {
            String name = null;
            for (Map.Entry<String, Waiting> e : waiting.entrySet()) {
                if (e.getValue().queued) {
                    name = e.getKey();
                    break;
                }
            }
            if (name == null) {
                return;
            }
            Waiting q = waiting.remove(name);
            q.queued = false;
            if (failing.containsKey(name)) {
                held.merge(name, q.change, (h, c) -> then(c, h));
                continue;
            }
            begin(name, q, null);
        }
    }

    private Predicate<String> switchingNow() {
        long now = System.currentTimeMillis();
        return b -> now - switching.getOrDefault(b, 0L) < SWITCHING_MS;
    }

    /** {@code change} without its colour or warmth: for a switch-on whose shade the bulbs already took while dark. */
    private static Change withoutShade(Change change) {
        return new Change(change.on(), change.brightness(), null, null, change.transition());
    }

    /** Zigbee2MQTT said how {@code name} is: if that was its first steps sent, the order behind them goes. */
    private void firstStepSent(String name) {
        synchronized (orders) {
            List<String> done = new ArrayList<>();
            waiting.forEach((target, w) -> {
                Integer left = w.left.get(name);
                if (left != null) {
                    if (left <= 1) {
                        w.left.remove(name);
                    } else {
                        w.left.put(name, left - 1);
                    }
                    if (w.left.isEmpty()) {
                        done.add(target);
                    }
                }
            });
            done.forEach(t -> finish(t, true));
        }
    }

    /**
     * The order held back for {@code name} goes now, or waits with the held ones if it cannot be reached. Once its
     * first steps were all heard sent, a colour or warmth they set for all of it is left out: the switch-on is then
     * one part rather than two, and reaches the bulbs sooner.
     */
    private void finish(String name, boolean heard) {
        Waiting w = waiting.remove(name);
        if (w == null) {
            return;
        }
        cancel(w);
        Timing t = timing.get(name);
        if (t != null && !w.queued && t.firstDone < 0) {
            t.firstDone = System.currentTimeMillis();
            t.fallback = !heard;
        }
        if (failing.containsKey(name)) {
            held.merge(name, w.change, (h, c) -> then(c, h));
            done(name, "held", System.currentTimeMillis());
        } else {
            try {
                publishNow(name, heard && w.shadeAhead ? withoutShade(w.change) : w.change);
            } catch (IllegalStateException e) {
                log.debug("Could not send {} its order: {}", name, e.getMessage());
            }
        }
        beginNext();
    }

    private void publishNow(String name, Change change) {
        noSettling(name);
        boolean eased = (change.transition() == null || change.transition() == Lights.FADE) && model.lightsUp(name, change, switchingNow());
        Change told = eased && model.holdsShade(name, change) ? withoutShade(change) : change;
        List<String> payloads = model.payloads(name, !eased ? told
                : new Change(told.on(), told.brightness(), told.warmth(), told.colour(), Lights.RISE));
        for (String p : payloads) {
            publish(base + "/" + name + "/set", p);
        }
        if (eased) {
            settling.put(name, schedule(() -> {
                synchronized (orders) {
                    if (settling.remove(name) != null && standby.active() && model.members(name).stream().noneMatch(failing::containsKey)) {
                        publish(base + "/" + name + "/set", Zigbee2Mqtt.settles(change.brightness()));
                    }
                }
            }, Lights.RISES_MS));
        }
        Timing timed = timing.get(name);
        if (timed != null && timed.sent < 0) {
            timed.sent = System.currentTimeMillis();
            timed.parts = payloads.size();
            timed.timeout = schedule(() -> {
                synchronized (orders) {
                    if (timing.get(name) == timed) {
                        done(name, "unheard", System.currentTimeMillis());
                    }
                }
            }, HEARD_WITHIN_MS);
        }
        List<String> members = model.members(name);
        if (!members.isEmpty()) {
            readBack(name, change);
        }
        long now = System.currentTimeMillis();
        for (String b : members.isEmpty() ? List.of(name) : members) {
            if (Boolean.TRUE.equals(change.on()) || change.on() == null && change.brightness() != null) {
                switching.put(b, now);
            } else if (Boolean.FALSE.equals(change.on())) {
                switching.remove(b);
            }
        }
    }

    /** A newer order for {@code name}, or for bulbs of it, goes from where they are now. */
    private void noSettling(String name) {
        settling.entrySet().removeIf(e -> overlap(e.getKey(), name) && (e.getValue().cancel(false) || true));
    }

    /** Asks each bulb of {@code room} how it is once {@code change}'s fade is over; a newer order asks later instead. */
    private void readBack(String room, Change change) {
        long fade = Math.round((change.transition() == null ? Lights.FADE : change.transition()) * 1000);
        String ask = Zigbee2Mqtt.ask(change);
        ScheduledFuture<?> next = schedule(() -> {
            readBacks.remove(room);
            if (!standby.active()) {
                return;
            }
            for (String bulb : model.members(room)) {
                if (busy(bulb)) {
                    continue;
                }
                try {
                    publish(base + "/" + bulb + "/get", ask);
                } catch (IllegalStateException e) {
                    return;
                }
            }
        }, fade + READ_BACK_MS);
        ScheduledFuture<?> before = readBacks.put(room, next);
        if (before != null) {
            before.cancel(false);
        }
    }

    /** Starts the timings of an order to {@code name}; one still unsent there is kept as joined into it. */
    private void timed(String name, Change change, long now) {
        if (timings == null || !standby.active()) {
            return;
        }
        Timing old = timing.get(name);
        if (old != null) {
            done(name, old.sent < 0 ? "joined" : "overtaken", now);
        }
        timing.put(name, new Timing(name, change, now));
    }

    /** Zigbee2MQTT said how {@code name} is: an order sent to it before has reached the lights. */
    private void heardAt(String name) {
        synchronized (orders) {
            Timing t = timing.get(name);
            long now = System.currentTimeMillis();
            if (t != null && t.sent >= 0 && now > t.sent) {
                done(name, "heard", now);
            }
        }
    }

    /** Keeps the line of the order to {@code name}, ended by {@code outcome} at {@code now}. */
    private void done(String name, String outcome, long now) {
        Timing t = timing.remove(name);
        LightTimings out = timings;
        if (t == null || out == null) {
            return;
        }
        if (t.timeout != null) {
            t.timeout.cancel(false);
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("at", t.at);
        line.put("target", name);
        line.put("bulbs", model.members(name).isEmpty() ? 1 : model.members(name).size());
        if (t.change.on() != null) {
            line.put("on", t.change.on());
        }
        if (t.change.brightness() != null) {
            line.put("brightness", t.change.brightness());
        }
        if (t.change.colour() != null || t.change.warmth() != null) {
            line.put("shade", t.change.colour() != null ? "colour" : "warmth");
        }
        if (t.first > 0) {
            line.put("firstSteps", t.first);
        }
        if (t.queued && t.began >= 0) {
            line.put("queuedMs", t.began - t.at);
        }
        if (t.began >= 0 && t.firstDone >= 0) {
            line.put("firstStepsMs", t.firstDone - t.began);
            if (t.fallback) {
                line.put("firstStepsUnheard", true);
            }
        }
        if (t.sent >= 0) {
            line.put("sentMs", t.sent - t.at);
            line.put("parts", t.parts);
        }
        if ("heard".equals(outcome)) {
            line.put("heardMs", now - t.at);
        }
        line.put("outcome", outcome);
        out.record(line);
    }

    private boolean overlap(String a, String b) {
        if (a.equals(b)) {
            return true;
        }
        List<String> ma = model.members(a), mb = model.members(b);
        Set<String> sa = new HashSet<>(ma.isEmpty() ? List.of(a) : ma);
        for (String x : mb.isEmpty() ? List.of(b) : mb) {
            if (sa.contains(x)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tells {@code bulb} to take colour and level while off, if it does not yet: once per connection, since the
     * bulb keeps it. Without it, a bulb ignores the first steps and just fades through its old colour.
     */
    private void tellIfOff(String bulb) {
        String setting = model.executeIfOff(bulb);
        if (setting != null && toldIfOff.add(bulb)) {
            log.info("Telling {} to take colour and level while off", bulb);
            publish(base + "/" + bulb + "/set", setting);
        }
    }

    /** {@code newer} on top of {@code older}, as the bulb would end up had it taken both in turn. */
    static Change then(Change older, Change newer) {
        if (Boolean.FALSE.equals(newer.on())) {
            return newer;
        }
        boolean white = newer.warmth() != null, colour = newer.colour() != null;
        // A level alone switches an off bulb on, so an off before it no longer holds.
        Boolean on = newer.on() != null ? newer.on()
                : newer.brightness() != null && Boolean.FALSE.equals(older.on()) ? null : older.on();
        return new Change(on, newer.brightness() != null ? newer.brightness() : older.brightness(),
                white ? newer.warmth() : colour ? null : older.warmth(),
                colour ? newer.colour() : white ? null : older.colour(), newer.transition());
    }

    /** Zigbee2MQTT could not get a message to {@code bulb}: hold what follows until it answers. */
    void failed(String bulb) {
        if (!model.isBulb(bulb)) {
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (orders) {
            if (left.containsKey(bulb)) {
                silent.add(bulb);
            }
            keepSoon();
            if (failing.put(bulb, now) == null) {
                log.info("{} did not take a message: holding its orders until it answers", bulb);
                // What it was last told may be what it missed: it gets that again when it answers.
                Order o = last.get(bulb);
                if (o != null && now - o.at() <= MISSED_MS) {
                    held.merge(bulb, o.change(), (h, c) -> then(c, h));
                }
            }
        }
        schedule(() -> letGo(bulb, now), holdMs);
    }

    /** {@code bulb} said how it is: it can be reached, so its newest held order goes now. */
    void answered(String bulb) {
        long now = System.currentTimeMillis();
        synchronized (orders) {
            if (echo(bulb, now)) {
                return;
            }
            if (!failing.containsKey(bulb)) {
                Change c = owed.remove(bulb);
                if (c != null) {
                    keepSoon();
                    log.info("{} answers again: sending its last order once more", bulb);
                    publishQuietly(bulb, c);
                }
                return;
            }
            failing.remove(bulb);
            sendHeld(bulb, "answers again");
            keepSoon();
        }
    }

    /** Held long enough with no word from it: its newest order goes anyway, once. */
    private void letGo(String bulb, long at) {
        synchronized (orders) {
            if (!Objects.equals(failing.get(bulb), at)) {
                return;
            }
            failing.remove(bulb);
            Change c = sendHeld(bulb, "still silent");
            if (c != null) {
                // Most likely lost too: it goes again the moment the bulb is heard from.
                owed.put(bulb, c);
                keepSoon();
            }
        }
    }

    private Change sendHeld(String bulb, String why) {
        Change next = held.remove(bulb);
        if (next == null) {
            return null;
        }
        log.info("{} {}: sending its newest order", bulb, why);
        publishQuietly(bulb, next);
        return next;
    }

    private void publishQuietly(String bulb, Change change) {
        try {
            publishAll(bulb, change);
        } catch (IllegalStateException e) {
            log.debug("Could not send {} its newest order: {}", bulb, e.getMessage());
        }
    }

    private boolean echo(String bulb, long now) {
        for (Map.Entry<String, Long> e : roomSent.entrySet()) {
            if (now - e.getValue() < ECHO_MS && model.members(e.getKey()).contains(bulb)) {
                return true;
            }
        }
        return false;
    }

    private void forgetOrders() {
        synchronized (orders) {
            failing.clear();
            held.clear();
            roomSent.clear();
            last.clear();
            owed.clear();
            left.clear();
            silent.clear();
            keepOrders();
            waiting.values().forEach(w -> {
                cancel(w);
            });
            waiting.clear();
            settling.values().forEach(f -> f.cancel(false));
            settling.clear();
            switching.clear();
            timing.values().forEach(t -> {
                if (t.timeout != null) {
                    t.timeout.cancel(false);
                }
            });
            timing.clear();
        }
        toldIfOff.clear();
    }

    /**
     * Asks the bulbs {@code name} reaches whether they answer, shortly after the last change to it. A bulb cut at the
     * wall cannot, and Zigbee2MQTT says so within seconds, so the page can show the room switched off rather than on.
     */
    void checkSoon(String name) {
        ScheduledFuture<?> before = checks.put(name, schedule(() -> {
            checks.remove(name);
            long delay = 0;
            for (String bulb : model.toCheck(name)) {
                schedule(() -> check(bulb, 0), delay);
                delay += CHECK_GAP_MS;
            }
        }, CHECK_AFTER_MS));
        if (before != null) {
            before.cancel(false);
        }
    }

    private void check(String bulb, int round) {
        MqttAsyncClient c = client;
        if (c == null || !c.isConnected() || !standby.active()) {
            return;
        }
        if (busy(bulb)) {
            // A message to it already failed: asking adds to what waits for it in Zigbee2MQTT. Ask once that is over.
            if (round < RECHECKS) {
                schedule(() -> check(bulb, round + 1), RECHECK_MS);
            }
            return;
        }
        model.checking(bulb, Instant.now());
        try {
            publish(base + "/" + bulb + "/get", "{\"state\":\"\"}");
        } catch (IllegalStateException e) {
            model.checked(bulb);
            return;
        }
        schedule(() -> {
            boolean was = model.isQuiet(bulb);
            boolean still = model.checked(bulb);
            if (still && round == 0) {
                log.info("{} did not answer", bulb);
            }
            if (was && !model.isQuiet(bulb)) {
                log.info("{} answers again", bulb);
                changed();
            }
            if (still && round < RECHECKS) {
                schedule(() -> check(bulb, round + 1), RECHECK_MS);
            }
        }, CHECK_WAIT_MS);
    }

    private ScheduledFuture<?> schedule(Runnable task, long ms) {
        return timer.schedule(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                log.debug("Checking whether the bulbs answer: {}", e.getMessage());
            }
        }, ms, TimeUnit.MILLISECONDS);
    }

    @Override
    public BackupWifi.State backupWifi() {
        return backup;
    }

    @Override
    public void tryBackupWifi(boolean on) {
        publish(BACKUP_SET, on ? "try" : "stop");
    }

    @Override
    public Speaker speaker() {
        return speaker;
    }

    @Override
    public void command(String json) {
        publish(SPEAKER_SET, json);
    }

    @Override
    public void listen(Runnable onChange) {
        listeners.add(onChange);
    }

    @Override
    public List<Machine> machines() {
        return MACHINES.stream().map(laundry::get).filter(Objects::nonNull).toList();
    }

    @Override
    public void tellMachine(String id, String json) {
        publish(LAUNDRY + id + "/set", json);
    }

    @Override
    public void listenLaundry(Runnable onChange) {
        laundryListeners.add(onChange);
    }

    @Override
    public Reading sensor() {
        return sensor.reading();
    }

    @Override
    public void watch(Runnable onReading) {
        sensorListeners.add(onReading);
    }

    @Override
    public int number() {
        return sensorNumber;
    }

    @Override
    public List<Integer> more() {
        return List.copyOf(further.keySet());
    }

    @Override
    public Reading more(int number) {
        Further f = further.get(number);
        return f == null ? null : f.sensor().reading();
    }

    @Override
    public void watchMore(IntConsumer onReading) {
        furtherListeners.add(onReading);
    }

    private void publish(String topic, String json) {
        MqttAsyncClient c = client;
        if (c == null || !c.isConnected()) {
            throw new IllegalStateException("Not connected to the house");
        }
        try {
            c.publish(topic, json.getBytes(StandardCharsets.UTF_8), 0, false);
        } catch (MqttException e) {
            throw new IllegalStateException("Could not send to the house: " + e.getMessage(), e);
        }
    }

    private void setLink(Link next) {
        if (link != next) {
            link = next;
            since = Instant.now();
            changed();
        }
    }

    private void changed() {
        listeners.forEach(Runnable::run);
    }
}
