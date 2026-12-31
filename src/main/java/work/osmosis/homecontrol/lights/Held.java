package work.osmosis.homecontrol.lights;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;

/**
 * What each dark bulb is to show when it next comes on. In a room that follows the sensors only they switch the
 * lights: a scene, a colour, a warmth or a level picked there on the page changes the bulbs that are lit, and a dark
 * bulb keeps it here instead of lighting up for nobody. Whatever switches the bulb on next (the rule as someone walks in,
 * the page's own switch) lights it in that look. Kept for {@link #KEEP}: a pick made in the afternoon does not light
 * the bedroom bright at night.
 */
@Component
public class Held implements Handover {

    /**
     * The look one bulb keeps: null fields are left to whatever switches it on. {@code scene} is the scene it is a
     * part of, so the page can say which; {@code at} is when it was picked (ms since 1970).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Look(Integer brightness, Integer warmth, String colour, String scene, long at) {

        /** {@code next} on top of this: a new warmth or colour replaces the look and its scene's name. */
        Look with(Look next) {
            boolean look = next.warmth() != null || next.colour() != null;
            return new Look(next.brightness() != null ? next.brightness() : brightness, look ? next.warmth() : warmth,
                    look ? next.colour() : colour, look ? next.scene() : scene, next.at());
        }
    }

    /** How long a look is kept for a bulb that stays dark. */
    static final Duration KEEP = Duration.ofHours(4);

    private static final Logger log = LoggerFactory.getLogger(Held.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, Look> byBulb = new ConcurrentHashMap<>();
    private final Path file;
    private final Standby standby;

    @Autowired
    public Held(@Value("${home.lights.held-file:}") String file, Standby standby) {
        this.file = file == null || file.isBlank() ? null : Path.of(file);
        this.standby = standby;
        load();
    }

    /** Kept in memory only. */
    public Held() {
        this("", Standby.alone());
    }

    /** Keeps {@code looks}, each on top of what its bulb kept before. */
    synchronized void keep(Map<String, Look> looks) {
        if (looks.isEmpty()) {
            return;
        }
        looks.forEach((bulb, look) -> byBulb.merge(bulb, look, (was, next) -> fresh(was, next.at()) ? was.with(next) : next));
        save();
    }

    /** Forgets what {@code bulbs} kept: they came on, in it or in something picked since. True when any kept something. */
    synchronized boolean drop(Collection<String> bulbs) {
        boolean any = false;
        for (String b : bulbs) {
            any |= byBulb.remove(b) != null;
        }
        if (any) {
            save();
        }
        return any;
    }

    /** What {@code bulb} keeps at {@code now}, or null. */
    Look of(String bulb, long now) {
        Look l = byBulb.get(bulb);
        return l != null && fresh(l, now) ? l : null;
    }

    boolean isEmpty() {
        return byBulb.isEmpty();
    }

    /** Every bulb keeping a look at {@code now}; the ones kept too long are forgotten on the way. */
    synchronized Map<String, Look> all(long now) {
        if (byBulb.values().removeIf(l -> !fresh(l, now))) {
            save();
        }
        return new LinkedHashMap<>(byBulb);
    }

    private static boolean fresh(Look l, long now) {
        return now - l.at() < KEEP.toMillis();
    }

    /** The other copy may have kept or used looks since this one last had the house. */
    @Override
    public synchronized void take() {
        byBulb.clear();
        load();
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            byBulb.putAll(JSON.readValue(Files.readString(file, StandardCharsets.UTF_8), new TypeReference<Map<String, Look>>() {
            }));
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read {}; no dark bulb keeps a look: {}", file, e.getMessage());
        }
    }

    /** Only the copy that has the house writes: the other one's view of it is old. */
    private void save() {
        if (file == null || !standby.active()) {
            return;
        }
        try {
            if (file.toAbsolutePath().getParent() != null) {
                Files.createDirectories(file.toAbsolutePath().getParent());
            }
            // Moved into place whole: an app stopped halfway through writing leaves the looks from before.
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, JSON.writeValueAsString(new LinkedHashMap<>(byBulb)), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not keep the looks picked for dark bulbs in {}: {}", file, e.getMessage());
        }
    }
}
