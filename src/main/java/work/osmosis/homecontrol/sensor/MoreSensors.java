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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
 * All the home's sensors by number, and the room each one is in. Number 1 is the one the lights rule follows; the
 * others ({@link SensorGateway#more()}) are only recorded and shown. The room is a label the owner picks on the page:
 * it switches nothing and moves nothing.
 *
 * <p>Each further sensor is recorded like the first ({@link Recorder}), in a folder of its own beside the first one's:
 * {@code <record-dir>-2}, {@code <record-dir>-3}.
 */
@Service
public class MoreSensors implements Handover {

    private static final Logger log = LoggerFactory.getLogger(MoreSensors.class);

    /** One sensor for the page: its number, the room picked for it (null for none yet) and what it says now. */
    public record Entry(int number, FloorPlan.Room room, Sensors.Summary now) {
    }

    /** The room to give a sensor; null takes the label off. */
    public record Request(FloorPlan.Room room) {
    }

    private final SensorGateway gateway;
    private final Sensors first;
    private final Path file;
    private final Map<Integer, Recorder> recorders = new TreeMap<>();
    private final Map<Integer, FloorPlan.Room> rooms = new TreeMap<>();
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public MoreSensors(SensorGateway gateway, Sensors first, @Value("${home.sensor.rooms-file:}") String file,
                       @Value("${home.sensor.record-dir:}") String recordDir,
                       @Value("${home.sensor.record-keep-days:365}") int keepDays, Standby standby) {
        this.gateway = gateway;
        this.first = first;
        this.file = file.isBlank() ? null : Path.of(file);
        if (!recordDir.isBlank()) {
            Path dir = Path.of(recordDir);
            for (int n : gateway.more()) {
                recorders.put(n, new Recorder(() -> gateway.more(n), dir.resolveSibling(dir.getFileName() + "-" + n),
                        Duration.ofDays(keepDays), Instant::now, standby));
            }
            if (standby.active()) {
                recorders.values().forEach(Recorder::take);
            }
            gateway.watchMore(n -> recorders.get(n).capture());
        }
        load();
    }

    /** Every sensor, the first one first. */
    public synchronized List<Entry> all() {
        List<Entry> out = new ArrayList<>();
        out.add(new Entry(1, rooms.get(1), first.summary()));
        for (int n : gateway.more()) {
            out.add(new Entry(n, rooms.get(n), Sensors.summary(gateway.more(n))));
        }
        return out;
    }

    /** Whether the home has a sensor with this number. */
    public boolean has(int number) {
        return number == 1 || gateway.more().contains(number);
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
