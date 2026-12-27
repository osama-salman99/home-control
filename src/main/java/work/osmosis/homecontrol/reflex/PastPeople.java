package work.osmosis.homecontrol.reflex;

import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Reading;

/** {@link People} at a past moment, from what each sensor's recording says of it. */
@Service
public class PastPeople {

    private final MoreSensors sensors;
    private final Placements placements;

    public PastPeople(MoreSensors sensors, Placements placements) {
        this.sensors = sensors;
        this.placements = placements;
    }

    /**
     * Everyone the readings of {@code at} hold, on the floor. The living room's sensor is taken to have hung where it
     * did then; of the others only where they hang now is known.
     */
    public List<People.Person> at(long at, Map<Integer, Reading> readings) {
        return new People(() -> List.copyOf(readings.keySet()), readings::get,
                n -> n == sensors.followed() ? placements.at(at) : placements.others().get(n)).now();
    }
}
