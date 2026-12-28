package work.osmosis.homecontrol.sensor;

import java.time.Instant;
import java.util.function.Supplier;

/**
 * Since when a sensor that does not answer has been quiet. The recordings know better than the sensor's own readings,
 * which begin anew at every start of the app: they are asked once per silence, as reading them takes a moment.
 */
final class QuietSince {

    private final Supplier<Instant> lastLive;
    private Instant recorded;
    private boolean asked;

    QuietSince(Supplier<Instant> lastLive) {
        this.lastLive = lastLive;
    }

    /** Null while it answers, and for one that has never said anything. */
    synchronized Instant of(Reading r) {
        if (r == null) {
            return null;
        }
        if (r.online()) {
            asked = false;
            return null;
        }
        if (!asked) {
            recorded = lastLive.get();
            asked = true;
        }
        Instant own = r.heardAt();
        return recorded == null || own != null && own.isBefore(recorded) ? own : recorded;
    }
}
