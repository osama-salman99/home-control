package work.osmosis.homecontrol.laundry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The home's own laundry shortcuts: one tap puts a program on the machine together with its settings, named for the
 * laundry ("Everyday", "Duvet") rather than for the machine's dial. They are kept in the presets file
 * ({@code home.laundry.presets-file}, {@code data/laundry-presets.json}), one list per machine, read at start-up; with
 * none, the machines show only their own programs. The README shows the file's shape.
 *
 * <p>Each washer preset also says how much to put in the drawer; {@code more} marks the ones used less: the page keeps
 * them folded away under "More".
 */
public final class Presets {

    private static final Logger log = LoggerFactory.getLogger(Presets.class);

    /** One setting a preset puts on, in the app's key and the machine's word for the choice. */
    public record Use(String key, String value) {
    }

    /**
     * A preset as the page shows it: {@code code} and {@code program} are the machine program it puts on,
     * {@code uses} the settings that follow, {@code load} the most it takes, and (washer only) how much
     * {@code detergent} and {@code softener} to put in; {@code note} is at most three words, {@code icon} names
     * the picture on its button, and {@code more} says it belongs with the less used ones.
     */
    public record Preset(String id, String name, String code, String program, List<Use> uses, String load,
                         String detergent, String softener, String note, String icon, boolean more) {
    }

    private static volatile Map<String, List<Preset>> all = Map.of();

    private Presets() {
    }

    /** Reads the presets file (JSON: machine id to its list, each without {@code program}); none: left as they are. */
    public static void read(Path file) {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            Map<String, List<Preset>> read = JSON.readValue(Files.readString(file, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, List<Preset>>>() { });
            use(read);
        } catch (IOException | JacksonException e) {
            log.warn("Could not read the laundry presets in {}: {}", file, e.getMessage());
            use(Map.of());
        }
    }

    /** Puts these presets in force, each named after its machine's program; the used-less ones go last. */
    public static void use(Map<String, List<Preset>> presets) {
        Map<String, List<Preset>> m = new HashMap<>();
        presets.forEach((machine, list) -> m.put(machine, list.stream()
                .map(p -> new Preset(p.id(), p.name(), p.code(), Programs.name(machine, p.code()),
                        p.uses() == null ? List.of() : List.copyOf(p.uses()), p.load(), p.detergent(), p.softener(),
                        p.note(), p.icon(), p.more()))
                .sorted(Comparator.comparing(Preset::more))
                .toList()));
        all = Map.copyOf(m);
    }

    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

    /** This machine's presets, in the order to show them. */
    public static List<Preset> of(String id) {
        return all.getOrDefault(id, List.of());
    }

    /** The preset with this id on this machine, or null. */
    static Preset find(String machine, String id) {
        return id == null ? null : of(machine).stream().filter(p -> p.id().equals(id)).findFirst().orElse(null);
    }
}
