package work.osmosis.homecontrol.home;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the home file ({@code home.file}, {@code data/home.json} next to the jar) once at start-up and puts it in
 * force ({@link Home}), and the laundry presets file with it. Edit the file and restart to change it; the README shows its shape. A file that cannot be read is logged and treated as none.
 */
@Component
public class HomeFile {

    private static final Logger log = LoggerFactory.getLogger(HomeFile.class);

    static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    public HomeFile(@Value("${home.file:data/home.json}") String file,
                    @Value("${home.laundry.presets-file:data/laundry-presets.json}") String presets) {
        work.osmosis.homecontrol.laundry.Presets.read(presets.isBlank() ? null : Path.of(presets));
        Home read = read(file.isBlank() ? null : Path.of(file));
        if (read != null) {
            Home.use(read);
        }
        Home h = Home.get();
        log.info("Home: {}, time zone {}, {}", h.plan() == null ? "no floor plan" : "a floor plan",
                Home.zoneId(), h.location() == null ? "no location (day and night by the clock)" : "a location");
    }

    static Home read(Path file) {
        if (file == null || !Files.exists(file)) {
            return null;
        }
        try {
            Home h = parse(Files.readString(file, StandardCharsets.UTF_8));
            if (h.zone() != null && !h.zone().isBlank()) {
                ZoneId.of(h.zone());
            }
            return h;
        } catch (IOException | JacksonException | java.time.DateTimeException e) {
            log.warn("Could not read the home file {}: {}", file, e.getMessage());
            return null;
        }
    }

    /** A home from its JSON. */
    public static Home parse(String json) {
        return JSON.readValue(json, Home.class);
    }
}
