package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.reflex.FloorPlan;
import work.osmosis.homecontrol.reflex.People;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Reading;

/**
 * Everyone in the home and every sensor, now and in the recordings, for a 3D planner of the home (the site in
 * {@code home.sensor.shared-with}). The people are the app's own ({@link People}), already on the home's floor and
 * counted once however many sensors see them, so the planner has no merging of its own to do. Read-only, and like
 * {@link PlannerLights} only with the login cookie: someone who isn't signed in meets the login wall.
 *
 * <p>The stream sends the moment when the planner connects, then again after a change, at most five times a second.
 * It is asked about again every few seconds and ends once its sign-in is signed out.
 */
@RestController
@RequiresPrivilege(Access.VIEW)
public class PlannerSensors {

    private static final Logger log = LoggerFactory.getLogger(PlannerSensors.class);
    /** One view per phone or computer is plenty; past it something is wrong. */
    static final int MAX_STREAMS = 6;
    static final long EVERY_MS = 200;
    /** Cloudflare closes a connection that is quiet for 100 seconds. */
    private static final long HEARTBEAT_SECONDS = 20;
    /** How far a planner's clock may run ahead before the moment it asks for is refused. */
    private static final long AHEAD_MS = 60_000;

    /** One person on the home's floor (m), the area they are in, and the sensors that see them. */
    public record Someone(double x, double z, FloorPlan.Room room, List<Integer> sensors) {
    }

    /** What the range radar feels per band of {@code gate} metres, nearest first; an entry is null while it isn't reported. */
    public record Range(double gate, List<Integer> moveGates, List<Integer> stillGates) {
    }

    /** One sensor: {@code place} is where it hung then (null: nowhere yet), {@code range} is null while it is off. */
    public record Sensor(int number, FloorPlan.Room room, boolean online, Placement place, Range range) {
    }

    /** The whole home at one moment. */
    public record Moment(long at, List<Someone> people, List<Sensor> sensors) {

        boolean sameAs(Moment other) {
            return other != null && people.equals(other.people) && sensors.equals(other.sensors);
        }
    }

    /** An open stream: who opened it, to be asked about again, and what it was last sent. */
    private static final class Stream {
        final Access.Holder holder;
        Moment last;

        Stream(Access.Holder holder) {
            this.holder = holder;
        }
    }

    private final MoreSensors sensors;
    private final People people;
    private final Placements placements;
    private final Access access;
    private final Map<Integer, History> recordings = new TreeMap<>();
    private final long recordedMs;
    /** Each sensor's room: read once, as it never changes while the app runs. */
    private volatile Map<Integer, FloorPlan.Room> rooms;
    private final Map<SseEmitter, Stream> streams = new ConcurrentHashMap<>();
    private final AtomicBoolean changed = new AtomicBoolean();
    /** Its own thread, so asking the login service about someone never holds up what the stream sends. */
    private final ScheduledExecutorService rechecker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "planner-sensors-recheck");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "planner-sensors");
        t.setDaemon(true);
        return t;
    });

    public PlannerSensors(MoreSensors sensors, People people, Placements placements, History followed, Access access,
                          @Value("${home.sensor.record-dir:}") String recordDir, @Value("${home.sensor.keep-days:7}") int keepDays,
                          @Value("${home.sensor.record-keep-days:365}") int recordKeepDays,
                          @Value("${home.events.recheck-seconds:5}") long recheckSeconds) {
        this.sensors = sensors;
        this.people = people;
        this.placements = placements;
        this.access = access;
        this.recordedMs = Duration.ofDays(recordKeepDays + 1L).toMillis();
        for (int n : sensors.numbers()) {
            recordings.put(n, n == sensors.followed() ? followed : new History(folder(recordDir, n), keepDays));
        }
        sensors.watch(() -> changed.set(true));
        placements.watch(() -> changed.set(true));
        timer.scheduleAtFixedRate(this::broadcast, EVERY_MS, EVERY_MS, TimeUnit.MILLISECONDS);
        timer.scheduleAtFixedRate(this::heartbeat, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        rechecker.scheduleWithFixedDelay(this::recheck, recheckSeconds, recheckSeconds, TimeUnit.SECONDS);
    }

    /** Where {@link MoreSensors} records another sensor than the followed one. */
    private static String folder(String recordDir, int number) {
        if (recordDir.isBlank()) {
            return "";
        }
        Path dir = Path.of(recordDir);
        return dir.resolveSibling(dir.getFileName() + "-" + number).toString();
    }

    @CrossOrigin(origins = "${home.sensor.shared-with}", allowCredentials = "true")
    @GetMapping(path = "/api/planner/sensors/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter live() {
        if (streams.size() >= MAX_STREAMS) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Too many open views");
        }
        SseEmitter emitter = new SseEmitter(0L);
        Stream stream = new Stream(access.holder());
        streams.put(emitter, stream);
        emitter.onCompletion(() -> streams.remove(emitter));
        emitter.onTimeout(() -> streams.remove(emitter));
        emitter.onError(e -> streams.remove(emitter));
        update(emitter, stream);
        return emitter;
    }

    /**
     * The home at {@code at} (milliseconds since 1970), then five times a second for {@code seconds}, up to now. A
     * sensor with nothing recorded at a moment is off in it.
     */
    @CrossOrigin(origins = "${home.sensor.shared-with}", allowCredentials = "true")
    @GetMapping("/api/planner/sensors/frames")
    public List<Moment> frames(@RequestParam long at, @RequestParam(defaultValue = "0") int seconds) {
        long now = System.currentTimeMillis();
        if (seconds < 0 || seconds > History.MAX_SECONDS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "seconds is 0 to " + History.MAX_SECONDS);
        }
        if (at < now - recordedMs || at > now + AHEAD_MS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "at is a moment in the recordings, in milliseconds since 1970");
        }
        Map<Long, Map<Integer, Reading>> then = new HashMap<>();
        recordings.forEach((n, h) -> h.frames(at, seconds)
                .forEach(f -> then.computeIfAbsent(f.at(), t -> new HashMap<>()).put(n, f.reading())));
        Map<Integer, Placement> places = new HashMap<>(placements.others());
        List<Moment> out = new ArrayList<>();
        for (long t = at; t <= Math.min(now, at + seconds * 1000L); t += EVERY_MS) {
            Map<Integer, Reading> readings = then.getOrDefault(t, Map.of());
            places.put(sensors.followed(), placements.at(t));
            out.add(moment(t, People.seen(readings, places), sensors.numbers(), rooms(), readings, places));
        }
        return out;
    }

    /** When any sensor saw anyone, one letter a minute for the days kept, as {@code /api/sensors/history}. */
    @CrossOrigin(origins = "${home.sensor.shared-with}", allowCredentials = "true")
    @GetMapping("/api/planner/sensors/history")
    public History.Outline history() {
        return sensors.homeOutline();
    }

    /**
     * Ends the open streams as soon as shutdown begins: the web server waits for every running request before it
     * stops, and a stream never finishes by itself (see {@link PlannerLights#stop}).
     */
    @EventListener(ContextClosedEvent.class)
    void stop() {
        timer.shutdownNow();
        rechecker.shutdownNow();
        streams.keySet().forEach(SseEmitter::complete);
    }

    private Moment now() {
        Map<Integer, Reading> readings = new HashMap<>();
        sensors.numbers().forEach(n -> readings.put(n, sensors.reading(n)));
        return moment(System.currentTimeMillis(), people.now(), sensors.numbers(), rooms(), readings, placements.all(sensors.followed()));
    }

    static Moment moment(long at, List<People.Person> people, List<Integer> numbers, Map<Integer, FloorPlan.Room> rooms,
                         Map<Integer, Reading> readings, Map<Integer, Placement> places) {
        return new Moment(at, people.stream().map(p -> new Someone(p.x(), p.z(), p.room(), p.sensors())).toList(),
                numbers.stream().map(n -> {
                    Reading r = readings.get(n);
                    boolean online = r != null && r.online();
                    Range range = online && r.range() != null
                            ? new Range(r.range().gate(), r.range().moveGates(), r.range().stillGates()) : null;
                    return new Sensor(n, rooms.get(n), online, places.get(n), range);
                }).toList());
    }

    private Map<Integer, FloorPlan.Room> rooms() {
        Map<Integer, FloorPlan.Room> known = rooms;
        if (known == null) {
            known = new HashMap<>();
            for (MoreSensors.Entry e : sensors.all()) {
                known.put(e.number(), e.room());
            }
            rooms = known;
        }
        return known;
    }

    private void broadcast() {
        if (streams.isEmpty() || !changed.getAndSet(false)) {
            return;
        }
        try {
            streams.forEach(this::update);
        } catch (RuntimeException e) {
            // Thrown on, it would end the timer and with it every stream's news.
            log.warn("Could not send the planner what the sensors see", e);
        }
    }

    /**
     * Sends a stream how things stand, unless that is what it was last sent. The moment is made inside the lock, so
     * a stream just opened never gets an older one after a newer.
     */
    private void update(SseEmitter emitter, Stream stream) {
        synchronized (stream) {
            Moment now = now();
            if (!now.sameAs(stream.last)) {
                stream.last = now;
                send(emitter, SseEmitter.event().name("home").data(now, MediaType.APPLICATION_JSON));
            }
        }
    }

    /**
     * Ends every stream whose person is signed out or may no longer see the house. A question that fails counts
     * as no; the page simply reconnects and is asked afresh.
     */
    void recheck() {
        streams.forEach((emitter, stream) -> {
            boolean still;
            try {
                still = stream.holder.stillHas(Access.VIEW);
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
