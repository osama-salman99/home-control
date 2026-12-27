package work.osmosis.homecontrol.placement;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.home.Home;

/**
 * Where the home's sensors hang, and every time the living room's was placed again: the one place the rule for the
 * lights and the sensor view take it from. The calibration walk ({@link Walk}) sets it. Kept next to the jar, so a
 * restart keeps it; until a walk has placed a sensor, it hangs where the home file says ({@link Placement#first},
 * {@link Home#otherSensors}).
 */
@Service
@org.springframework.context.annotation.DependsOn("homeFile")
public class Placements implements Handover {

    private static final Logger log = LoggerFactory.getLogger(Placements.class);
    /** The most recalibrations kept, newest first. */
    static final int KEEP = 50;
    /** A sensor placed further than this (m) from where it was, or turned further (degrees), has been moved. */
    static final double MOVED = 0.6, TURNED = 40;

    /**
     * One recalibration of the living room's sensor: when it was applied, from when it is taken to have hung at the
     * new place, why, where it was and where it is now, and how well it fitted.
     *
     * @param spots how many spots it was fitted to
     * @param error how far off they were on average, in metres
     */
    public record Recalibration(long at, long movedAt, String why, Placement from, Placement to, int spots, double error) {
    }

    /**
     * Everything kept: the living room's sensor and since when it hangs there, its recalibrations, newest first, the
     * other sensors a walk has placed, by number, when the last walk that told anything was finished (null: never), and
     * where every sensor hung when it was, by number and the living room's under 0: how far the nightly corrections
     * have taken them since. Last, which way of fitting ({@link WalkFit#VERSION}) made that walk's places; null: the first.
     */
    public record State(Placement placement, long since, List<Recalibration> recalibrations, Map<Integer, Placement> others, Long walked,
                        Map<Integer, Placement> walkedAt, Integer fitter) {
    }

    private final ObjectMapper json;
    private final Path file;
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private volatile State state;

    public Placements(ObjectMapper json, @Value("${home.sensor.placement-file:data/sensor-placement.json}") String file) {
        this.json = json;
        this.file = file.isBlank() ? null : Path.of(file);
        this.state = load();
    }

    /** Where the sensors hang now, as the other copy last placed them. */
    @Override
    public void take() {
        synchronized (this) {
            state = load();
        }
        listeners.forEach(Runnable::run);
    }

    /** Where the living room's sensor hangs now. */
    public Placement current() {
        return state.placement();
    }

    /** Where the other sensors hang, by number: as the walk placed them, else as the home file says. */
    public Map<Integer, Placement> others() {
        Map<Integer, Placement> out = new TreeMap<>();
        if (Home.get().otherSensors() != null) {
            out.putAll(Home.get().otherSensors());
        }
        out.putAll(state.others());
        return out;
    }

    public State state() {
        return state;
    }

    /** Where the living room's sensor hung at {@code t}, as far as is known now. */
    public Placement at(long t) {
        Placement p = null;
        for (Recalibration r : state.recalibrations()) {
            if (r.movedAt() <= t) {
                return r.to();
            }
            p = r.from();
        }
        return p != null ? p : state.placement();
    }

    /** Called after a placement changes, from whichever thread changed it. */
    public void watch(Runnable listener) {
        listeners.add(listener);
    }

    /**
     * What a walk found: the living room's new place (null to leave it) with how many dots and how far off they were,
     * and the other sensors' (none: they were right as they were). A small correction says where it has hung all along;
     * a big one, that it was moved since.
     */
    public void walked(long at, Placement living, int spots, double error, Map<Integer, Placement> others) {
        change(at, at, "calibration walk", living, spots, error, others);
    }

    /**
     * What the walk finished at {@code walk} says now that it was fitted again a better way. The places are new from
     * {@code at}, and the walk stays as old as it is.
     */
    void refitted(long at, long walk, Placement living, int spots, double error, Map<Integer, Placement> others) {
        change(at, walk, "calibration walk, fitted again", living, spots, error, others);
    }

    /**
     * A nightly correction ({@link SelfCheck}): small by its nature, so every sensor is taken to have hung there all
     * along. The walk stays the one it was.
     */
    public void nudged(long at, Placement living, int moments, double error, Map<Integer, Placement> others) {
        change(at, null, "nightly self-check", living, moments, error, others);
    }

    /** Every sensor's place by number, the living room's under {@code livingNumber}. */
    public Map<Integer, Placement> all(int livingNumber) {
        Map<Integer, Placement> out = new TreeMap<>(others());
        out.put(livingNumber, current());
        return out;
    }

    /** {@code walk}: when the walk that found this was finished, or null for a correction that is no walk. */
    private void change(long at, Long walk, String why, Placement living, int spots, double error, Map<Integer, Placement> others) {
        synchronized (this) {
            State s = state;
            Map<Integer, Placement> all = new TreeMap<>(s.others());
            all.putAll(others);
            Long walked = walk != null ? walk : s.walked();
            Map<Integer, Placement> stood = s.walkedAt();
            Integer fitter = walk != null ? Integer.valueOf(WalkFit.VERSION) : s.fitter();
            if (walk != null) {
                // Where each stood after this walk: the others as placed now, the living room's under 0.
                Map<Integer, Placement> now = new TreeMap<>(others());
                now.putAll(others);
                now.put(0, living != null ? living : s.placement());
                stood = Map.copyOf(now);
            }
            if (living == null) {
                keep(new State(s.placement(), s.since(), s.recalibrations(), Map.copyOf(all), walked, stood, fitter));
            } else {
                Placement was = s.placement();
                boolean moved = Math.hypot(living.x() - was.x(), living.z() - was.z()) > MOVED
                        || Math.abs(Math.IEEEremainder(living.facing() - was.facing(), 360)) > TURNED;
                long from = !moved ? s.since() : walk != null ? walk : at;
                List<Recalibration> list = new ArrayList<>(KEEP);
                list.add(new Recalibration(at, from, why, was, living, spots, Math.round(error * 100) / 100.0));
                s.recalibrations().stream().limit(KEEP - 1).forEach(list::add);
                keep(new State(living, from, List.copyOf(list), Map.copyOf(all), walked, stood, fitter));
            }
            log.info("The {} placed the living room's sensor at {} and the others at {}", why, living, others);
        }
        if (living != null || !others.isEmpty()) {
            listeners.forEach(Runnable::run);
        }
    }

    private void keep(State s) {
        state = s;
        if (file == null) {
            return;
        }
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, json.writeValueAsString(s), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the sensors' places in {}: {}", file, e.getMessage());
        }
    }

    private State load() {
        State first = new State(Placement.first(), 0, List.of(), Map.of(), null, null, null);
        if (file == null || !Files.exists(file)) {
            return first;
        }
        try {
            State s = json.readValue(Files.readString(file, StandardCharsets.UTF_8), State.class);
            if (s.placement() == null) {
                return first;
            }
            return new State(s.placement(), s.since(), s.recalibrations() == null ? List.of() : List.copyOf(s.recalibrations()),
                    s.others() == null ? Map.of() : Map.copyOf(s.others()), s.walked(), s.walkedAt(), s.fitter());
        } catch (IOException | JacksonException e) {
            log.warn("Could not read {}; the sensors hang where they were first fitted: {}", file, e.getMessage());
            return first;
        }
    }
}
