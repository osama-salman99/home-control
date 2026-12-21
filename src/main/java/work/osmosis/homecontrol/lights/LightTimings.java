package work.osmosis.homecontrol.lights;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import jakarta.annotation.PreDestroy;
import tools.jackson.databind.ObjectMapper;

/**
 * How long each order to the lights took, one JSON line each, to study later: when it reached the app, how long its
 * first steps took, when it was sent, and when Zigbee2MQTT said it had reached the bulbs. Recording only puts the
 * line in a queue; a thread of its own writes it, so no order ever waits on the disk, and a full queue drops lines
 * rather than slow anything down. The file is renamed to {@code .old} once it passes {@link #MAX_BYTES}, so it
 * holds months of use and never grows without end.
 */
@Component
public class LightTimings {

    private static final Logger log = LoggerFactory.getLogger(LightTimings.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final long MAX_BYTES = 20L * 1024 * 1024;
    private static final int QUEUE = 2000;

    private final Path file;
    private final BlockingQueue<Map<String, Object>> queue = new ArrayBlockingQueue<>(QUEUE);
    private final AtomicLong dropped = new AtomicLong();
    private final Thread writer;
    private volatile boolean running = true;

    @Autowired
    public LightTimings(@Value("${home.lights.timings-file:}") String file) {
        this(file.isBlank() ? null : Path.of(file));
    }

    /** With no file nothing is kept. */
    public LightTimings(Path file) {
        this.file = file;
        if (file == null) {
            writer = null;
            return;
        }
        writer = new Thread(this::run, "light-timings");
        writer.setDaemon(true);
        writer.start();
    }

    /** Keeps {@code line} (its values plain numbers, words or lists of them) without waiting. */
    public void record(Map<String, Object> line) {
        if (writer != null && !queue.offer(line)) {
            dropped.incrementAndGet();
        }
    }

    private void run() {
        List<Map<String, Object>> batch = new ArrayList<>();
        while (running || !queue.isEmpty()) {
            try {
                Map<String, Object> first = queue.poll(1, TimeUnit.SECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                queue.drainTo(batch);
                write(batch);
                batch.clear();
            } catch (InterruptedException e) {
                running = false;
            }
        }
    }

    private void write(List<Map<String, Object>> batch) {
        try {
            StringBuilder sb = new StringBuilder();
            for (Map<String, Object> line : batch) {
                sb.append(JSON.writeValueAsString(line)).append('\n');
            }
            long lost = dropped.getAndSet(0);
            if (lost > 0) {
                sb.append("{\"dropped\":").append(lost).append("}\n");
            }
            Path dir = file.toAbsolutePath().getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            if (Files.exists(file) && Files.size(file) > MAX_BYTES) {
                Files.move(file, file.resolveSibling(file.getFileName() + ".old"), StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(file, sb, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not keep the lights' timings in {}: {}", file, e.getMessage());
        }
    }

    /** Writes what is still queued, then stops. */
    @PreDestroy
    void stop() {
        running = false;
        if (writer != null) {
            try {
                writer.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
