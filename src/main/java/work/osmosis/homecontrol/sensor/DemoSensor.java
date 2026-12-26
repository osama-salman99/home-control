package work.osmosis.homecontrol.sensor;

import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * A pretend radar sensor for working on the page ({@code home.gateway=demo}): someone walking a loop in front of
 * it, someone lying still at 1.6 m, a cupboard and a wall behind. It speaks the real sensor's topics, so the same
 * reading code runs.
 */
@Component
@ConditionalOnProperty(name = "home.gateway", havingValue = "demo")
public class DemoSensor implements SensorGateway {

    private static final long TICK_MS = 200;
    private final LivingSensor sensor = new LivingSensor();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    /** Two further sensors: number 2 sees someone moving and has no CO2 module, number 3 is unplugged. */
    private final Map<Integer, LivingSensor> more = new TreeMap<>(Map.of(2, new LivingSensor(), 3, new LivingSensor()));
    private final List<IntConsumer> moreListeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "demo-sensor");
        t.setDaemon(true);
        return t;
    });
    private final long start = System.currentTimeMillis();

    public DemoSensor() {
        say("status", "online");
        say(2, "status", "online");
        say(3, "status", "online");
        tick();
        timer.scheduleAtFixedRate(this::tick, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    private void tick() {
        double t = (System.currentTimeMillis() - start) / 1000.0;
        // Out of the room for ten seconds of every forty.
        boolean walking = t % 40 < 30;
        double a = t * 2 * Math.PI / 15;
        double x = 0.3 + 1.1 * Math.cos(a), y = 2.6 + 0.9 * Math.sin(a);
        double distance = Math.hypot(x, y);
        say("sensor/ld2450_target-1_x/state", walking ? mm(x) : "0");
        say("sensor/ld2450_target-1_y/state", walking ? mm(y) : "0");
        say("sensor/ld2450_target-1_speed/state", walking ? "450" : "0");
        say("sensor/ld2450_target-1_resolution/state", walking ? "360" : "0");
        say("binary_sensor/ld2450_presence/state", walking ? "ON" : "OFF");
        say("binary_sensor/ld2450_moving_target/state", walking ? "ON" : "OFF");
        say("binary_sensor/ld2412_presence/state", "ON");
        say("binary_sensor/ld2412_moving_target/state", walking ? "ON" : "OFF");
        say("binary_sensor/ld2412_still_target/state", "ON");
        say("sensor/ld2412_moving_distance/state", walking ? String.valueOf(Math.round(distance * 100)) : "0");
        say("sensor/ld2412_still_distance/state", "160");
        say("sensor/ld2412_move_energy/state", walking ? "72" : "0");
        say("sensor/ld2412_still_energy/state", "88");
        int walkerGate = (int) (distance / 0.75);
        for (int g = 0; g < LivingSensor.GATES; g++) {
            int still = switch (g) {
                case 2 -> 88;
                case 3 -> 34;
                case 5 -> 52;
                default -> 6 + (int) (4 * Math.abs(Math.sin(t + g)));
            };
            int move = !walking ? 3 : g == walkerGate ? 70 : Math.abs(g - walkerGate) == 1 ? 28 : 4;
            say(String.format(Locale.ROOT, "sensor/ld2412_g%02d_still_energy/state", g), String.valueOf(still));
            say(String.format(Locale.ROOT, "sensor/ld2412_g%02d_move_energy/state", g), String.valueOf(move));
        }
        say("sensor/co2/state", String.valueOf(610 + (int) (t / 30) % 40));
        say("sensor/scd40_temperature/state", "20.4");
        say("sensor/scd40_humidity/state", "48");
        say("sensor/ltr390_light/state", "12.5");
        say(2, "sensor/ld2450_target-1_x/state", mm(-x));
        say(2, "sensor/ld2450_target-1_y/state", mm(y));
        say(2, "sensor/ld2450_target-1_speed/state", "300");
        say(2, "binary_sensor/ld2450_presence/state", "ON");
        say(2, "binary_sensor/ld2450_moving_target/state", "ON");
        say(2, "sensor/ltr390_light/state", "40");
        // The third sees someone lying still, in a stuffier room with the light off.
        say(3, "sensor/ld2450_target-1_x/state", "-600");
        say(3, "sensor/ld2450_target-1_y/state", mm(2.4 + 0.05 * Math.sin(t)));
        say(3, "sensor/ld2450_target-1_speed/state", "0");
        say(3, "binary_sensor/ld2450_presence/state", "ON");
        say(3, "binary_sensor/ld2412_presence/state", "ON");
        say(3, "binary_sensor/ld2412_still_target/state", "ON");
        say(3, "sensor/ld2412_still_distance/state", "247");
        say(3, "sensor/co2/state", String.valueOf(840 + (int) (t / 20) % 60));
        say(3, "sensor/ltr390_light/state", "0.4");
    }

    private static String mm(double metres) {
        return String.valueOf(Math.round(metres * 1000));
    }

    private void say(String topic, String value) {
        if (sensor.accept(topic, value.getBytes(StandardCharsets.UTF_8))) {
            listeners.forEach(Runnable::run);
        }
    }

    private void say(int number, String topic, String value) {
        if (more.get(number).accept(topic, value.getBytes(StandardCharsets.UTF_8))) {
            moreListeners.forEach(l -> l.accept(number));
        }
    }

    @Override
    public List<Integer> more() {
        return List.copyOf(more.keySet());
    }

    @Override
    public Reading more(int number) {
        LivingSensor s = more.get(number);
        return s == null ? null : s.reading();
    }

    @Override
    public void watchMore(IntConsumer onReading) {
        moreListeners.add(onReading);
    }

    @Override
    public Reading sensor() {
        return sensor.reading();
    }

    @Override
    public void watch(Runnable onReading) {
        listeners.add(onReading);
    }
}
