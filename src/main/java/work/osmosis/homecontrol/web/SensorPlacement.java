package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import work.osmosis.homecontrol.home.Home;
import work.osmosis.homecontrol.placement.Calibrator;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.sensor.Sensors;

/**
 * Where the sensor stands, for the sensor view to draw it there, and every time it placed itself
 * again; the one other site allowed to read the sensor reads it too, to draw the person where they were. The Recalibrate button tells it that it
 * has been moved.
 */
@RestController
@RequiresPrivilege(Access.VIEW)
public class SensorPlacement {

    /** The recalibrations the page lists, newest first. */
    static final int SHOWN = 20;
    /** A press of the button at most this often (ms); it only says the sensor was moved. */
    static final long PRESS_GAP = 5000;

    /**
     * The placement, any move it is placing itself after with the spots it has seen since, the last check and the
     * recalibrations; and where the home's other sensors hang, by number.
     */
    public record View(Placement placement, long since, Placements.Relearn relearn, Calibrator.Progress progress,
                       Placements.Check check, List<Placements.Recalibration> recalibrations,
                       Map<Integer, Placement> others) {
    }

    static final class TooSoon extends RuntimeException {
        TooSoon() {
            super("Recalibrating already; give it a moment");
        }
    }

    private final Placements placements;
    private final Calibrator calibrator;
    private long pressed;

    public SensorPlacement(Placements placements, Calibrator calibrator, Sensors sensors) {
        this.placements = placements;
        this.calibrator = calibrator;
        placements.watch(sensors::forgetFootprints);
    }

    @CrossOrigin(origins = "${home.sensor.shared-with}", allowCredentials = "true")
    @GetMapping("/api/sensor/placement")
    public View placement() {
        Placements.State s = placements.state();
        Map<Integer, Placement> others = Home.get().otherSensors();
        return new View(s.placement(), s.since(), s.relearn(), s.relearn() == null ? null : calibrator.progress(), s.check(),
                s.recalibrations().stream().limit(SHOWN).toList(), others == null ? Map.of() : others);
    }

    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/sensor/recalibrate")
    public View recalibrate() {
        synchronized (this) {
            long now = System.currentTimeMillis();
            if (now - pressed < PRESS_GAP) {
                throw new TooSoon();
            }
            pressed = now;
        }
        calibrator.recalibrate();
        return placement();
    }

    /** It hasn't moved after all: it stays where it stands and stops placing itself. */
    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/sensor/recalibrate/stop")
    public View stop() {
        calibrator.stopRelearning();
        return placement();
    }

    @ExceptionHandler(TooSoon.class)
    ResponseEntity<Map<String, String>> tooSoon(TooSoon e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("error", e.getMessage()));
    }
}
