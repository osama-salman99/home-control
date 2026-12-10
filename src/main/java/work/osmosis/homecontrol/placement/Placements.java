package work.osmosis.homecontrol.placement;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;

/**
 * Where the living room's sensor stands now, and every time it placed itself again: the one place the rule for the
 * lights and the sensor view take it from. Kept next to the jar, so a restart keeps it; with no file, it stands where
 * it first stood ({@link Placement#first}).
 */
@Service
@org.springframework.context.annotation.DependsOn("homeFile")
public class Placements implements Handover {

    private static final Logger log = LoggerFactory.getLogger(Placements.class);
    /** The most recalibrations kept, newest first. */
    static final int KEEP = 50;

    /**
     * One recalibration: when it was applied, from when the sensor is taken to have stood at the new place (the
     * moment it seemed to move), why it looked, where it was and where it is now, and how well it fitted.
     *
     * @param spots how many of the spots people stay at lined up
     * @param error how far off they were on average, in metres
     */
    public record Recalibration(long at, long movedAt, String why, Placement from, Placement to, int spots, double error) {
    }

    /** It seems to have moved at {@code from}, for this reason, and is finding its place again. */
    public record Relearn(long from, String why) {
    }

    /** The last time it looked and what it found. */
    public record Check(long at, String said) {
    }

    /**
     * Everything kept: the placement, since when, the moment from which a move is looked for, any move it is
     * placing itself after, the last check and the recalibrations, newest first.
     */
    public record State(Placement placement, long since, long quietFrom, Relearn relearn, Check check,
                        List<Recalibration> recalibrations) {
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

    /** Where the sensor stands now, as the other copy last placed it. */
    @Override
    public void take() {
        synchronized (this) {
            state = load();
        }
        listeners.forEach(Runnable::run);
    }

    /** Where the sensor stands now. */
    public Placement current() {
        return state.placement();
    }

    public State state() {
        return state;
    }

    /** Where the sensor stood at {@code t}, as far as it knows now: a move counts from when it seemed to happen. */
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

    /** Called after the placement changes, from whichever thread changed it. */
    public void watch(Runnable listener) {
        listeners.add(listener);
    }

    /** It seems to have moved at {@code from}; a later reason replaces an earlier one, an earlier one is ignored. */
    public synchronized void relearn(long from, String why) {
        State s = state;
        if (s.relearn() != null && s.relearn().from() >= from) {
            return;
        }
        log.info("The living room's sensor seems to have moved ({}); placing itself again from what it sees next", why);
        keep(new State(s.placement(), s.since(), s.quietFrom(), new Relearn(from, why), s.check(), s.recalibrations()));
    }

    /** It looked and found {@code said}; {@code settled} ends a move it was placing itself after, as still in place. */
    public synchronized void checked(long at, String said, boolean settled) {
        State s = state;
        keep(new State(s.placement(), s.since(), settled ? at : s.quietFrom(), settled ? null : s.relearn(),
                new Check(at, said), s.recalibrations()));
    }

    /** Moves the sensor to {@code to}, as from {@code movedAt}, and keeps a line saying so. */
    public void recalibrate(long at, long movedAt, String why, Placement to, int spots, double error) {
        synchronized (this) {
            State s = state;
            List<Recalibration> list = new ArrayList<>(KEEP);
            list.add(new Recalibration(at, movedAt, why, s.placement(), to, spots, Math.round(error * 100) / 100.0));
            s.recalibrations().stream().limit(KEEP - 1).forEach(list::add);
            log.info("The living room's sensor placed itself again ({}): {} -> {}, {} spots, {} m off", why, s.placement(), to,
                    spots, String.format("%.2f", error));
            keep(new State(to, at, at, null, new Check(at, "placed itself again"), List.copyOf(list)));
        }
        listeners.forEach(Runnable::run);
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
            log.warn("Could not keep the sensor's placement in {}: {}", file, e.getMessage());
        }
    }

    private State load() {
        State first = new State(Placement.first(), 0, 0, null, null, List.of());
        if (file == null || !Files.exists(file)) {
            return first;
        }
        try {
            State s = json.readValue(Files.readString(file, StandardCharsets.UTF_8), State.class);
            if (s.placement() == null) {
                return first;
            }
            return new State(s.placement(), s.since(), s.quietFrom(), s.relearn(), s.check(),
                    s.recalibrations() == null ? List.of() : List.copyOf(s.recalibrations()));
        } catch (IOException | JacksonException e) {
            log.warn("Could not read {}; the sensor stands where it was first fitted: {}", file, e.getMessage());
            return first;
        }
    }
}
