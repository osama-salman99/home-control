package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import work.osmosis.homecontrol.sensor.TestWalk;

/** The test walk: the route to walk, and one line kept for each tap on the way, to score the app against later. */
@RestController
@RequiresPrivilege(Access.EDIT)
public class SensorTestWalk {

    private final TestWalk walk;

    public SensorTestWalk(TestWalk walk) {
        this.walk = walk;
    }

    @RequiresPrivilege(Access.VIEW)
    @GetMapping("/api/test-walk")
    public TestWalk.View view() {
        return walk.view();
    }

    @PostMapping("/api/test-walk/tap")
    public TestWalk.Last tap(@RequestBody TestWalk.Tap tap) {
        return walk.tap(tap);
    }

    /** Takes the last tap back. */
    @PostMapping("/api/test-walk/back")
    public TestWalk.Last back(@RequestBody TestWalk.Tap tap) {
        return walk.back(tap);
    }

    @PostMapping("/api/test-walk/stop")
    public TestWalk.Last stop(@RequestBody TestWalk.Tap tap) {
        return walk.stop(tap);
    }

    @ExceptionHandler(TestWalk.Refused.class)
    ResponseEntity<Map<String, Object>> refused(TestWalk.Refused e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getMessage());
        body.put("taps", e.taps());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }
}
