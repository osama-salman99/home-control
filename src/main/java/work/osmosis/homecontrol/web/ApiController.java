package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import work.osmosis.homecontrol.energy.Energy;
import work.osmosis.homecontrol.lights.LightLog;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.lights.SceneUse;
import work.osmosis.homecontrol.lights.Scenes;
import work.osmosis.homecontrol.notify.AirAlert;
import work.osmosis.homecontrol.reflex.Daylight;
import work.osmosis.homecontrol.reflex.Labels;
import work.osmosis.homecontrol.reflex.Occupancy;
import work.osmosis.homecontrol.notify.LeftOnAlert;
import work.osmosis.homecontrol.notify.WhereAsk;
import work.osmosis.homecontrol.reflex.Reflex;
import work.osmosis.homecontrol.sensor.Feedback;
import work.osmosis.homecontrol.laundry.Laundry;
import work.osmosis.homecontrol.laundry.Machine;
import work.osmosis.homecontrol.speaker.Speaker;
import work.osmosis.homecontrol.speaker.Speakers;

// Seeing anything here but the lights needs the whole house; the lights and the settings say otherwise below.
@RestController
@RequiresPrivilege(Access.VIEW)
public class ApiController {

    private final Lights lights;
    private final Energy energy;
    private final Speakers speakers;
    private final Reflex reflex;
    private final Feedback feedback;
    private final AirAlert air;
    private final LeftOnAlert leftOn;
    private final LightLog history;
    private final Daylight daylight;
    private final Labels labels;
    private final Occupancy occupancy;
    private final WhereAsk whereAsk;
    private final Access access;
    private final Laundry laundry;
    private final SceneUse used;

    public ApiController(Lights lights, Energy energy, Speakers speakers, Reflex reflex, Feedback feedback, AirAlert air,
                         LeftOnAlert leftOn, LightLog history, Daylight daylight, Labels labels,
                         Occupancy occupancy, WhereAsk whereAsk, Access access, Laundry laundry, SceneUse used) {
        this.used = used;
        this.laundry = laundry;
        this.access = access;
        this.whereAsk = whereAsk;
        this.labels = labels;
        this.occupancy = occupancy;
        this.history = history;
        this.daylight = daylight;
        this.lights = lights;
        this.energy = energy;
        this.speakers = speakers;
        this.reflex = reflex;
        this.feedback = feedback;
        this.air = air;
        this.leftOn = leftOn;
    }

    @RequiresPrivilege(Access.ANY)
    @GetMapping("/api/csrf")
    public Map<String, String> csrf(CsrfToken token) {
        return Map.of("headerName", token.getHeaderName(), "token", token.getToken());
    }

    @RequiresPrivilege({Access.LIGHTS, Access.VIEW})
    @GetMapping("/api/house")
    public Lights.View house() {
        return lights.view();
    }

    @RequiresPrivilege({Access.LIGHTS, Access.VIEW})
    @GetMapping("/api/scenes")
    public List<Scenes.Scene> scenes() {
        return Scenes.ALL;
    }

    /**
     * The five scenes each room, each bulb in no room and the whole home were given most from the page, most used
     * first: what the round menu under a held room offers. It names only what the house itself shows the person
     * asking, so nobody learns of a room here that they do not already see and switch.
     */
    @RequiresPrivilege({Access.LIGHTS, Access.VIEW})
    @GetMapping("/api/scenes/used")
    public Map<String, List<String>> scenesUsed() {
        Lights.View house = lights.view();
        List<String> names = new ArrayList<>(List.of(SceneUse.WHOLE));
        Set<String> inRoom = new HashSet<>();
        for (Room room : house.rooms()) {
            names.add(room.name());
            inRoom.addAll(room.lights());
        }
        house.lights().stream().map(l -> l.name()).filter(n -> !inRoom.contains(n)).forEach(names::add);
        return used.top(names);
    }

    @GetMapping("/api/energy")
    public Energy.Report energy() {
        return energy.report();
    }

    /** The speaker, or nothing at all while the Pi has never reported one. */
    @GetMapping("/api/speaker")
    public ResponseEntity<Speaker> speaker() {
        Speaker s = speakers.speaker();
        return s == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(s);
    }

    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/speaker")
    public Map<String, Boolean> speaker(@RequestBody Speakers.Request request) {
        speakers.apply(request);
        return Map.of("sent", true);
    }

    /** The washer and the dryer, washer first; empty until the Pi's laundry bridge has reported them. */
    @GetMapping("/api/laundry")
    public List<Machine> laundry() {
        return laundry.machines();
    }

    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/laundry/{id}")
    public Map<String, Boolean> laundry(@PathVariable String id, @RequestBody Laundry.Request request) {
        laundry.apply(id, request);
        return Map.of("sent", true);
    }

    /** The lights rule: whether the living room follows the sensor, and what it takes the room to be. */
    @GetMapping("/api/reflex")
    public Reflex.State reflex() {
        return reflex.state();
    }

    /** The moments when it is known whether someone was in a room: how many of each kind, and the latest. */
    @GetMapping("/api/labels")
    public Labels.Summary labels() {
        return labels.summary();
    }

    /** The shadow model: what it learned from, how much of that it gets right, and what it guesses now. */
    @GetMapping("/api/occupancy")
    public Occupancy.State occupancy() {
        return occupancy.state();
    }

    /** A guest may switch whether the rooms follow the sensor; how long the lights wait stays the owner's. */
    @RequiresPrivilege({Access.LIGHTS, Access.EDIT})
    @PostMapping("/api/reflex")
    public ResponseEntity<Map<String, Object>> reflex(@RequestBody Reflex.Request request) {
        if (request.offAfter() != null && !access.has(Access.EDIT)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "forbidden"));
        }
        reflex.apply(request);
        return ResponseEntity.ok(Map.of("sent", true));
    }

    /** The CO2 levels the phone is told at and the page calls stuffy. */
    @GetMapping("/api/air/levels")
    public AirAlert.Levels airLevels() {
        return air.levels();
    }

    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/air/levels")
    public AirAlert.Levels airLevels(@RequestBody AirAlert.Request request) {
        air.set(request);
        return air.levels();
    }

    /** How bright the lamps are by day, in the evening and at night, and when each part starts. */
    @GetMapping("/api/daylight/plan")
    public Daylight.Plan daylightPlan() {
        return daylight.plan();
    }

    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/daylight/plan")
    public Daylight.Plan daylightPlan(@RequestBody Daylight.Plan plan) {
        daylight.setPlan(plan);
        return daylight.plan();
    }

    /** How long the home stays empty with something on before the phone is told; 0 is never. */
    @GetMapping("/api/left-on")
    public LeftOnAlert.Settings leftOn() {
        return leftOn.settings();
    }

    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/left-on")
    public LeftOnAlert.Settings leftOn(@RequestBody LeftOnAlert.Request request) {
        leftOn.set(request);
        return leftOn.settings();
    }

    /** Whether the phone is asked "Where are you?" now and then, at random moments. */
    @GetMapping("/api/where-ask")
    public WhereAsk.Settings whereAsk() {
        return whereAsk.settings();
    }

    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/where-ask")
    public WhereAsk.Settings whereAsk(@RequestBody WhereAsk.Request request) {
        whereAsk.set(request);
        return whereAsk.settings();
    }

    /** "I'm in the living room" or "I'm not": kept with what the sensor saw, for tuning later. */
    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/feedback")
    public Feedback.Note feedback(@RequestBody Feedback.Request request) {
        return feedback.note(request);
    }

    /** Where the owner says they really were: a spot on the floor for a moment, kept with the sensor's reading then. */
    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/sensor/spot")
    public Feedback.Mark spot(@RequestBody Feedback.Spot spot) {
        return feedback.spot(spot);
    }

    @RequiresPrivilege(Access.LIGHTS)
    @PostMapping("/api/scene")
    public Map<String, List<String>> scene(@RequestBody Lights.SceneRequest request,
                                           @RequestHeader(value = "User-Agent", required = false) String agent) {
        List<String> sent = lights.scene(request, LightLog.Source.page(LightLog.Source.device(agent), access.guest()));
        // Counted only once the house took it: a refused scene is nobody's favourite.
        used.picked(request.target(), request.kind(), request.scene());
        return Map.of("sent", sent);
    }

    @RequiresPrivilege(Access.LIGHTS)
    @PostMapping("/api/set")
    public Map<String, List<String>> set(@RequestBody Lights.Request request,
                                         @RequestHeader(value = "User-Agent", required = false) String agent) {
        return Map.of("sent", lights.apply(request, LightLog.Source.page(LightLog.Source.device(agent), access.guest())));
    }

    /**
     * Every change to the lights from {@code from} to {@code to} (ms since 1970; the last day and now when left out),
     * newest first, each with what made it.
     */
    @GetMapping("/api/lights/history")
    public List<LightLog.Event> lightHistory(@RequestParam(required = false) Long from, @RequestParam(required = false) Long to) {
        long now = System.currentTimeMillis();
        return history.between(from == null ? now - 86_400_000L : from, to == null ? now : to);
    }

    @ExceptionHandler(Lights.Refused.class)
    public ResponseEntity<Map<String, String>> refused(Lights.Refused e) {
        HttpStatus status = e.tooFast() ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.BAD_REQUEST;
        return ResponseEntity.status(status).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(Laundry.Refused.class)
    public ResponseEntity<Map<String, String>> refused(Laundry.Refused e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(Speakers.Refused.class)
    public ResponseEntity<Map<String, String>> refused(Speakers.Refused e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler({Reflex.Refused.class, Feedback.Refused.class, AirAlert.Refused.class, LeftOnAlert.Refused.class, Daylight.Refused.class})
    public ResponseEntity<Map<String, String>> refused(RuntimeException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> unreachable(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", e.getMessage()));
    }
}
