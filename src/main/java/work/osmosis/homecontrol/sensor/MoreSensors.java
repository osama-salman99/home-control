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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.reflex.FloorPlan;

/**
 * All the home's sensors by number, and the room each one is in. One of them stands in
 * the living room ({@link SensorGateway#number()}): the followed one, which the air, the charts and the older recordings
 * go by; the others are {@link SensorGateway#more()}. The room is read from the rooms file at start, such as
 * {@code {"1": "LIVING_ROOM", "2": "BEDROOM"}}, and the lights rule switches each room by the sensor in it.
 *
 * <p>The followed sensor is recorded in {@code <record-dir>}, whichever number it has, so the living room's recordings
 * go on when another sensor takes its place. Each other one is recorded the same way ({@link Recorder}) in a folder of
 * its own beside it: {@code <record-dir>-2} for number 2.
 */
@Service
public class MoreSensors implements Handover {

    private static final Logger log = LoggerFactory.getLogger(MoreSensors.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** A minute's letters, from nothing recorded through nobody and someone still to three people. */
    private static final String LETTERS = ".0s123";

    /**
     * One sensor for the page: its number, whether it is the one the living room goes by, the room it is in (null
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

    private final SensorGateway gateway;
    private final Sensors followed;
    private final Map<Integer, Recorder> recorders = new TreeMap<>();
    private final Map<Integer, History> histories = new TreeMap<>();
    private final Map<Integer, Footprints> footprints = new TreeMap<>();
    private final Map<Integer, QuietSince> quiet = new ConcurrentHashMap<>();
    /** Where the walked floor is kept, beside the recordings; null to keep it in memory. */
    private final Path walkedFile;
    private final Standby standby;
    private final Map<Integer, FloorPlan.Room> rooms;
    private final List<Runnable> watchers = new CopyOnWriteArrayList<>();
    private final List<IntConsumer> each = new CopyOnWriteArrayList<>();

    @Autowired
    public MoreSensors(SensorGateway gateway, Sensors followed, History followedHistory, @Value("${home.sensor.rooms-file:}") String file,
                       @Value("${home.sensor.record-dir:}") String recordDir,
                       @Value("${home.sensor.record-keep-days:365}") int keepDays,
                       @Value("${home.sensor.keep-days:7}") int chartDays, Standby standby) {
        this.gateway = gateway;
        this.followed = followed;
        this.rooms = readRooms(file);
        this.standby = standby;
        this.walkedFile = recordDir.isBlank() ? null : Path.of(recordDir).resolveSibling("sensors-walked.json");
        histories.put(gateway.number(), followedHistory);
        gateway.more().forEach(n -> footprints.put(n, new Footprints()));
        footprints.put(gateway.number(), followed.walked());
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
        if (standby.active()) {
            loadWalked();
        }
        gateway.watchMore(this::heard);
        followed.watch(() -> heard(gateway.number()));
    }

    /** Every sensor, by number. */
    public List<Entry> all() {
        List<Entry> out = new ArrayList<>();
        int main = gateway.number();
        out.add(new Entry(main, true, rooms.get(main), followed.summary(), Seen.of(gateway.sensor())));
        for (int n : gateway.more()) {
            Reading r = gateway.more(n);
            out.add(new Entry(n, false, rooms.get(n), Sensors.summary(r, quiet(n).of(r)), Seen.of(r)));
        }
        out.sort(Comparator.comparingInt(Entry::number));
        return out;
    }

    private QuietSince quiet(int number) {
        History h = histories.get(number);
        return quiet.computeIfAbsent(number, n -> new QuietSince(() -> h == null ? null : h.lastLive()));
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

    /** Called after any sensor's reading changes, with its number. */
    public void watchEach(IntConsumer onReading) {
        each.add(onReading);
    }

    private void heard(int number) {
        each.forEach(l -> l.accept(number));
        watchers.forEach(Runnable::run);
    }

    /**
     * The sensor that hangs in a room, or null for none: the living room's is the followed one, whatever the rooms file
     * says; with several in another room, the lowest number.
     */
    public Integer in(FloorPlan.Room room) {
        if (room == FloorPlan.Room.LIVING_ROOM) {
            return gateway.number();
        }
        return gateway.more().stream().filter(n -> rooms.get(n) == room).min(Comparator.naturalOrder()).orElse(null);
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

    /** The floor each sensor has seen people on since it was hung where it is. */
    public List<Walked> walked() {
        return numbers().stream().map(n -> new Walked(n, footprints.get(n).cells())).toList();
    }

    /** The number of the sensor the living room goes by. */
    public int followed() {
        return gateway.number();
    }

    @Scheduled(fixedRate = 1000)
    void flush() {
        recorders.values().forEach(Recorder::flush);
        footprints.forEach((n, f) -> {
            if (n != gateway.number()) {
                f.add(gateway.more(n));
            }
        });
    }

    /** Starts a sensor's walked floor over: after it moves, the old one was seen from somewhere else. */
    public void forgetWalked(int number) {
        Footprints f = footprints.get(number);
        if (f != null) {
            f.clear();
            keepWalked();
        }
    }

    @Scheduled(fixedRate = 60_000, initialDelay = 60_000)
    synchronized void keepWalked() {
        if (walkedFile == null || !standby.active()) {
            return;
        }
        saveWalked();
    }

    private synchronized void saveWalked() {
        Map<Integer, Map<Long, Integer>> all = new TreeMap<>();
        footprints.forEach((n, f) -> all.put(n, f.kept()));
        try {
            Path tmp = walkedFile.resolveSibling(walkedFile.getFileName() + ".tmp");
            if (tmp.toAbsolutePath().getParent() != null) {
                Files.createDirectories(tmp.toAbsolutePath().getParent());
            }
            Files.writeString(tmp, JSON.writeValueAsString(all), StandardCharsets.UTF_8);
            Files.move(tmp, walkedFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the walked floor in {}: {}", walkedFile, e.getMessage());
        }
    }

    private synchronized void loadWalked() {
        if (walkedFile == null || !Files.exists(walkedFile)) {
            return;
        }
        try {
            JSON.readValue(Files.readString(walkedFile, StandardCharsets.UTF_8), new TypeReference<Map<Integer, Map<Long, Integer>>>() {
            }).forEach((n, kept) -> {
                if (footprints.containsKey(n)) {
                    footprints.get(n).goOnFrom(kept);
                }
            });
        } catch (IOException | JacksonException e) {
            log.warn("Could not read the walked floor in {}: {}", walkedFile, e.getMessage());
        }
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
        if (walkedFile != null) {
            saveWalked();
        }
    }

    @Override
    public void take() {
        recorders.values().forEach(Recorder::take);
        loadWalked();
    }

    private static Map<Integer, FloorPlan.Room> readRooms(String file) {
        if (file.isBlank() || !Files.exists(Path.of(file))) {
            return Map.of();
        }
        try {
            JsonNode n = JSON.readTree(Files.readString(Path.of(file), StandardCharsets.UTF_8));
            Map<Integer, FloorPlan.Room> read = new TreeMap<>();
            for (Map.Entry<String, JsonNode> e : n.properties()) {
                read.put(Integer.valueOf(e.getKey()), FloorPlan.Room.valueOf(e.getValue().asString("")));
            }
            return read;
        } catch (IOException | JacksonException | IllegalArgumentException e) {
            log.warn("Could not read the sensors' rooms in {}: {}", file, e.getMessage());
            return Map.of();
        }
    }
}
