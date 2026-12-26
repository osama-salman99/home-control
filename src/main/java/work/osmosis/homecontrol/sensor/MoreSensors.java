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
import java.util.Arrays;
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
    /** A minute's letters, from nothing recorded through nobody and someone still to three people. */
    private static final String LETTERS = ".0s123";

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
            return new Seen(r.tracker().targets().stream().map(t -> new Spot(t.n(), t.x(), t.y(), t.speed(), t.resolution())).toList(),
                    g.presence() && g.moving() ? g.movingDistance() : null, g.presence() && g.still() ? g.stillDistance() : null);
        }
    }

    /**
     * One person: which of the tracker's slots, how far to the right of straight ahead and how far ahead, how fast they
     * come or go (m/s) and how finely the tracker tells them apart from what is around them (m).
     */
    public record Spot(int n, double x, double y, double speed, Double resolution) {
    }

    /** What one sensor sees now, for the view of the whole home; seen is null while it is off. */
    public record Live(int number, Seen seen) {
    }

    /** What every sensor saw at one moment. */
    public record HomeMoment(long at, List<Live> sensors) {
    }

    /** The floor one sensor has seen people on, in its own frame. */
    public record Walked(int number, List<Footprints.Cell> cells) {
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
    private final Map<Integer, Footprints> footprints = new TreeMap<>();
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
        gateway.more().forEach(n -> footprints.put(n, new Footprints()));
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

    /** What every sensor sees now, by number. */
    public List<Live> live() {
        return numbers().stream().map(n -> new Live(n, Seen.of(reading(n)))).toList();
    }

    /** One sensor's full reading, the followed one's too; null while it has never said anything. */
    public Reading reading(int number) {
        return number == gateway.number() ? gateway.sensor() : gateway.more(number);
    }

    /** When any of the sensors saw anyone over the days kept: each minute the most any one of them saw. */
    public History.Outline homeOutline() {
        List<History.Outline> each = histories.values().stream().map(History::outline).toList();
        // Read one after another, a minute may turn between two: they are lined up by their time.
        long from = each.stream().mapToLong(History.Outline::from).max().orElse(0);
        int count = 0;
        for (History.Outline o : each) {
            count = Math.max(count, o.minutes().length() - (int) ((from - o.from()) / o.step()));
        }
        char[] out = new char[count];
        Arrays.fill(out, '.');
        for (History.Outline o : each) {
            int shift = (int) ((from - o.from()) / o.step());
            for (int i = 0; i < count && i + shift < o.minutes().length(); i++) {
                char c = o.minutes().charAt(i + shift);
                if (LETTERS.indexOf(c) > LETTERS.indexOf(out[i])) {
                    out[i] = c;
                }
            }
        }
        return new History.Outline(from, each.isEmpty() ? 60_000 : each.getFirst().step(), new String(out));
    }

    /** What every sensor saw at a moment, then five times a second. */
    public List<HomeMoment> homeMoments(long at, int seconds) {
        Map<Long, List<Live>> out = new TreeMap<>();
        histories.forEach((n, h) -> h.frames(at, seconds)
                .forEach(f -> out.computeIfAbsent(f.at(), t -> new ArrayList<>()).add(new Live(n, Seen.of(f.reading())))));
        return out.entrySet().stream().map(e -> new HomeMoment(e.getKey(), e.getValue())).toList();
    }

    /** What every sensor saw from a moment on, once every {@code step} ms, {@code count} times: for going through hours. */
    public List<HomeMoment> homeSampled(long at, int count, long step) {
        Map<Long, List<Live>> out = new TreeMap<>();
        histories.forEach((n, h) -> h.sampled(at, count, step)
                .forEach(f -> out.computeIfAbsent(f.at(), t -> new ArrayList<>()).add(new Live(n, Seen.of(f.reading())))));
        return out.entrySet().stream().map(e -> new HomeMoment(e.getKey(), e.getValue())).toList();
    }

    /** The floor each sensor has seen people on since the app started. */
    public List<Walked> walked() {
        return numbers().stream().map(n -> new Walked(n, n == gateway.number() ? followed.footprints() : footprints.get(n).cells())).toList();
    }

    /** The number of the sensor the living room goes by. */
    public int followed() {
        return gateway.number();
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
        footprints.forEach((n, f) -> f.add(gateway.more(n)));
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
