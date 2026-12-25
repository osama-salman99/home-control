package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import work.osmosis.homecontrol.reflex.Daylight;
import work.osmosis.homecontrol.sensor.History;

/**
 * The sensor's last week, for a slider: when anyone was there, and what it said at any moment. Behind the login like
 * everything else; the site in {@code home.sensor.shared-with} may read it from its own address, with the visitor's login, as it reads the live
 * stream.
 */
@RestController
@RequiresPrivilege(Access.VIEW)
public class SensorHistory {

    private final History history;
    private final Daylight daylight;

    public SensorHistory(History history, Daylight daylight) {
        this.history = history;
        this.daylight = daylight;
    }

    /** One letter a minute for the days kept: {@code .} nothing recorded, {@code 0} nobody, {@code s} someone still, 1-3 people. */
    @CrossOrigin(origins = "${home.sensor.shared-with}", allowCredentials = "true")
    @GetMapping("/api/sensor/history")
    public History.Outline outline() {
        return history.outline();
    }

    /** The sensor as it stood at {@code at} (milliseconds since 1970), then five times a second for up to 30 seconds. */
    @CrossOrigin(origins = "${home.sensor.shared-with}", allowCredentials = "true")
    @GetMapping("/api/sensor/history/frames")
    public List<History.Frame> frames(@RequestParam long at, @RequestParam(defaultValue = "0") int seconds) {
        return history.frames(at, seconds);
    }

    /** The CO2 level ({@code co2}) or the light ({@code light}) over the last hour ({@code 1h}), day ({@code 1d}) or week ({@code 7d}), for a chart. */
    @GetMapping("/api/sensor/air")
    public History.Series air(@RequestParam(defaultValue = "co2") String what, @RequestParam(defaultValue = "1d") String range) {
        History.Air air = switch (what) {
            case "co2" -> History.Air.CO2;
            case "light" -> History.Air.LIGHT;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "what is co2 or light");
        };
        return history.series(air, span(range));
    }

    static History.Span span(String range) {
        return switch (range) {
            case "1h" -> History.Span.HOUR;
            case "1d" -> History.Span.DAY;
            case "7d" -> History.Span.WEEK;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "range is 1h, 1d or 7d");
        };
    }

    /**
     * The most light the sensor held for a whole daytime minute (sunrise to sunset) in the days kept, which the lamps
     * go by in the day; null until a minute of it was heard whole. The page hears it on its live stream; this is for
     * a page loaded before the stream carried it. The daylight rule's own figure, worked out at most once a minute:
     * reading the whole week for every ask took up to a second.
     */
    @GetMapping("/api/sensor/brightest")
    public Brightest brightest() {
        return new Brightest(daylight.brightestDay());
    }

    public record Brightest(Float day) {
    }
}
