package work.osmosis.homecontrol.reflex;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.Reading;

/**
 * Who is where in the home, worked out again from the recordings by the very rules that work it out live. Everything {@link People}
 * and {@link Presence} know comes from what the sensors said and what was answered, so after a restart it is all there again.
 */
final class PastRooms {

    /** How far back (ms) it begins: past a night's sleep, as someone lying still may not have been seen since they lay down. */
    static final long RUN_UP = 43_200_000;
    /**
     * Up to how long before its end (ms) one look a second will do. From there on it looks as often as the recordings allow: past
     * the longest a room is kept without a new sign ({@link Presence#STAYS_MAX}).
     */
    static final long CLOSE = 9_000_000, FAR_STEP = 1000;
    /** How many looks at each sensor's recording are held in memory at once. */
    private static final int PIECE = 1500;

    /** What was recorded, and where the sensors hung. */
    interface Records {
        /** One sensor at {@code at}, then every {@code step} ms, {@code count} times in all. */
        List<History.Frame> sampled(int number, long at, int count, long step);

        Placement placement(int number, long at);

        List<Integer> numbers();

        Integer in(FloorPlan.Room room);
    }

    /** Someone said they were in a room, or in none of them, at a moment (ms since 1970). */
    record Told(long at, FloorPlan.Room room) {
    }

    private final Records records;
    private final List<Told> told;
    private final Map<Integer, Reading> readings = new HashMap<>();
    private final List<IntConsumer> listeners = new ArrayList<>();
    private final long close;
    private int answered;
    private long now, next, heard;
    final People people;
    final Presence presence;

    /** To go through what was recorded from {@link #RUN_UP} before {@code to} (ms since 1970). */
    PastRooms(Records records, List<Told> told, long to) {
        this(records, told, to - RUN_UP, to - CLOSE);
    }

    /** From {@code from}, and from {@code close} as often as the recordings allow. */
    PastRooms(Records records, List<Told> told, long from, long close) {
        this.records = records;
        this.close = close;
        this.told = told.stream().filter(t -> t.at() >= from).sorted(java.util.Comparator.comparingLong(Told::at)).toList();
        now = next = from;
        people = new People(records::numbers, readings::get, n -> records.placement(n, now));
        presence = new Presence(new Presence.Eyes() {
            @Override
            public List<Integer> numbers() {
                return records.numbers();
            }

            @Override
            public Reading reading(int number) {
                return readings.get(number);
            }

            @Override
            public Placement placement(int number) {
                return records.placement(number, now);
            }

            @Override
            public Integer in(FloorPlan.Room room) {
                return records.in(room);
            }

            @Override
            public void watch(IntConsumer onReading) {
                listeners.add(onReading);
            }
        }, people, new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(now);
            }
        });
    }

    /** Goes on through what was recorded up to {@code until} (ms since 1970). */
    void through(long until) {
        while (next <= until) {
            long step = next < close ? FAR_STEP : History.FRAME_MS;
            int count = (int) Math.min(PIECE, ((next < close ? Math.min(until, close) : until) - next) / step + 1);
            Map<Integer, List<History.Frame>> piece = new HashMap<>();
            for (int n : records.numbers()) {
                List<History.Frame> f = records.sampled(n, next, count, step);
                // An hour's file that was just being compressed is found under its new name the second time.
                piece.put(n, f.stream().allMatch(x -> x.reading() == null) ? records.sampled(n, next, count, step) : f);
            }
            for (int i = 0; i < count; i++) {
                look(piece, i);
                next += step;
            }
        }
    }

    private void look(Map<Integer, List<History.Frame>> piece, int i) {
        now = next;
        boolean news = false;
        for (Map.Entry<Integer, List<History.Frame>> e : piece.entrySet()) {
            Reading r = i < e.getValue().size() ? e.getValue().get(i).reading() : null, was = readings.put(e.getKey(), r);
            if (r != null && r.heardAt() != null && (was == null || !r.heardAt().equals(was.heardAt()))) {
                heard = Math.max(heard, r.heardAt().toEpochMilli());
                news = true;
                listeners.forEach(l -> l.accept(e.getKey()));
            }
        }
        if (!news) {
            presence.look();
        }
        while (answered < told.size() && told.get(answered).at() <= now) {
            presence.told(told.get(answered++).room());
        }
    }

    /** How many answers it was given. */
    int answers() {
        return told.size();
    }

    /** Up to when it has gone through (ms since 1970), and when any sensor was last heard; 0 for never. */
    long reached() {
        return next;
    }

    long heard() {
        return heard;
    }
}
