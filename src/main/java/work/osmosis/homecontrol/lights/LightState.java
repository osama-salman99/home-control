package work.osmosis.homecontrol.lights;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * The State: what every bulb should be, as last decided by a rule or by someone on the page, and whether the bulb still
 * has to take it. Whatever decides about a light changes it here, in one step, and it is on the disk before any order
 * goes out. {@link LightWatcher} hears of each change and makes the bulbs match.
 *
 * <p>Nothing else remembers an order: a copy that takes the house, or one started after a crash, reads this and goes on
 * where the last one stopped.
 */
public class LightState {

    private static final Logger log = LoggerFactory.getLogger(LightState.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * What one bulb should be, and when: {@code at} is when its fade ends, so a slow fade (the evening's level takes half
     * a minute) is never cut short. {@code tries} counts how often it has been told again since, {@code tried} when last.
     * {@code owed}: a message could not reach it, so this goes to it again once it is heard from. {@code left}: owed since
     * before the app last connected to the house, so the bulb may have been heard, and set by someone, while nobody listened.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Wanted(Boolean on, Integer brightness, Integer warmth, String colour, long at, long tried, int tries,
            boolean owed, boolean left) {

        /**
         * {@code change} on top of what was wanted before, while the bulb may not have taken that yet: for a few seconds,
         * or for as long as it has not been heard from since it could not be reached (it is then still owed all of it).
         * Past that it has been as it says for a while, and only the change counts. What was owed since before the app
         * last connected is dropped: nobody knows what was done to the bulb meanwhile.
         */
        static Wanted after(Wanted before, Change change, long sent) {
            long now = sent + Math.round((change.transition() == null ? Lights.FADE : change.transition()) * 1000);
            boolean owed = before != null && before.owed() && !before.left();
            if (Boolean.FALSE.equals(change.on())) {
                return new Wanted(false, null, null, null, now, now, 0, owed, false);
            }
            Wanted b = before != null && (owed || sent - before.at() <= Lights.SETTLE_UNTIL) ? before
                    : new Wanted(null, null, null, null, now, now, 0, false, false);
            boolean white = change.warmth() != null, colour = change.colour() != null;
            // A level alone switches an off bulb on, so an off before it no longer holds.
            Boolean on = change.on() != null ? change.on()
                    : change.brightness() != null && Boolean.FALSE.equals(b.on()) ? null : b.on();
            return new Wanted(on, change.brightness() != null ? change.brightness() : b.brightness(),
                    white ? change.warmth() : colour ? null : b.warmth(),
                    colour ? change.colour() : white ? null : b.colour(), now, now, 0, owed, false);
        }

        Wanted triedAt(long now) {
            return new Wanted(on, brightness, warmth, colour, at, now, tries + 1, owed, left);
        }

        Wanted owing(boolean owed, boolean left) {
            return new Wanted(on, brightness, warmth, colour, at, tried, tries, owed, owed && left);
        }

        /** The order that makes a bulb this. */
        Change change() {
            return Boolean.FALSE.equals(on) ? new Change(false, null, null, null, Lights.FADE)
                    : new Change(on, brightness, warmth, colour, Lights.FADE);
        }

        /** {@code l} as it is once it has done this. */
        Light on(Light l) {
            Light told = on == null ? l : l.lit(on);
            if (!Boolean.TRUE.equals(told.on())) {
                return told;
            }
            return told.at(brightness != null && l.canDim() ? brightness : l.brightness(),
                    warmth != null && l.canWarmth() ? (Integer) Math.max(l.warmthMin(), Math.min(l.warmthMax(), warmth)) : l.warmth());
        }

        /** Whether {@code l} shows it, as far as its report can tell. */
        boolean shownBy(Light l) {
            if (l.on() == null) {
                return true;
            }
            if (!l.on()) {
                return !Boolean.TRUE.equals(on);
            }
            if (Boolean.FALSE.equals(on)) {
                return false;
            }
            if (brightness != null && l.canDim() && (l.brightness() == null || Math.abs(l.brightness() - brightness) > 3)) {
                return false;
            }
            if (warmth != null && l.canWarmth()) {
                int want = Math.max(l.warmthMin(), Math.min(l.warmthMax(), warmth));
                if (!"color_temp".equals(l.mode()) || l.warmth() == null || Math.abs(l.warmth() - want) > 4) {
                    return false;
                }
            }
            if (colour != null && l.canColour()) {
                if ("color_temp".equals(l.mode()) || l.x() == null || l.y() == null) {
                    return false;
                }
                double[] xy = Colours.toBulb(colour, Colours.gamut(l.vendor()));
                return Math.hypot(l.x() - xy[0], l.y() - xy[1]) <= 0.02;
            }
            return true;
        }
    }

    /**
     * One change of the State: the orders decided together, by the bulb or room each is for and in the order they were
     * decided, with the bulbs each one reaches.
     */
    public record Step(Map<String, Change> orders, Map<String, List<String>> bulbs, long at) {
    }

    /** The file: every bulb's entry. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Kept(Map<String, Wanted> bulbs) {
    }

    private final Map<String, Wanted> bulbs = new ConcurrentHashMap<>();
    private final List<Consumer<Step>> listeners = new CopyOnWriteArrayList<>();
    /** Where it is kept; in memory only unless given. */
    private volatile Path file;
    /** This copy has the house, so the file is its to write. */
    private boolean ours = true;

    /**
     * Kept in {@code file} from now on, and read from it now: a copy that starts, after a crash or a reboot too, goes on
     * from what the last one left there. Not while another copy has the house: that one goes on changing it, and this
     * one reads it when it takes the house.
     */
    public synchronized void keepIn(Path file) {
        this.file = file;
        if (ours) {
            load();
        }
    }

    /** Called with each change, before {@link #change} returns: the State already holds it, and so does the disk. */
    public void listen(Consumer<Step> onChange) {
        listeners.add(onChange);
    }

    /** What {@code bulb} should be; null when nothing was ever decided for it. */
    public Wanted of(String bulb) {
        return bulbs.get(bulb);
    }

    /** Every bulb's entry, as it is now. */
    public Map<String, Wanted> all() {
        return Collections.unmodifiableMap(bulbs);
    }

    /**
     * Decides {@code orders}, each for a bulb or for a room ({@code bulbsOf} gives the bulbs a name reaches), as one step:
     * all of them are in the State and on the disk, and then the listeners are told, before anyone else's next change. So
     * the bulbs are sent orders in the order they were decided.
     */
    public synchronized void change(Map<String, Change> orders, Function<String, List<String>> bulbsOf, long now) {
        if (orders.isEmpty()) {
            return;
        }
        Map<String, List<String>> reached = new LinkedHashMap<>();
        orders.forEach((target, change) -> {
            List<String> names = List.copyOf(bulbsOf.apply(target));
            reached.put(target, names);
            for (String n : names) {
                bulbs.compute(n, (k, before) -> Wanted.after(before, change, now));
            }
        });
        save();
        Step step = new Step(Collections.unmodifiableMap(new LinkedHashMap<>(orders)), Collections.unmodifiableMap(reached), now);
        listeners.forEach(l -> l.accept(step));
    }

    /**
     * Notes something about how {@code bulb}'s order is getting to it (told again, owed) when its entry is still
     * {@code was}: a newer decision made meanwhile is never overwritten. True when it was noted.
     */
    public synchronized boolean note(String bulb, Wanted was, Wanted next) {
        if (!bulbs.replace(bulb, was, next)) {
            return false;
        }
        save();
        return true;
    }

    /**
     * The house could not be heard for a while (the connection dropped, or another copy had it): whatever a bulb is
     * still owed is from before that.
     */
    public synchronized void sinceBefore() {
        boolean any = false;
        for (Map.Entry<String, Wanted> e : bulbs.entrySet()) {
            Wanted w = e.getValue();
            if (w.owed() && !w.left()) {
                e.setValue(w.owing(true, true));
                any = true;
            }
        }
        if (any) {
            save();
        }
    }

    /**
     * Another copy has the house, handed over by this one or there before it started: the file is that copy's from here
     * on, and this one writes nothing to it.
     */
    public synchronized void release() {
        ours = false;
        bulbs.clear();
    }

    /** This copy takes the house: goes on from what the copy before left on the disk. */
    public synchronized void take() {
        ours = true;
        load();
    }

    /** Reads the file. Whatever a bulb is owed there is from before this copy could hear the house. */
    private void load() {
        bulbs.clear();
        Path f = file;
        if (f == null || !Files.exists(f)) {
            return;
        }
        try {
            Kept k = JSON.readValue(Files.readString(f, StandardCharsets.UTF_8), Kept.class);
            if (k.bulbs() != null) {
                k.bulbs().forEach((b, w) -> bulbs.put(b, w.owed() ? w.owing(true, true) : w));
            }
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read what the lights should be in {}: {}", f, e.getMessage());
        }
    }

    private void save() {
        Path f = file;
        if (f == null || !ours) {
            return;
        }
        try {
            if (f.toAbsolutePath().getParent() != null) {
                Files.createDirectories(f.toAbsolutePath().getParent());
            }
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.writeString(tmp, JSON.writeValueAsString(new Kept(new LinkedHashMap<>(bulbs))), StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not keep what the lights should be in {}: {}", f, e.getMessage());
        }
    }
}
