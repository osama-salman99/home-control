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
import work.osmosis.homecontrol.reflex.FloorPlan;
import work.osmosis.homecontrol.reflex.People;
import work.osmosis.homecontrol.sensor.Footprints;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.Sensors;

/**
 * The radar sensors at full rate, for the 3D view: a stream the page opens only while the view is showing. A
 * sensor says something about thirty times a second, so the latest goes out at most five times a second. The page's
 * own view hears what every sensor sees ({@code /api/sensors/live}, {@code seen} events), and after each who is at
 * home by all of them together ({@code people} events): each person once, however many sensors see them.
 *
 * <p>A 3D planner of the home (the site in {@code home.sensor.shared-with}) may show the same readings inside its
 * rooms, so it may read the living room sensor's two ({@code /api/sensor} and {@code /api/sensor/live}) from its own
 * address. Only with the login cookie: someone who isn't signed in still meets the login wall, and an
 * open stream is asked about again every few seconds and ends once its sign-in is signed out.
 */
@RestController
@RequiresPrivilege(Access.VIEW)
public class SensorEvents {

    /** One view per phone or computer is plenty; past it something is wrong. */
    static final int MAX_STREAMS = 6;
    private static final long EVERY_MS = 200;
    private static final long HEARTBEAT_SECONDS = 20;

    /**
     * One person at home, as all the sensors together have them: a number that stays theirs, where on the home's floor
     * (m), the area, whether they are only held (resting where no tracker sees them), the sensors that see or feel
     * them, and how they are (null: unknown).
     */
    public record Who(int id, double x, double z, FloorPlan.Room room, boolean held, List<Integer> sensors, People.Posture posture) {

        static List<Who> of(List<People.Person> people) {
            return people.stream().map(p -> new Who(p.id(), p.x(), p.z(), p.room(), p.held(), p.sensors(), p.posture())).toList();
        }
    }

    /** Who opened a stream, to be asked about again while it stays open, and whether it hears every sensor. */
    private record Stream(Access.Holder holder, boolean all) {
    }

    private final Sensors sensors;
    private final MoreSensors every;
    private final People people;
    private final Map<SseEmitter, Stream> streams = new ConcurrentHashMap<>();
    private final Access access;
    /** Its own thread, so asking the login service about someone never holds up what the stream sends. */
    private final ScheduledExecutorService rechecker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sensor-events-recheck");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean changed = new AtomicBoolean(), anyChanged = new AtomicBoolean();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sensor-events");
        t.setDaemon(true);
        return t;
    });

    public SensorEvents(Sensors sensors, MoreSensors every, People people, Access access,
                        @Value("${home.events.recheck-seconds:5}") long recheckSeconds) {
        this.sensors = sensors;
        this.every = every;
        this.people = people;
        this.access = access;
        sensors.watch(() -> changed.set(true));
        every.watch(() -> anyChanged.set(true));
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
        return open(false);
    }

    /** What every sensor sees, each in its own frame, by number. */
    @GetMapping(path = "/api/sensors/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter liveAll() {
        return open(true);
    }

    private SseEmitter open(boolean all) {
        if (streams.size() >= MAX_STREAMS) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Too many open views");
        }
        SseEmitter emitter = new SseEmitter(0L);
        streams.put(emitter, new Stream(access.holder(), all));
        emitter.onCompletion(() -> streams.remove(emitter));
        emitter.onTimeout(() -> streams.remove(emitter));
        emitter.onError(e -> streams.remove(emitter));
        Object now = all ? every.live() : sensors.reading();
        if (now != null) {
            send(emitter, event(all, now));
        }
        if (all) {
            send(emitter, who());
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
        if (streams.isEmpty()) {
            return;
        }
        broadcast(false, changed.getAndSet(false) ? sensors.reading() : null);
        if (anyChanged.getAndSet(false)) {
            broadcast(true, every.live());
            SseEmitter.SseEventBuilder who = who();
            streams.forEach((e, s) -> {
                if (s.all()) {
                    send(e, who);
                }
            });
        }
    }

    private SseEmitter.SseEventBuilder who() {
        return SseEmitter.event().name("people").data(Who.of(people.now()), MediaType.APPLICATION_JSON);
    }

    private void broadcast(boolean all, Object now) {
        if (now == null) {
            return;
        }
        streams.forEach((e, s) -> {
            if (s.all() == all) {
                send(e, event(all, now));
            }
        });
    }

    private static SseEmitter.SseEventBuilder event(boolean all, Object now) {
        return SseEmitter.event().name(all ? "seen" : "reading").data(now, MediaType.APPLICATION_JSON);
    }

    /**
     * Ends every stream whose person is signed out or may no longer see the house. A question that fails counts
     * as no; the page simply reconnects and is asked afresh.
     */
    void recheck() {
        streams.forEach((emitter, stream) -> {
            boolean still;
            try {
                still = stream.holder().stillHas(Access.VIEW);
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
