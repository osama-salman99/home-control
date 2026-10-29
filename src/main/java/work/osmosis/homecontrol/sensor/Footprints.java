package work.osmosis.homecontrol.sensor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Where people have been, as seen by the tracker: seconds spent in each square of floor. The radar cannot see
 * walls or furniture, but over a day the squares people stood and walked on draw the free floor of the room,
 * and its edges are where the walls and the furniture are. Kept in memory only, so a restart starts over.
 */
public final class Footprints {

    /** The side of one square, in metres. */
    public static final double CELL = 0.2;
    /** Enough for a busy month in one square; past it a square just stays full. */
    private static final int FULL = 60 * 60 * 24 * 30;

    /** One square: its centre, and the seconds spent there. */
    public record Cell(double x, double y, int seconds) {
    }

    private final Map<Long, Integer> seconds = new HashMap<>();

    /** Adds one second for each person the reading has. */
    public synchronized void add(Reading r) {
        if (r == null || !r.online()) {
            return;
        }
        for (Reading.Target t : r.tracker().targets()) {
            long key = ((long) (int) Math.floor(t.x() / CELL) << 32) | ((int) Math.floor(t.y() / CELL) & 0xffffffffL);
            seconds.merge(key, 1, (a, b) -> Math.min(FULL, a + b));
        }
    }

    public synchronized void clear() {
        seconds.clear();
    }

    public synchronized List<Cell> cells() {
        List<Cell> list = new ArrayList<>(seconds.size());
        seconds.forEach((k, s) -> list.add(new Cell(((int) (k >> 32) + 0.5) * CELL, ((int) (long) k + 0.5) * CELL, s)));
        return list;
    }
}
