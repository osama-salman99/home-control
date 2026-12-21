package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import work.osmosis.homecontrol.lights.TurnMeasure;

/** Starts a timing of the lights (every light switches off and on many times) and shows its results; owner only. */
@RestController
@RequiresPrivilege(Access.EDIT)
public class MeasureController {

    private final TurnMeasure measure;

    public MeasureController(TurnMeasure measure) {
        this.measure = measure;
    }

    @GetMapping("/api/measure/turns")
    public TurnMeasure.Status status() {
        return measure.status();
    }

    @PostMapping("/api/measure/turns")
    public TurnMeasure.Status start(@RequestBody TurnMeasure.Request request) {
        if (!measure.start(request)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Already measuring, or the lights cannot be set");
        }
        return measure.status();
    }
}
