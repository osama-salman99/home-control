package work.osmosis.homecontrol.lights;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;

/**
 * Which scenes are given most from the page. The round menu that opens when a room's icon (or the whole home's power
 * button) is held offers the house's five most used scenes, the same five under every icon, so every scene put on
 * from the page is counted here, with where and when it was. Most used means the most picks in the whole house in the
 * last {@link #WINDOW}: an old favourite fades out by itself. While fewer than five have been used, the page's own
 * favourites and then the scenes in their own order fill up, so the menu always holds five. Whoever listens is told
 * when the five change, so an open page follows at once.
 *
 * <p>The picks are kept in a small file next to the jar, so a restart or a deploy keeps them; only the copy that has
 * the house writes it, and a copy taking over reads it again. The first time, the file is filled from the lights'
 * history ({@link LightLog}), which has named the scene of every change made from the page all along, so the menu is
 * right from its first day.
 */
@Service
public class SceneUse implements Handover {

    private static final Logger log = LoggerFactory.getLogger(SceneUse.class);
    /** The name the page gives everything at once, and the name its picks are kept under. */
    public static final String WHOLE = "Whole home";
    /** How many scenes the menu holds. */
    public static final int SHOWN = 5;
    /** A pick older than this no longer counts. */
    static final Duration WINDOW = Duration.ofDays(90);
    /** What fills the menu while fewer than five scenes have been used: the page's own favourites, in its order. */
    static final List<String> FAVOURITES = List.of("relax", "concentrate", "blossom", "tropical");
    /** The most picks kept for one scene in one room, the newest: plenty to rank by, and the file stays small. */
    static final int MOST = 300;

    private final LightLog history;
    private final Path file;
    private final Supplier<Instant> clock;
    private final Standby standby;
    private final ObjectMapper json = new ObjectMapper();
    /** By room (or {@link #WHOLE}, or a bulb in no room), then by scene: when each pick was made, oldest first. */
    private final Map<String, Map<String, List<Long>>> picks = new LinkedHashMap<>();
    /** Whether the lights' history has been read into the picks; it is read once. */
    private boolean seeded;
    /** Told when the five change. */
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    @Autowired
    public SceneUse(LightLog history, @Value("${home.scenes.used-file:data/scene-use.json}") String file, Standby standby) {
        this(history, file.isBlank() ? null : Path.of(file), Instant::now, standby);
    }

    /** With no file the picks live only in memory; with no history there is nothing to start from. */
    SceneUse(LightLog history, Path file, Supplier<Instant> clock, Standby standby) {
        this.history = history;
        this.file = file;
        this.clock = clock;
        this.standby = standby;
        load();
        seed();
    }

    /**
     * A scene was just put on from the page: {@code target} and {@code kind} as the page sent them. Everything at
     * once is kept under {@link #WHOLE} whatever name it came with. A scene that does not exist is not counted.
     */
    public void picked(String target, String kind, String scene) {
        String name = "all".equals(kind) ? WHOLE : target;
        if (!standby.active() || name == null || name.isBlank() || Scenes.find(scene) == null) {
            return;
        }
        boolean moved;
        synchronized (this) {
            List<String> before = top();
            add(name, scene, clock.get().toEpochMilli());
            save();
            moved = !top().equals(before);
        }
        if (moved) {
            tell();
        }
    }

    /** {@code listener} is called, outside the lock, each time the five change. */
    public void listen(Runnable listener) {
        listeners.add(listener);
    }

    private void tell() {
        for (Runnable l : listeners) {
            try {
                l.run();
            } catch (RuntimeException e) {
                log.warn("A listener to the most used scenes failed: {}", e.getMessage());
            }
        }
    }

    /**
     * The house's five scenes, most used first: by picks anywhere in the house in the last {@link #WINDOW}, equal
     * counts in the scenes' own order, then filled up with the favourites and the scenes' own order.
     */
    public synchronized List<String> top() {
        long from = clock.get().minus(WINDOW).toEpochMilli();
        Map<String, Long> counts = new HashMap<>();
        picks.values().forEach(of -> of.forEach((id, times) -> counts.merge(id, count(times, from), Long::sum)));
        List<String> ids = Scenes.ALL.stream().map(Scenes.Scene::id).toList();
        // The sort keeps the scenes' own order among equals.
        List<String> out = new ArrayList<>(ids.stream()
                .filter(id -> counts.getOrDefault(id, 0L) > 0)
                .sorted(Comparator.comparingLong((String id) -> -counts.getOrDefault(id, 0L)))
                .limit(SHOWN).toList());
        for (String id : FAVOURITES) {
            if (out.size() < SHOWN && !out.contains(id) && ids.contains(id)) {
                out.add(id);
            }
        }
        for (String id : ids) {
            if (out.size() < SHOWN && !out.contains(id)) {
                out.add(id);
            }
        }
        return out;
    }

    /** Starts from what the other copy left on the disk. */
    @Override
    public synchronized void take() {
        picks.clear();
        seeded = false;
        load();
        seed();
        tell();
    }

    private static long count(List<Long> times, long from) {
        return times == null ? 0 : times.stream().filter(t -> t >= from).count();
    }

    /** Called with the lock held, or from the constructor. */
    private void add(String name, String scene, long at) {
        List<Long> times = picks.computeIfAbsent(name, k -> new LinkedHashMap<>()).computeIfAbsent(scene, k -> new ArrayList<>());
        times.add(at);
        if (times.size() > MOST) {
            times.subList(0, times.size() - MOST).clear();
        }
    }

    /**
     * Once: every scene the lights' history says was put on from the page in the last {@link #WINDOW}. The rules
     * put scenes on too (a room brought back to how it was left); those are not anybody's pick.
     */
    private synchronized void seed() {
        if (seeded || history == null) {
            return;
        }
        long from = clock.get().minus(WINDOW).toEpochMilli();
        int found = 0;
        try {
            for (LightLog.Event e : history.all()) {
                if (!"page".equals(e.source()) || e.scene() == null || e.at() < from || Scenes.find(e.scene()) == null) {
                    continue;
                }
                String name = "all".equals(e.kind()) ? WHOLE : e.target();
                if (name != null && !name.isBlank()) {
                    add(name, e.scene(), e.at());
                    found++;
                }
            }
        } catch (RuntimeException e) {
            // Tried again at the next start; until then the menu shows the favourites.
            log.warn("Could not read the lights' history for the most used scenes: {}", e.getMessage());
            return;
        }
        picks.values().forEach(of -> of.values().forEach(times -> times.sort(Comparator.naturalOrder())));
        seeded = true;
        if (found > 0) {
            log.info("The most used scenes start from {} picks in the lights' history", found);
        }
        if (standby.active()) {
            save();
        }
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            JsonNode n = json.readTree(Files.readString(file, StandardCharsets.UTF_8));
            seeded = n.path("seeded").asBoolean(false);
            JsonNode kept = n.path("picks");
            for (String name : kept.propertyNames()) {
                JsonNode of = kept.path(name);
                for (String scene : of.propertyNames()) {
                    if (Scenes.find(scene) == null) {
                        continue;
                    }
                    for (JsonNode at : of.path(scene)) {
                        if (at.isNumber()) {
                            add(name, scene, at.asLong());
                        }
                    }
                }
            }
        } catch (IOException | JacksonException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
        }
    }

    /** Called with the lock held. Picks past the window are dropped on the way. */
    private void save() {
        long from = clock.get().minus(WINDOW).toEpochMilli();
        picks.values().forEach(of -> {
            of.values().forEach(times -> times.removeIf(t -> t < from));
            of.values().removeIf(List::isEmpty);
        });
        picks.values().removeIf(Map::isEmpty);
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, json.writeValueAsString(Map.of("seeded", seeded, "picks", picks)), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the most used scenes in {}: {}", file, e.getMessage());
        }
    }
}
