package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.HomeAir;
import work.osmosis.homecontrol.sensor.MoreSensors;

/** The home's sensors by number, what each says and sees now, its air and light over time, and the room the owner picked for it. */
@RestController
@RequiresPrivilege(Access.VIEW)
public class SensorList {

    private final MoreSensors sensors;
    private final HomeAir air;

    public SensorList(MoreSensors sensors, HomeAir air) {
        this.sensors = sensors;
        this.air = air;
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

    /** What every sensor saw at {@code at} (milliseconds since 1970), then five times a second for up to 30 seconds. */
    @GetMapping("/api/sensors/history/frames")
    public List<MoreSensors.HomeMoment> homeFrames(@RequestParam long at, @RequestParam(defaultValue = "0") int seconds) {
        return sensors.homeMoments(at, seconds);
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
        return recorded(number, sensors.moments(number, at, seconds));
    }

    private static <T> T recorded(int number, T found) {
        if (found == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Nothing is recorded for a sensor " + number);
        }
        return found;
    }

    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/sensors/{number}/room")
    public List<MoreSensors.Entry> room(@PathVariable int number, @RequestBody MoreSensors.Request request) {
        if (!sensors.has(number)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no sensor " + number);
        }
        sensors.setRoom(number, request.room());
        return sensors.all();
    }
}
