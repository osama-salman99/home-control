package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import work.osmosis.homecontrol.lights.House;
import work.osmosis.homecontrol.lights.LightGateway;
import work.osmosis.homecontrol.lights.Room;

/**
 * Which bulbs are on, for a 3D planner of the home (the site in {@code home.sensor.shared-with}) to light its
 * rooms the same way. Read-only and only the
 * little the planner draws with: the room, the bulb, on or off, how bright, the colour it gives off, and whether it
 * answers. The whole house, with everything needed to change it, stays on {@code /api/house}, which no other site
 * may read. Like the sensor, only with the login cookie: someone who isn't signed in meets the login wall.
 *
 * <p>The stream sends the bulbs when the planner connects, then again shortly after any change, gathered for a
 * moment the way {@code /api/events} gathers them. Like that stream it is asked about again every few seconds and
 * ends once its sign-in is signed out.
 */
@RestController
@RequiresPrivilege(Access.VIEW)
public class PlannerLights {

    /** One view per phone or computer is plenty; past it something is wrong. */
    static final int MAX_STREAMS = 6;
    private static final long GATHER_MS = 120;
    /** Cloudflare closes a connection that is quiet for 100 seconds. */
    private static final long HEARTBEAT_SECONDS = 20;

    /** One bulb as the planner draws it. {@code online} is null when Zigbee2MQTT doesn't track it. */
    public record Bulb(String room, String name, Boolean on, Integer brightness, String shade, Boolean online) {
    }

    public record Feed(List<Bulb> lights) {
    }

    private final LightGateway gateway;
    /** Each open stream, and who opened it, to be asked about again while it stays open. */
    private final Map<SseEmitter, Access.Holder> streams = new ConcurrentHashMap<>();
    private final Access access;
    /** Its own thread, so asking the login service about someone never holds up what the stream sends. */
    private final ScheduledExecutorService rechecker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "planner-lights-recheck");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "planner-lights");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> pending;

    public PlannerLights(LightGateway gateway, Access access, @Value("${home.events.recheck-seconds:5}") long recheckSeconds) {
        this.gateway = gateway;
        this.access = access;
        gateway.listen(this::changed);
        timer.scheduleAtFixedRate(this::heartbeat, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        rechecker.scheduleWithFixedDelay(this::recheck, recheckSeconds, recheckSeconds, TimeUnit.SECONDS);
    }

    @CrossOrigin(origins = "${home.sensor.shared-with}", allowCredentials = "true")
    @GetMapping("/api/planner/lights")
    public Feed lights() {
        House house = gateway.house();
        return new Feed(house.lights().stream()
                .map(l -> new Bulb(roomOf(house, l.name()), l.name(), l.on(), l.brightness(), l.shade(), l.online()))
                .toList());
    }

    @CrossOrigin(origins = "${home.sensor.shared-with}", allowCredentials = "true")
    @GetMapping(path = "/api/planner/lights/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter live() {
        if (streams.size() >= MAX_STREAMS) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Too many open views");
        }
        SseEmitter emitter = new SseEmitter(0L);
        streams.put(emitter, access.holder());
        emitter.onCompletion(() -> streams.remove(emitter));
        emitter.onTimeout(() -> streams.remove(emitter));
        emitter.onError(e -> streams.remove(emitter));
        send(emitter, SseEmitter.event().name("lights").data(lights(), MediaType.APPLICATION_JSON));
        return emitter;
    }

    /**
     * Ends the open streams as soon as shutdown begins. The web server waits for every running request before
     * it stops, and a stream never finishes by itself, so ending them only when the beans are destroyed held
     * every restart for the server's full 30 seconds; the deploy gave up on it and rolled back. Pages reconnect
     * by themselves.
     */
    @EventListener(ContextClosedEvent.class)
    void stop() {
        timer.shutdownNow();
        rechecker.shutdownNow();
        streams.keySet().forEach(SseEmitter::complete);
    }

    /** The room a bulb belongs to, or null for a bulb in no room. */
    private static String roomOf(House house, String light) {
        return house.rooms().stream().filter(r -> r.lights().contains(light)).map(Room::name).findFirst().orElse(null);
    }

    private synchronized void changed() {
        if (pending == null || pending.isDone()) {
            pending = timer.schedule(this::broadcast, GATHER_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void broadcast() {
        if (streams.isEmpty()) {
            return;
        }
        Feed feed = lights();
        for (SseEmitter e : streams.keySet()) {
            send(e, SseEmitter.event().name("lights").data(feed, MediaType.APPLICATION_JSON));
        }
    }

    /**
     * Ends every stream whose person is signed out or may no longer see the house. A question that fails counts
     * as no; the page simply reconnects and is asked afresh.
     */
    void recheck() {
        streams.forEach((emitter, holder) -> {
            boolean still;
            try {
                still = holder.stillHas(Access.VIEW);
            } catch (RuntimeException e) {
                still = false;
            }
            if (!still) {
                streams.remove(emitter);
                emitter.complete();
            }
        });
    }

    private void heartbeat() {
        for (SseEmitter e : streams.keySet()) {
            send(e, SseEmitter.event().comment("still here"));
        }
    }

    private void send(SseEmitter emitter, SseEmitter.SseEventBuilder event) {
        try {
            emitter.send(event);
        } catch (IOException | IllegalStateException e) {
            streams.remove(emitter);
            emitter.completeWithError(e);
        }
    }
}
