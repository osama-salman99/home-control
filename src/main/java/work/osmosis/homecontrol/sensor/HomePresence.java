package work.osmosis.homecontrol.sensor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import work.osmosis.homecontrol.reflex.FloorPlan;

/**
 * Whether anyone is home, worked out from every sensor: someone is as soon as any one of them sees a person, in
 * whichever room it hangs. The home is only known to be empty while every sensor answers and none sees anyone: a
 * sensor that is not answering cannot rule out the room it watches.
 */
@Service
public class HomePresence {

    /** Now: whether every sensor answers, and whether any of them sees someone. */
    public record Now(boolean online, boolean present) {
        /** Nobody is home, and every sensor says so. */
        public boolean empty() {
            return online && !present;
        }
    }

    /**
     * One sensor in a few words, for the page's floor plan: its number and room (null for none yet), whether it answers
     * and sees someone, moving or still, and since when it has been quiet (null while it answers, or when that is not known).
     */
    public record Status(int number, FloorPlan.Room room, boolean online, boolean present, boolean still, Instant quietSince) {
    }

    /** Once the sensors have been heard for this long, one that has still said nothing is off rather than about to speak. */
    static final Duration SPOKEN = Duration.ofMinutes(1);

    private final MoreSensors sensors;
    private final Supplier<Instant> clock;
    /** When any sensor was first seen to answer. */
    private Instant heardSince;

    @Autowired
    public HomePresence(MoreSensors sensors) {
        this(sensors, Instant::now);
    }

    HomePresence(MoreSensors sensors, Supplier<Instant> clock) {
        this.sensors = sensors;
        this.clock = clock;
    }

    public Now now() {
        boolean online = true, present = false;
        int heard = 0;
        for (MoreSensors.Entry e : sensors.all()) {
            Sensors.Summary s = e.now();
            if (s == null || !s.online()) {
                online = false;
                continue;
            }
            heard++;
            present |= s.present();
        }
        return new Now(online && heard > 0, present);
    }

    /** Whether any sensor at all answers: with none, nothing is known of the home. */
    public boolean anyOnline() {
        return sensors.all().stream().anyMatch(e -> e.now() != null && e.now().online());
    }

    /** The sensors that do not answer, lowest number first, one that has never said anything too: nobody watches their rooms. */
    public List<Status> silent() {
        return sensors.all().stream().filter(e -> e.now() == null || !e.now().online()).map(e -> status(e, e.now())).toList();
    }

    /**
     * Every sensor in a few words, lowest number first. One that has never said anything is off as well, but only once
     * the others have been heard for {@link #SPOKEN}: just after a start each of them has yet to speak.
     */
    public List<Status> sensors() {
        List<MoreSensors.Entry> all = sensors.all();
        boolean spoken = spoken(all);
        return all.stream().filter(e -> e.now() != null || spoken)
                .map(e -> status(e, e.now())).toList();
    }

    /** As {@link #sensors()}, at the moment of these readings, by number; one with none is left out. */
    List<Status> sensors(Map<Integer, Reading> readings) {
        return sensors.all().stream().filter(e -> readings.get(e.number()) != null)
                .map(e -> {
                    Reading r = readings.get(e.number());
                    return status(e, Sensors.summary(r, r.online() ? null : r.heardAt()));
                }).toList();
    }

    private synchronized boolean spoken(List<MoreSensors.Entry> all) {
        if (heardSince == null && all.stream().anyMatch(e -> e.now() != null && e.now().online())) {
            heardSince = clock.get();
        }
        return heardSince != null && Duration.between(heardSince, clock.get()).compareTo(SPOKEN) >= 0;
    }

    private static Status status(MoreSensors.Entry e, Sensors.Summary s) {
        if (s == null) {
            return new Status(e.number(), e.room(), false, false, false, null);
        }
        return new Status(e.number(), e.room(), s.online(), s.online() && s.present(), s.online() && s.still(),
                s.online() ? null : s.quietSince());
    }

    /** When any sensor saw anyone over the days kept, a letter a minute. */
    public History.Outline outline() {
        return sensors.homeOutline();
    }

    /** Called after any sensor's reading changes. */
    public void watch(Runnable onReading) {
        sensors.watch(onReading);
    }
}
