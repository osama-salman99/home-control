package work.osmosis.homecontrol.sensor;

import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntConsumer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;

/**
 * Every sensor as the feed the app does not go by has it ({@link SensorGateway#beside}), recorded in full like the
 * feed it does go by, in a set of folders of its own: {@code side-<feed>/sensor} beside the record folder for the
 * followed sensor and {@code side-<feed>/sensor-2} and so on for the others, the same layout one level down. So the
 * two feeds can be played back over the same hours and scored against each other, and after a restart this one is
 * worked out again from its own recordings, not from the other's.
 *
 * <p>Nothing here reaches the page or the lights: it is read by {@code SideBySide} only. Kept a month: it is there to
 * decide which feed the app goes by, not to learn from for a year.
 */
@Service
public class OtherFeed implements Handover {

    static final Duration KEEP = Duration.ofDays(30);

    private final SensorGateway gateway;
    private final Map<Integer, Recorder> recorders = new TreeMap<>();
    private final Map<Integer, History> histories = new TreeMap<>();
    private final Path dir;
    /** Where this app recorded the feed it goes by now, while it went by the other one; null when there is one feed. */
    private final Path before;
    private final Standby standby;

    @Autowired
    public OtherFeed(SensorGateway gateway, @Value("${home.sensor.record-dir:}") String recordDir, Standby standby) {
        this(gateway, recordDir.isBlank() ? null : Path.of(recordDir), standby);
    }

    OtherFeed(SensorGateway gateway, Path recordDir, Standby standby) {
        this.gateway = gateway;
        this.standby = standby;
        this.dir = recordDir == null || !gateway.twoFeeds() ? null : folder(recordDir, gateway.drives().other());
        this.before = dir == null ? null : folder(recordDir, gateway.drives());
        if (dir == null) {
            return;
        }
        for (int n : numbers()) {
            Path own = of(dir, n);
            histories.put(n, new History(own, KEEP, Instant::now));
            recorders.put(n, new Recorder(() -> gateway.beside(n), own, KEEP, Instant::now, standby));
        }
        if (standby.active()) {
            recorders.values().forEach(Recorder::take);
        }
        gateway.watchBeside(n -> recorders.get(n).capture());
    }

    /** Where one feed is recorded while the app goes by the other: the followed sensor's folder, the others' beside it. */
    public static Path folder(Path recordDir, Feed feed) {
        Path side = Path.of("side-" + feed.word()).resolve(recordDir.getFileName());
        return recordDir.getParent() == null ? side : recordDir.getParent().resolve(side);
    }

    /** One sensor's folder: the followed sensor's is {@code first}, the others' sit beside it with their number. */
    private Path of(Path first, int number) {
        return number == gateway.number() ? first : first.resolveSibling(first.getFileName() + "-" + number);
    }

    /** Whether there is a second feed at all: not with the pretend sensor. */
    public boolean there() {
        return gateway.twoFeeds();
    }

    /** The feed this is: the one the app does not go by. */
    public Feed feed() {
        return gateway.drives().other();
    }

    /** Every sensor's number, lowest first. */
    public List<Integer> numbers() {
        List<Integer> out = new java.util.ArrayList<>(gateway.more());
        out.add(gateway.number());
        out.sort(null);
        return out;
    }

    /** One sensor as this feed last had it; null while it has said nothing. */
    public Reading reading(int number) {
        return gateway.beside(number);
    }

    /** Called after a sensor's reading by this feed changes, with its number, once it is recorded. */
    public void watch(IntConsumer onReading) {
        gateway.watchBeside(onReading);
    }

    /** One sensor by this feed at {@code at} and then every {@code step} ms, {@code count} times in all ({@link History#sampled}). */
    public List<History.Frame> sampled(int number, long at, int count, long step) {
        History h = histories.get(number);
        return h == null ? List.of() : h.sampled(at, count, step);
    }

    @Scheduled(fixedRate = 1000)
    void flush() {
        recorders.values().forEach(Recorder::flush);
    }

    @Scheduled(fixedRate = 3_600_000, initialDelay = 3_600_000)
    void prune() {
        recorders.values().forEach(Recorder::prune);
        // What was recorded while the feeds were the other way round: nothing writes there now, so nothing else
        // would ever clear it out.
        if (before != null && standby.active()) {
            long cutoff = Instant.now().toEpochMilli() - KEEP.toMillis();
            for (int n : numbers()) {
                Recorder.clearOld(of(before, n), cutoff, null);
            }
        }
    }

    @PreDestroy
    void stop() {
        recorders.values().forEach(Recorder::stop);
    }

    @Override
    public void release() {
        recorders.values().forEach(Recorder::release);
    }

    @Override
    public void take() {
        recorders.values().forEach(Recorder::take);
    }
}
