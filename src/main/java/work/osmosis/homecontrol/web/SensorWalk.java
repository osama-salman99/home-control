package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import work.osmosis.homecontrol.placement.Walk;

/** The calibration walk, step by step: the owner starts it, says when they stand on each dot, and may skip one or go back. */
@RestController
@RequiresPrivilege(Access.EDIT)
public class SensorWalk {

    private final Walk walk;

    public SensorWalk(Walk walk) {
        this.walk = walk;
    }

    @RequiresPrivilege(Access.VIEW)
    @GetMapping("/api/sensors/walk")
    public Walk.View view() {
        return walk.view();
    }

    @PostMapping("/api/sensors/walk/start")
    public Walk.View start() {
        return walk.start();
    }

    /** On the dot, or with {@code near} as close to it as they can get. */
    @PostMapping("/api/sensors/walk/here")
    public Walk.View here(@RequestParam(defaultValue = "false") boolean near) {
        return walk.here(near);
    }

    @PostMapping("/api/sensors/walk/skip")
    public Walk.View skip() {
        return walk.skip();
    }

    @PostMapping("/api/sensors/walk/back")
    public Walk.View back() {
        return walk.back();
    }

    @PostMapping("/api/sensors/walk/stop")
    public Walk.View stop() {
        return walk.stop();
    }

    @ExceptionHandler(Walk.Refused.class)
    ResponseEntity<Map<String, String>> refused(Walk.Refused e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }
}
