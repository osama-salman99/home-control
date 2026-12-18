package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import work.osmosis.homecontrol.sensor.Footprints;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.Sensors;

/**
 * The radar sensor at full rate, for the 3D view: a stream the page opens only while the view is showing. The
 * sensor says something about thirty times a second, so the latest reading goes out at most five times a second.
 *
 * <p>A 3D planner of the home (the site in {@code home.sensor.shared-with}) may show the same readings inside its
 * rooms, so it may read these two
 * from its own address. Only with the login cookie: someone who isn't signed in still meets the login wall, and an
 * open stream is asked about again every few seconds and ends once its sign-in is signed out.
 */
@RestController
@RequiresPrivilege(Access.VIEW)
public class SensorEvents {

    /** One view per phone or computer is plenty; past it something is wrong. */
    static final int MAX_STREAMS = 6;
    private static final long EVERY_MS = 200;
    private static final long HEARTBEAT_SECONDS = 20;

    private final Sensors sensors;
    /** Each open stream, and who opened it, to be asked about again while it stays open. */
    private final Map<SseEmitter, Access.Holder> streams = new ConcurrentHashMap<>();
    private final Access access;
    /** Its own thread, so asking the login service about someone never holds up what the stream sends. */
    private final ScheduledExecutorService rechecker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sensor-events-recheck");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean changed = new AtomicBoolean();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sensor-events");
        t.setDaemon(true);
        return t;
    });

    public SensorEvents(Sensors sensors, Access access, @Value("${home.events.recheck-seconds:5}") long recheckSeconds) {
        this.sensors = sensors;
        this.access = access;
        sensors.watch(() -> changed.set(true));
        timer.scheduleAtFixedRate(this::broadcast, EVERY_MS, EVERY_MS, TimeUnit.MILLISECONDS);
        timer.scheduleAtFixedRate(this::heartbeat, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        rechecker.scheduleWithFixedDelay(this::recheck, recheckSeconds, recheckSeconds, TimeUnit.SECONDS);
    }

    /** The sensor as last heard, or nothing at all while it has never said anything. */
    @CrossOrigin(origins = "${home.sensor.shared-with}", allowCredentials = "true")
    @GetMapping("/api/sensor")
    public ResponseEntity<Reading> sensor() {
        Reading r = sensors.reading();
        return r == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(r);
    }

    /** The squares of floor people have stood on since the app started, and for how long. */
    @GetMapping("/api/sensor/footprints")
    public List<Footprints.Cell> footprints() {
        return sensors.footprints();
    }

    @CrossOrigin(origins = "${home.sensor.shared-with}", allowCredentials = "true")
    @GetMapping(path = "/api/sensor/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter live() {
        if (streams.size() >= MAX_STREAMS) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Too many open views");
        }
        SseEmitter emitter = new SseEmitter(0L);
        streams.put(emitter, access.holder());
        emitter.onCompletion(() -> streams.remove(emitter));
        emitter.onTimeout(() -> streams.remove(emitter));
        emitter.onError(e -> streams.remove(emitter));
        Reading r = sensors.reading();
        if (r != null) {
            send(emitter, SseEmitter.event().name("reading").data(r, MediaType.APPLICATION_JSON));
        }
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

    private void broadcast() {
        if (streams.isEmpty() || !changed.getAndSet(false)) {
            return;
        }
        Reading r = sensors.reading();
        if (r == null) {
            return;
        }
        for (SseEmitter e : streams.keySet()) {
            send(e, SseEmitter.event().name("reading").data(r, MediaType.APPLICATION_JSON));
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
