package work.osmosis.homecontrol.reflex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import work.osmosis.homecontrol.sensor.Reading;

/**
 * Keeps one tracker's targets from creeping away from whoever they are. Someone standing still close to a sensor, beside a
 * wall that throws the radar back, is slowly put further and further off: measured, from 1.9 to 5 m in 40 seconds, through
 * two walls, while the tracker itself gave them no speed at all and the range radar beside it felt them where they stood.
 * The direction stays about right. The same happens to someone who lies down: from 2 to 4 m in 2 seconds, through the wall.
 *
 * <p>So a target that gets further away without ever having a speed is held on its line, {@link #SLACK} from where it was,
 * for as long as the range radar feels someone there. Whoever really walks off has a speed for longer than a stray
 * reading, and is let go.
 * It goes by one sensor's readings in the order they came; the same one twice changes nothing.
 */
final class Creep {

    /** From this speed on (m/s) a target walks away from the sensor, once it has had it for so long (ms): one that crept had it for two readings at most. */
    static final double WALKS = 0.3;
    static final long GOES = 400;
    /** How much further off (m) than it was a target may get without a speed: a position wanders a few decimetres. */
    static final double SLACK = 0.5;
    /** Up to how far (m) from the sensor the range radar can tell someone standing there from whatever else is about. */
    static final double CLOSE = 3.0;
    /** How strongly (percent) the range radar feels someone who stands that close, and how long (ms) one such moment counts. */
    static final int FELT = 60;
    /** How strongly it feels them move, and how near (m) to where they were: it takes seconds to feel someone who just went still. */
    static final int STIRS = 50;
    static final double THERE = 1.0;
    static final long FELT_FOR = 3000;
    /** A target that jumps this far (m) between two readings is another one in the same slot. */
    static final double OTHER = 1.0;

    /** One slot's target: where the tracker has it, and how far off it was when it last walked, or the nearest since. */
    private static final class Held {
        double x, y, from;
        long felt = Long.MIN_VALUE;
        /** Since when it has walked away, or -1. */
        long goes = -1;
    }

    private final Map<Integer, Held> slots = new HashMap<>();

    /** The reading with every target that crept away put back; {@code t} is when its tracker measured it (ms). */
    synchronized Reading of(Reading r, long t) {
        if (r.tracker() == null || r.range() == null || r.range().stillGates() == null || r.range().gate() <= 0) {
            slots.clear();
            return r;
        }
        List<Reading.Target> out = new ArrayList<>();
        boolean changed = false;
        slots.keySet().removeIf(n -> r.tracker().targets().stream().noneMatch(g -> g.n() == n));
        for (Reading.Target g : r.tracker().targets()) {
            if (g.x() == 0 || g.y() == 0) {
                // Half a position: the other half is on its way.
                out.add(g);
                continue;
            }
            double far = Math.hypot(g.x(), g.y());
            Held h = slots.get(g.n());
            if (h == null || Math.hypot(g.x() - h.x, g.y() - h.y) > OTHER) {
                h = new Held();
                h.from = far;
                slots.put(g.n(), h);
            }
            h.x = g.x();
            h.y = g.y();
            if (g.speed() < WALKS) {
                h.goes = -1;
            } else if (h.goes < 0) {
                h.goes = t;
            }
            h.from = h.goes >= 0 && t - h.goes >= GOES ? far : Math.min(h.from, far);
            if (h.from <= CLOSE && felt(r.range(), h.from)) {
                h.felt = t;
            }
            double most = h.from + SLACK;
            if (far > most && h.felt != Long.MIN_VALUE && t - h.felt <= FELT_FOR) {
                out.add(new Reading.Target(g.n(), g.x() * most / far, g.y() * most / far, g.speed(), g.resolution()));
                changed = true;
            } else {
                out.add(g);
            }
        }
        return changed ? new Reading(r.online(), r.heardAt(), new Reading.Tracker(r.tracker().presence(), r.tracker().moving(),
                r.tracker().still(), List.copyOf(out)), r.range(), r.air(), r.late(), r.measuredAt()) : r;
    }

    /** Whether the range radar feels someone about this far off, moving, or still past the gates that always feel something. */
    private static boolean felt(Reading.Range range, double far) {
        if (range.movingDistance() != null && range.moveEnergy() != null && range.moveEnergy() >= STIRS
                && Math.abs(range.movingDistance() - far) <= THERE) {
            return true;
        }
        int gate = (int) (far / range.gate());
        for (int i = Math.max(Presence.FIRST_GATE, gate - 1); i <= gate + 1 && i < range.stillGates().size(); i++) {
            Integer e = range.stillGates().get(i);
            if (e != null && e >= FELT) {
                return true;
            }
        }
        return false;
    }
}
