package work.osmosis.homecontrol.reflex;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Reading;

/**
 * Everyone the home's sensors see, on the home's own floor. Each sensor's tracker gives up to three people as seen
 * from where it hangs; its place ({@link Placements}, set by the calibration walk) turns each into a spot on the
 * floor. The radars see through inner walls and doors, so one person is often held by two sensors at once: two
 * sightings by different sensors within {@link #SAME} of each other are one person, put half way between. Two
 * sightings by the same sensor are always two people, however close. A sensor that is not answering, or that has no
 * place yet, adds nobody.
 */
@Service
public class People {

    /** Two sensors' sightings this close (m) are the same person: about what a calibrated pair differs by, twice over. */
    static final double SAME = 1.0;

    /** One person: where on the floor (m), the area that is in, and the sensors that see them, lowest first. */
    public record Person(double x, double z, FloorPlan.Room room, List<Integer> sensors) {
    }

    private record Sight(int sensor, double x, double z) {
    }

    private final Supplier<List<Integer>> numbers;
    private final IntFunction<Reading> readings;
    private final IntFunction<Placement> places;

    @Autowired
    public People(MoreSensors sensors, Placements placements) {
        this(sensors::numbers, sensors::reading,
                n -> n == sensors.followed() ? placements.current() : placements.others().get(n));
    }

    People(Supplier<List<Integer>> numbers, IntFunction<Reading> readings, IntFunction<Placement> places) {
        this.numbers = numbers;
        this.readings = readings;
        this.places = places;
    }

    /** Everyone seen now, in a steady order: by area, then from the window wall inwards. */
    public List<Person> now() {
        Map<Integer, Reading> seen = new TreeMap<>();
        Map<Integer, Placement> hung = new TreeMap<>();
        for (int n : numbers.get()) {
            seen.put(n, readings.apply(n));
            hung.put(n, places.apply(n));
        }
        return seen(seen, hung);
    }

    /** Everyone in one moment's readings, live or recorded: each sensor's reading and place, by its number. */
    public static List<Person> seen(Map<Integer, Reading> readings, Map<Integer, Placement> places) {
        List<Sight> sights = new ArrayList<>();
        new TreeMap<>(readings).forEach((n, r) -> {
            Placement p = places.get(n);
            if (r == null || !r.online() || r.tracker() == null || p == null) {
                return;
            }
            for (Reading.Target t : r.tracker().targets()) {
                double[] at = p.floor(t.x(), t.y());
                sights.add(new Sight(n, at[0], at[1]));
            }
        });
        return merge(sights);
    }

    /** The area each person is in, by its name and in a steady order, one entry a person. */
    public List<String> areas() {
        return now().stream().map(p -> p.room().name()).sorted().toList();
    }

    /**
     * Sightings into people: the closest two of different sensors are joined first, and a group never takes a second
     * sighting from a sensor it already has one of, so two people one sensor tells apart stay two.
     */
    static List<Person> merge(List<Sight> sights) {
        List<List<Sight>> groups = new ArrayList<>();
        sights.forEach(s -> groups.add(new ArrayList<>(List.of(s))));
        while (true) {
            int bestA = -1, bestB = -1;
            double best = SAME;
            for (int a = 0; a < groups.size(); a++) {
                for (int b = a + 1; b < groups.size(); b++) {
                    double d = apart(groups.get(a), groups.get(b));
                    if (d < best && distinct(groups.get(a), groups.get(b))) {
                        best = d;
                        bestA = a;
                        bestB = b;
                    }
                }
            }
            if (bestA < 0) {
                break;
            }
            groups.get(bestA).addAll(groups.remove(bestB));
        }
        List<Person> out = new ArrayList<>();
        for (List<Sight> g : groups) {
            double[] at = middle(g);
            out.add(new Person(Math.round(at[0] * 100) / 100.0, Math.round(at[1] * 100) / 100.0, FloorPlan.room(at),
                    g.stream().map(Sight::sensor).sorted().toList()));
        }
        out.sort(Comparator.comparing((Person p) -> p.room().ordinal()).thenComparingDouble(Person::z).thenComparingDouble(Person::x));
        return out;
    }

    private static double[] middle(List<Sight> g) {
        return new double[] {g.stream().mapToDouble(Sight::x).average().orElse(0), g.stream().mapToDouble(Sight::z).average().orElse(0)};
    }

    private static double apart(List<Sight> a, List<Sight> b) {
        double[] p = middle(a), q = middle(b);
        return Math.hypot(p[0] - q[0], p[1] - q[1]);
    }

    private static boolean distinct(List<Sight> a, List<Sight> b) {
        return a.stream().noneMatch(s -> b.stream().anyMatch(t -> t.sensor() == s.sensor()));
    }

    /** For the tests: sightings as {sensor, x, z} rows. */
    static List<Person> merge(double[][] rows) {
        List<Sight> sights = new ArrayList<>();
        for (double[] r : rows) {
            sights.add(new Sight((int) r[0], r[1], r[2]));
        }
        return merge(sights);
    }
}
