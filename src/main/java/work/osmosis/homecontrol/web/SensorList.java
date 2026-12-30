package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import work.osmosis.homecontrol.reflex.PastPeople;
import work.osmosis.homecontrol.reflex.People;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.HomeAir;
import work.osmosis.homecontrol.sensor.MoreSensors;

/** The home's sensors by number, what each says and sees now, its air and light over time, and the room it is in. */
@RestController
@RequiresPrivilege(Access.VIEW)
public class SensorList {

    /** What every sensor saw at one moment, and who was at home then by all of them together, each person once. */
    public record HomeThen(long at, List<MoreSensors.Live> sensors, List<SensorEvents.Who> people) {
    }

    private final MoreSensors sensors;
    private final HomeAir air;
    private final PastPeople past;
    private final RecordedMoments recorded;

    SensorList(MoreSensors sensors, HomeAir air, PastPeople past, RecordedMoments recorded) {
        this.sensors = sensors;
        this.air = air;
        this.past = past;
        this.recorded = recorded;
    }

    @GetMapping("/api/sensors")
    public List<MoreSensors.Entry> all() {
        return sensors.all();
    }

    /**
     * The whole home's CO2 level ({@code co2}, the stuffiest room's) or light ({@code light}, the rooms' average) over
     * the last hour ({@code 1h}), day ({@code 1d}) or week ({@code 7d}), for a chart.
     */
    @GetMapping("/api/sensors/air")
    public HomeAir.Series air(@RequestParam(defaultValue = "co2") String what, @RequestParam(defaultValue = "1d") String range) {
        return air.series(SensorHistory.what(what), SensorHistory.span(range));
    }

    /** One sensor's own, likewise. */
    @GetMapping("/api/sensors/{number}/air")
    public History.Series air(@PathVariable int number, @RequestParam(defaultValue = "co2") String what,
                              @RequestParam(defaultValue = "1d") String range) {
        return recorded(number, sensors.series(number, SensorHistory.what(what), SensorHistory.span(range)));
    }

    /** When any sensor saw anyone, one letter a minute for the days kept, as {@code /api/sensor/history}. */
    @GetMapping("/api/sensors/history")
    public History.Outline home() {
        return sensors.homeOutline();
    }

    /**
     * What every sensor saw at {@code at} (milliseconds since 1970), then five times a second for up to 30 seconds, and
     * who was at home at each of those moments, with what went before taken into account ({@link PastPeople}).
     */
    @GetMapping("/api/sensors/history/frames")
    public List<HomeThen> homeFrames(@RequestParam long at, @RequestParam(defaultValue = "0") int seconds) {
        recorded.check(at);
        List<MoreSensors.HomeMoment> seen = sensors.homeMoments(at, seconds);
        if (seen.isEmpty()) {
            return List.of();
        }
        TreeMap<Long, List<People.Person>> who = new TreeMap<>();
        past.frames(seen.getFirst().at(), Math.clamp(seconds, 0, History.MAX_SECONDS)).forEach(t -> who.put(t.at(), t.people()));
        return seen.stream().map(m -> {
            Map.Entry<Long, List<People.Person>> then = who.floorEntry(m.at() + History.FRAME_MS / 2);
            return new HomeThen(m.at(), m.sensors(), SensorEvents.Who.of(then == null ? List.<People.Person>of() : then.getValue()));
        }).toList();
    }

    /** The squares of floor each sensor has seen people on since the app started, and for how long. */
    @GetMapping("/api/sensors/footprints")
    public List<MoreSensors.Walked> footprints() {
        return sensors.walked();
    }

    /** One letter a minute for the days kept, as {@code /api/sensor/history} gives for the first sensor. */
    @GetMapping("/api/sensors/{number}/history")
    public History.Outline history(@PathVariable int number) {
        return recorded(number, sensors.outline(number));
    }

    /** What it saw at {@code at} (milliseconds since 1970), then five times a second for up to 30 seconds. */
    @GetMapping("/api/sensors/{number}/history/frames")
    public List<MoreSensors.Moment> frames(@PathVariable int number, @RequestParam long at, @RequestParam(defaultValue = "0") int seconds) {
        recorded(number, sensors.outline(number));
        recorded.check(at);
        return recorded(number, sensors.moments(number, at, seconds));
    }

    private static <T> T recorded(int number, T found) {
        if (found == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Nothing is recorded for a sensor " + number);
        }
        return found;
    }
}
