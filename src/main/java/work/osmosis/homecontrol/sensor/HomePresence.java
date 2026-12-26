package work.osmosis.homecontrol.sensor;

import org.springframework.stereotype.Service;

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

    /** When any sensor saw anyone over the days kept, a letter a minute. */
    public History.Outline outline() {
        return sensors.homeOutline();
    }

    /** Called after any sensor's reading changes. */
    public void watch(Runnable onReading) {
        sensors.watch(onReading);
    }
}
