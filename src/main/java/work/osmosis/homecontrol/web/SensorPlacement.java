package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.sensor.Sensors;

/**
 * Where the sensors hang, for the sensor view to draw them there, and every time the living room's was placed again;
 * the one other site allowed to read the sensor reads it too, to draw the person where they were. The calibration walk
 * ({@link SensorWalk}) is what places them.
 */
@RestController
@RequiresPrivilege(Access.VIEW)
public class SensorPlacement {

    /** The recalibrations the page lists, newest first. */
    static final int SHOWN = 20;

    /**
     * The living room's sensor, since when it hangs there and its recalibrations; the home's other sensors, by number;
     * and when they were last calibrated (null: never).
     */
    public record View(Placement placement, long since, List<Placements.Recalibration> recalibrations, Map<Integer, Placement> others,
                       Long walked) {
    }

    private final Placements placements;

    public SensorPlacement(Placements placements, Sensors sensors) {
        this.placements = placements;
        placements.watch(sensors::forgetFootprints);
    }

    @CrossOrigin(origins = "${home.sensor.shared-with}", allowCredentials = "true")
    @GetMapping("/api/sensor/placement")
    public View placement() {
        Placements.State s = placements.state();
        return new View(s.placement(), s.since(), s.recalibrations().stream().limit(SHOWN).toList(), placements.others(), s.walked());
    }
}
