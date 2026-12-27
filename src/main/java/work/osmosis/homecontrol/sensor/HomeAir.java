package work.osmosis.homecontrol.sensor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import work.osmosis.homecontrol.reflex.FloorPlan;

/**
 * The whole home's air and light, worked out from every sensor. The CO2 is the stuffiest room's: an average would call
 * the home fresh while someone sleeps in a stuffy bedroom, and the stuffiest room is the one to open a window in. The
 * light is the rooms' average. A sensor that is not answering, or has no part to measure it, does not count.
 */
@Service
public class HomeAir {

    /**
     * Now: the stuffiest room's CO2 and which sensor and room that is, and the average light. Null for what no sensor
     * measures; the room is null too for a sensor that has been given none.
     */
    public record Now(Double co2, Integer sensor, FloorPlan.Room room, Double light) {
    }

    /** A chart of the whole home, as {@link History.Series}, and for the CO2 which sensor each point is from. */
    public record Series(long from, long step, Float[] mean, Float[] low, Float[] high, Integer[] sensor) {
    }

    /** One sensor's CO2 now, and the room it is in (null for none yet). */
    public record Level(int sensor, FloorPlan.Room room, double co2) {
    }

    private final MoreSensors sensors;

    public HomeAir(MoreSensors sensors) {
        this.sensors = sensors;
    }

    public Now now() {
        MoreSensors.Entry worst = null;
        double light = 0;
        int lit = 0;
        for (MoreSensors.Entry e : sensors.all()) {
            Sensors.Summary s = e.now();
            if (s == null || !s.online()) {
                continue;
            }
            if (s.co2() != null && (worst == null || s.co2() > worst.now().co2())) {
                worst = e;
            }
            if (s.light() != null) {
                light += s.light();
                lit++;
            }
        }
        return new Now(worst == null ? null : worst.now().co2(), worst == null ? null : worst.number(),
                worst == null ? null : worst.room(), lit == 0 ? null : Math.round(light / lit * 10) / 10.0);
    }

    /** The CO2 of every sensor that answers and measures it, lowest number first. */
    public List<Level> levels() {
        return sensors.all().stream().filter(e -> e.now() != null && e.now().online() && e.now().co2() != null)
                .map(e -> new Level(e.number(), e.room(), e.now().co2())).toList();
    }

    /** The whole home over a span: at each step the stuffiest room's CO2, or the average light of the rooms heard. */
    public Series series(History.Air what, History.Span span) {
        Map<Integer, History.Series> each = new LinkedHashMap<>();
        for (int n : sensors.numbers()) {
            History.Series s = sensors.series(n, what, span);
            if (s != null) {
                each.put(n, s);
            }
        }
        return merge(what, each);
    }

    /** Called after any sensor's reading changes. */
    public void watch(Runnable onReading) {
        sensors.watch(onReading);
    }

    static Series merge(History.Air what, Map<Integer, History.Series> each) {
        if (each.isEmpty()) {
            return null;
        }
        List<History.Series> all = new ArrayList<>(each.values());
        List<Integer> numbers = new ArrayList<>(each.keySet());
        // Read one after another, two may fall either side of a step's edge: they are lined up by their time.
        History.Series base = all.stream().max((a, b) -> Long.compare(a.from(), b.from())).orElseThrow();
        int count = base.mean().length;
        Float[] mean = new Float[count], low = new Float[count], high = new Float[count];
        Integer[] from = new Integer[count];
        for (int i = 0; i < count; i++) {
            float m = 0, l = 0, h = 0;
            int heard = 0;
            for (int k = 0; k < all.size(); k++) {
                History.Series s = all.get(k);
                int j = i + (int) ((base.from() - s.from()) / s.step());
                if (j >= count || s.mean()[j] == null) {
                    continue;
                }
                if (what == History.Air.LIGHT) {
                    m += s.mean()[j];
                    l += s.low()[j];
                    h += s.high()[j];
                } else if (heard == 0 || s.mean()[j] > m) {
                    m = s.mean()[j];
                    l = s.low()[j];
                    h = s.high()[j];
                    from[i] = numbers.get(k);
                }
                heard++;
            }
            if (heard > 0) {
                int of = what == History.Air.LIGHT ? heard : 1;
                mean[i] = m / of;
                low[i] = l / of;
                high[i] = h / of;
            }
        }
        return new Series(base.from(), base.step(), mean, low, high, from);
    }
}
