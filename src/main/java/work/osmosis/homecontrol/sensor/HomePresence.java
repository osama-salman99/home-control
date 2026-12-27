package work.osmosis.homecontrol.sensor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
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
     * and sees someone, moving or still, and since when it has been quiet (null while it answers).
     */
    public record Status(int number, FloorPlan.Room room, boolean online, boolean present, boolean still, Instant quietSince) {
    }

    private final MoreSensors sensors;

    public HomePresence(MoreSensors sensors) {
        this.sensors = sensors;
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

    /** Every sensor in a few words, lowest number first; one that has never said anything is left out. */
    public List<Status> sensors() {
        return sensors.all().stream().filter(e -> e.now() != null)
                .map(e -> status(e, e.now())).toList();
    }

    /** As {@link #sensors()}, at the moment of these readings, by number; one with none is left out. */
    List<Status> sensors(Map<Integer, Reading> readings) {
        return sensors.all().stream().filter(e -> readings.get(e.number()) != null)
                .map(e -> status(e, Sensors.summary(readings.get(e.number())))).toList();
    }

    private static Status status(MoreSensors.Entry e, Sensors.Summary s) {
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
