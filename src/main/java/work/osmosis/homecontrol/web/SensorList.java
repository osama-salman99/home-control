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
import work.osmosis.homecontrol.sensor.MoreSensors;

/** The home's sensors by number, what each says and sees now, its CO2 over time, and the room the owner picked for it. */
@RestController
@RequiresPrivilege(Access.VIEW)
public class SensorList {

    private final MoreSensors sensors;

    public SensorList(MoreSensors sensors) {
        this.sensors = sensors;
    }

    @GetMapping("/api/sensors")
    public List<MoreSensors.Entry> all() {
        return sensors.all();
    }

    @GetMapping("/api/sensors/{number}/co2")
    public History.Series co2(@PathVariable int number, @RequestParam(defaultValue = "1d") String range) {
        return recorded(number, sensors.co2(number, SensorHistory.span(range)));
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
