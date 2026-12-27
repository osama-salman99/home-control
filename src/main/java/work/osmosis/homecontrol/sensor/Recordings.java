package work.osmosis.homecontrol.sensor;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * What each of the home's sensors said at a past moment, in full, from its own recording: the followed one's in
 * {@code <record-dir>}, each other one's in the folder beside it that {@link MoreSensors} records it in.
 */
@Service
public class Recordings {

    private final Map<Integer, History> histories = new TreeMap<>();

    public Recordings(SensorGateway gateway, History followed, @Value("${home.sensor.record-dir:}") String recordDir,
                      @Value("${home.sensor.keep-days:7}") int keepDays) {
        histories.put(gateway.number(), followed);
        for (int n : gateway.more()) {
            Path dir = recordDir.isBlank() ? null : Path.of(recordDir);
            histories.put(n, new History(dir == null ? null : dir.resolveSibling(dir.getFileName() + "-" + n),
                    Duration.ofDays(keepDays), Instant::now));
        }
    }

    /** One sensor's reading at {@code at} (ms since 1970); null when nothing was recorded then. */
    public Reading at(int number, long at) {
        History h = histories.get(number);
        List<History.Frame> f = h == null ? List.of() : h.frames(at, 0);
        return f.isEmpty() ? null : f.getFirst().reading();
    }

    /** One sensor at {@code at} and then every {@code step} ms, {@code count} times in all ({@link History#sampled}). */
    public List<History.Frame> sampled(int number, long at, int count, long step) {
        History h = histories.get(number);
        return h == null ? List.of() : h.sampled(at, count, step);
    }

    /** Every sensor's reading at {@code at}, by number; null for one nothing was recorded of then. */
    public Map<Integer, Reading> at(long at) {
        Map<Integer, Reading> out = new TreeMap<>();
        histories.keySet().forEach(n -> out.put(n, at(n, at)));
        return out;
    }
}
