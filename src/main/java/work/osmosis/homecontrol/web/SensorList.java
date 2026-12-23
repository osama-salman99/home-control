package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import work.osmosis.homecontrol.sensor.MoreSensors;

/** The home's sensors by number, what each says now, and the room the owner picked for it. */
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
