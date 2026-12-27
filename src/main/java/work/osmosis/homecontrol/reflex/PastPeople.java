package work.osmosis.homecontrol.reflex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.Recordings;

/**
 * {@link People} at a past moment, from what each sensor's recording says of it. Who is there, and how they are, takes what
 * went before: someone asleep may not have been seen for twenty minutes. So the recordings are gone through from {@link #RUN_UP}
 * earlier, a look every {@link #STEP} at first and as many as live towards the end. What was known from longer ago is not known here.
 */
@Service
public class PastPeople {

    /** How long before the moment to begin (ms), and how far apart (ms) the looks are until the last {@link #CLOSE} ms of it. */
    static final long RUN_UP = 1_800_000, STEP = 1000, CLOSE = 60_000;

    /** The home at one moment: who was there, what each sensor said (null: nothing) and where each hung. */
    public record Then(long at, List<People.Person> people, Map<Integer, Reading> readings, Map<Integer, Placement> places) {
    }

    private final Recordings recordings;
    private final MoreSensors sensors;
    private final Placements placements;

    public PastPeople(Recordings recordings, MoreSensors sensors, Placements placements) {
        this.recordings = recordings;
        this.sensors = sensors;
        this.placements = placements;
    }

    /** Everyone there at {@code at} (ms since 1970). */
    public List<People.Person> at(long at) {
        List<Then> then = frames(at, 0);
        return then.isEmpty() ? List.of() : then.getFirst().people();
    }

    /**
     * The home at {@code at} and then five times a second for {@code seconds}, up to now. The living room's sensor is taken
     * to have hung where it did then; of the others only where they hang now is known.
     */
    public List<Then> frames(long at, int seconds) {
        List<Then> out = new ArrayList<>();
        goThrough(at, seconds, out);
        return out;
    }

    /** What is known at {@code at} from the recordings, to go on from ({@link People#goOnFrom}). */
    People until(long at) {
        return goThrough(at, 0, new ArrayList<>());
    }

    private People goThrough(long at, int seconds, List<Then> out) {
        int far = (int) ((RUN_UP - CLOSE) / STEP), close = (int) (CLOSE / History.FRAME_MS);
        int all = close + 1 + (int) (seconds * 1000L / History.FRAME_MS);
        Map<Integer, List<History.Frame>> before = new HashMap<>(), last = new HashMap<>();
        for (int n : sensors.numbers()) {
            before.put(n, recordings.sampled(n, at - RUN_UP, far, STEP));
            last.put(n, recordings.sampled(n, at - CLOSE, all, History.FRAME_MS));
        }
        Map<Integer, Reading> readings = new HashMap<>();
        Map<Integer, Placement> places = new HashMap<>(placements.others());
        People people = new People(sensors::numbers, readings::get, places::get);
        long now = System.currentTimeMillis();
        for (int i = 0; i < far; i++) {
            look(before, i, at - RUN_UP + i * STEP, people, readings, places);
        }
        for (int i = 0; i < all && at - CLOSE + i * History.FRAME_MS <= now; i++) {
            long t = at - CLOSE + i * History.FRAME_MS;
            look(last, i, t, people, readings, places);
            if (i >= close) {
                out.add(new Then(t, people.now(), new HashMap<>(readings), new HashMap<>(places)));
            }
        }
        return people;
    }

    private void look(Map<Integer, List<History.Frame>> from, int i, long t, People people, Map<Integer, Reading> readings,
                      Map<Integer, Placement> places) {
        from.forEach((n, f) -> readings.put(n, i < f.size() ? f.get(i).reading() : null));
        places.put(sensors.followed(), placements.at(t));
        people.look();
    }
}
