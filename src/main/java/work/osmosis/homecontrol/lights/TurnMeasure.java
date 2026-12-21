package work.osmosis.homecontrol.lights;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Times a whole-home colour scene picked in the dark at each number of orders allowed to send first steps at once
 * ({@link MqttGateway#AHEAD}): every light off, then the scene, then how long until each bulb says it is on. The
 * two scenes take turns so each pick changes every bulb's colour. Each result is kept in the timings file and the
 * log; the lights end as they were.
 */
@Component
public class TurnMeasure {

    private static final Logger log = LoggerFactory.getLogger(TurnMeasure.class);
    static final long GIVE_UP_MS = 6000, DARK_MS = 3500;

    private final Lights lights;
    private final LightGateway gateway;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile LightTimings timings;
    private volatile List<Map<String, Object>> results = List.of();

    public TurnMeasure(Lights lights, LightGateway gateway) {
        this.lights = lights;
        this.gateway = gateway;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTimings(LightTimings timings) {
        this.timings = timings;
    }

    public record Request(List<Integer> limits, Integer rounds, List<String> scenes) {
    }

    public record Status(boolean running, List<Map<String, Object>> results) {
    }

    public Status status() {
        return new Status(running.get(), results);
    }

    /** Starts a measurement on a thread of its own; false if one is running already or the lights cannot be set. */
    public boolean start(Request r) {
        if (!(gateway instanceof MqttGateway mqtt) || !running.compareAndSet(false, true)) {
            return false;
        }
        List<Integer> limits = r.limits() == null || r.limits().isEmpty() ? List.of(2, 3, 4, 6, 99) : r.limits();
        int rounds = r.rounds() == null ? 3 : Math.max(1, Math.min(5, r.rounds()));
        List<String> scenes = r.scenes() == null || r.scenes().isEmpty() ? List.of("tropical", "blossom") : r.scenes();
        results = new ArrayList<>();
        Thread t = new Thread(() -> {
            Map<String, Light> before = new LinkedHashMap<>();
            gateway.house().lights().forEach(l -> before.put(l.name(), l));
            try {
                int run = 0;
                for (int round = 0; round < rounds; round++) {
                    List<Integer> order = new ArrayList<>(limits);
                    if (round % 2 == 1) {
                        java.util.Collections.reverse(order);
                    }
                    for (int limit : order) {
                        measure(mqtt, limit, scenes.get(run++ % scenes.size()), round);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                log.warn("Measuring the lights stopped: {}", e.getMessage());
            } finally {
                mqtt.ahead = MqttGateway.AHEAD;
                restore(before);
                running.set(false);
            }
        }, "turn-measure");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private void measure(MqttGateway mqtt, int limit, String scene, int round) throws InterruptedException {
        LightLog.Source source = new LightLog.Source("page", "measuring");
        lights.apply(new Lights.Request(SceneUse.WHOLE, "all", false, null, null, null, null), source);
        long until = System.currentTimeMillis() + DARK_MS;
        while (System.currentTimeMillis() < until) {
            Thread.sleep(50);
        }
        mqtt.ahead = limit;
        long start = System.currentTimeMillis();
        List<String> sent = lights.scene(new Lights.SceneRequest(SceneUse.WHOLE, "all", scene), source);
        Map<String, Long> lit = new LinkedHashMap<>();
        List<String> bulbs = new ArrayList<>();
        for (String s : sent) {
            Room room = gateway.house().room(s);
            bulbs.addAll(room != null ? room.lights() : List.of(s));
        }
        while (lit.size() < bulbs.size() && System.currentTimeMillis() - start < GIVE_UP_MS) {
            House house = gateway.house();
            long now = System.currentTimeMillis();
            for (String b : bulbs) {
                Light l = house.light(b);
                if (!lit.containsKey(b) && l != null && Boolean.TRUE.equals(l.on())) {
                    lit.put(b, now - start);
                }
            }
            Thread.sleep(10);
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("at", start);
        line.put("measure", "ahead");
        line.put("limit", limit);
        line.put("round", round);
        line.put("scene", scene);
        line.put("bulbs", lit);
        List<String> missing = bulbs.stream().filter(b -> !lit.containsKey(b)).toList();
        if (!missing.isEmpty()) {
            line.put("missing", missing);
        }
        results.add(line);
        LightTimings t = timings;
        if (t != null) {
            t.record(line);
        }
        log.info("Measured limit {} round {}: {} missing {}", limit, round, lit, missing);
        Thread.sleep(1000);
    }

    /** Puts every bulb back as it was before the measurement. */
    private void restore(Map<String, Light> before) {
        LightLog.Source source = new LightLog.Source("page", "measuring");
        try {
            lights.apply(new Lights.Request(SceneUse.WHOLE, "all", false, null, null, null, null), source);
            Thread.sleep(DARK_MS);
            for (Light l : before.values()) {
                if (!Boolean.TRUE.equals(l.on())) {
                    continue;
                }
                boolean white = "color_temp".equals(l.mode()) && l.warmth() != null;
                String colour = !white && l.shade() != null && l.shade().startsWith("#") ? l.shade() : null;
                lights.apply(new Lights.Request(l.name(), "light", true, l.brightness(), white ? l.warmth() : null,
                        colour, null), source);
                Thread.sleep(150);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.warn("Could not put the lights back after measuring: {}", e.getMessage());
        }
    }
}
