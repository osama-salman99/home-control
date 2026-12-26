package work.osmosis.homecontrol.sensor;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.reflex.FloorPlan;

/**
 * All the home's sensors by number, and the room each one is in. One of them stands in
 * the living room and is the one the lights rule follows ({@link SensorGateway#number()}); the others
 * ({@link SensorGateway#more()}) are only recorded and shown. The room is a label the owner picks on the page:
 * it switches nothing and moves nothing.
 *
 * <p>The followed sensor is recorded in {@code <record-dir>}, whichever number it has, so the living room's recordings
 * go on when another sensor takes its place. Each other one is recorded the same way ({@link Recorder}) in a folder of
 * its own beside it: {@code <record-dir>-2} for number 2.
 */
@Service
public class MoreSensors implements Handover {

    private static final Logger log = LoggerFactory.getLogger(MoreSensors.class);

    /**
     * One sensor for the page: its number, whether it is the one the living room goes by, the room picked for it (null
     * for none yet), what it says and what it sees now.
     */
    public record Entry(int number, boolean followed, FloorPlan.Room room, Sensors.Summary now, Seen seen) {
    }

    /**
     * What a sensor sees from where it hangs, in metres, wherever that is: up to three people on the floor in front of
     * it, and how far away its range radar feels something moving and something still (null for nothing), in no direction.
     */
    public record Seen(List<Spot> people, Double moving, Double still) {

        static Seen of(Reading r) {
            if (r == null || !r.online()) {
                return null;
            }
            Reading.Range g = r.range();
            return new Seen(r.tracker().targets().stream().map(t -> new Spot(t.n(), t.x(), t.y())).toList(),
                    g.presence() && g.moving() ? g.movingDistance() : null, g.presence() && g.still() ? g.stillDistance() : null);
        }
    }

    /** One person: which of the tracker's slots, how far to the right of straight ahead and how far ahead. */
    public record Spot(int n, double x, double y) {
    }

    /** What a sensor saw at a moment; null while it was off or nothing was recorded. */
    public record Moment(long at, Seen seen) {
    }

    /** The room to give a sensor; null takes the label off. */
    public record Request(FloorPlan.Room room) {
    }

    private final SensorGateway gateway;
    private final Sensors followed;
    private final Path file;
    private final Map<Integer, Recorder> recorders = new TreeMap<>();
    private final Map<Integer, History> histories = new TreeMap<>();
    private final Map<Integer, FloorPlan.Room> rooms = new TreeMap<>();
    private final List<Runnable> watchers = new CopyOnWriteArrayList<>();
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public MoreSensors(SensorGateway gateway, Sensors followed, History followedHistory, @Value("${home.sensor.rooms-file:}") String file,
                       @Value("${home.sensor.record-dir:}") String recordDir,
                       @Value("${home.sensor.record-keep-days:365}") int keepDays,
                       @Value("${home.sensor.keep-days:7}") int chartDays, Standby standby) {
        this.gateway = gateway;
        this.followed = followed;
        this.file = file.isBlank() ? null : Path.of(file);
        histories.put(gateway.number(), followedHistory);
        if (!recordDir.isBlank()) {
            Path dir = Path.of(recordDir);
            for (int n : gateway.more()) {
                Path own = dir.resolveSibling(dir.getFileName() + "-" + n);
                histories.put(n, new History(own, Duration.ofDays(chartDays), Instant::now));
                recorders.put(n, new Recorder(() -> gateway.more(n), own,
                        Duration.ofDays(keepDays), Instant::now, standby));
            }
            if (standby.active()) {
                recorders.values().forEach(Recorder::take);
            }
            gateway.watchMore(n -> recorders.get(n).capture());
        }
        gateway.watchMore(n -> watchers.forEach(Runnable::run));
        followed.watch(() -> watchers.forEach(Runnable::run));
        load();
    }

    /** Every sensor, by number. */
    public synchronized List<Entry> all() {
        List<Entry> out = new ArrayList<>();
        int main = gateway.number();
        out.add(new Entry(main, true, rooms.get(main), followed.summary(), Seen.of(gateway.sensor())));
        for (int n : gateway.more()) {
            Reading r = gateway.more(n);
            out.add(new Entry(n, false, rooms.get(n), Sensors.summary(r), Seen.of(r)));
        }
        out.sort(Comparator.comparingInt(Entry::number));
        return out;
    }

    /** The CO2 or the light one sensor measured, as a chart; null when nothing is recorded for it. */
    public History.Series series(int number, History.Air what, History.Span span) {
        History h = histories.get(number);
        return h == null ? null : h.series(what, span);
    }

    /** Every sensor's number, lowest first. */
    public List<Integer> numbers() {
        List<Integer> out = new ArrayList<>(gateway.more());
        out.add(gateway.number());
        out.sort(null);
        return out;
    }

    /** Called after any sensor's reading changes, the followed one's too. */
    public void watch(Runnable onReading) {
        watchers.add(onReading);
    }

    /** When one sensor saw anyone over the days kept, a letter a minute; null when nothing is recorded for it. */
    public History.Outline outline(int number) {
        History h = histories.get(number);
        return h == null ? null : h.outline();
    }

    /** What one sensor saw at a moment, then five times a second; null when nothing is recorded for it. */
    public List<Moment> moments(int number, long at, int seconds) {
        History h = histories.get(number);
        return h == null ? null : h.frames(at, seconds).stream().map(f -> new Moment(f.at(), Seen.of(f.reading()))).toList();
    }

    /** Whether the home has a sensor with this number. */
    public boolean has(int number) {
        return number == gateway.number() || gateway.more().contains(number);
    }

    public synchronized void setRoom(int number, FloorPlan.Room room) {
        if (!has(number)) {
            throw new IllegalArgumentException("There is no sensor " + number);
        }
        FloorPlan.Room to = room == FloorPlan.Room.NONE ? null : room;
        if (rooms.get(number) == to) {
            return;
        }
        if (to == null) {
            rooms.remove(number);
        } else {
            rooms.put(number, to);
        }
        save();
        log.info("Sensor {} is now {}", number, to == null ? "in no room" : "in the room " + to);
    }

    @Scheduled(fixedRate = 1000)
    void flush() {
        recorders.values().forEach(Recorder::flush);
    }

    @Scheduled(fixedRate = 3_600_000, initialDelay = 3_600_000)
    void prune() {
        recorders.values().forEach(Recorder::prune);
    }

    @PreDestroy
    void stop() {
        recorders.values().forEach(Recorder::stop);
    }

    @Override
    public void release() {
        recorders.values().forEach(Recorder::release);
    }

    /** The other copy may have been told a room since this one read the file. */
    @Override
    public void take() {
        load();
        recorders.values().forEach(Recorder::take);
    }

    private synchronized void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            JsonNode n = json.readTree(Files.readString(file, StandardCharsets.UTF_8));
            Map<Integer, FloorPlan.Room> read = new TreeMap<>();
            for (Map.Entry<String, JsonNode> e : n.properties()) {
                read.put(Integer.valueOf(e.getKey()), FloorPlan.Room.valueOf(e.getValue().asString("")));
            }
            rooms.clear();
            rooms.putAll(read);
        } catch (IOException | JacksonException | IllegalArgumentException e) {
            log.warn("Could not read the sensors' rooms in {}: {}", file, e.getMessage());
        }
    }

    /** Called with the lock held. */
    private void save() {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, json.writeValueAsString(rooms), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the sensors' rooms in {}: {}", file, e.getMessage());
        }
    }
}
