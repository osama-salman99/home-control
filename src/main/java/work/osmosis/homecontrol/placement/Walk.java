package work.osmosis.homecontrol.placement;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.home.Home;
import work.osmosis.homecontrol.reflex.FloorPlan;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Reading;

/**
 * The calibration walk: how every sensor in the home is aimed. The page shows one dot after another on the floor
 * plan; the person stands on each, says so, and stays a few seconds while every sensor is read. With the last dot all
 * sensors are fitted together ({@link WalkFit}), from the dots and from every moment on the way that two of them saw the
 * same person. Last come the spots to sit and to lie down on: what the sensors say there is only kept, to learn to
 * tell sitting and lying from standing.
 *
 * <p>Where a sensor hangs is said by hand and never changed here; a walk only finds how it faces, leans and reads. A
 * sensor is only given that when it would have done better on dots it was not told about: each dot is left out in turn,
 * the sensors are fitted to the others, and the left-out dot says how far off that is. One that saw too few dots, or
 * that does no better, stays as it was. One that stays far off however it is aimed seems to have been moved or turned
 * since it was last said where it hangs: the person is told, and nothing is changed. What a sensor reads from beyond its reach
 * ({@link WalkFit#REACH}) counts nowhere. Nothing here switches a light.
 *
 * <p>A walk is over after ten quiet minutes. What it heard is
 * written to a folder next to the jar. When a release brings a better way of fitting ({@link WalkFit#VERSION}), the last
 * walk is fitted again by itself, so nobody has to walk for it. The walk
 * under way is in that folder too, written at each step, so a copy that starts or takes the house in the middle of it
 * goes on at the same dot: neither an update nor a crash costs the person their walk.
 */
@Service
@org.springframework.context.annotation.DependsOn("homeFile")
public class Walk implements Handover {

    private static final Logger log = LoggerFactory.getLogger(Walk.class);

    /** Where a walk is: none, on the way to a dot, being read on it, working out the places, or finished. */
    public enum Stage { NONE, GOING, HOLDING, WORKING, DONE }

    /** How someone stood on a dot: on it, as near as they could get, or not at all because something is in the way. */
    public enum Stood { ON, NEAR, NOT }

    /** What to do on a dot. */
    public enum Pose { STAND, SIT, LIE }

    /**
     * One dot: where it is, the room it is in, what to do there and on what ("the couch", or null), how it was stood on
     * (null: not yet), and the sensors that saw someone there.
     */
    public record Dot(double x, double z, FloorPlan.Room room, Pose pose, String name, Stood stood, List<Integer> seen) {
        Dot as(Stood how, List<Integer> seen) {
            return new Dot(x, z, room, pose, name, how, seen);
        }
    }

    /**
     * What came of a sensor: aimed anew; kept as it was because that was as good; kept because the walk could not tell;
     * kept because it seems to have been moved or turned; kept because it saw too few dots; it saw nobody at all; or
     * nobody ever said where it hangs.
     */
    public enum Outcome { PLACED, KEPT, UNSURE, MOVED, FEW, UNSEEN, UNKNOWN }

    /**
     * What came of one sensor: how many dots it saw, and how far off (m) it was before and is now, each on dots it was
     * not told about. Null distances for a sensor that saw nobody.
     */
    public record Found(int sensor, int dots, Double before, Double after, Outcome outcome) {
        public boolean placed() {
            return outcome == Outcome.PLACED;
        }
    }

    /**
     * What the page draws: the stage, the dots, which one it is at, how many seconds each takes and how many are left of
     * this one (0 while it still waits for a sensor to see them), who sees someone now, and what came of it.
     */
    public record View(Stage stage, int at, List<Dot> dots, int seconds, int left, List<Integer> sees, List<Found> found) {
    }

    /** A step that makes no sense now, with the reason the page shows. */
    public static class Refused extends RuntimeException {
        Refused(String reason) {
            super(reason);
        }
    }

    record Heard(long at, int sensor, List<double[]> people) {
    }

    /**
     * A finished walk as its file holds it: when it was finished, where the sensors were said to hang before it (the
     * living room's apart), all their numbers, the dots, when each was stood on ({from, to}), everything heard, which
     * way of fitting its places came from, and what came of each sensor. Files from before the second way of fitting
     * have no {@code sensors}, {@code fitter} and {@code found}.
     */
    record Saved(long at, int living, Placement placement, Map<Integer, Placement> others, List<Integer> sensors, List<Dot> dots,
                 Map<Integer, long[]> windows, List<Heard> heard, Integer fitter, List<Found> found) {
        /** Every sensor's number; for a file that does not list them, those that were placed or heard. */
        List<Integer> all() {
            if (sensors != null) {
                return sensors;
            }
            Set<Integer> all = new TreeSet<>(others.keySet());
            all.add(living);
            heard.forEach(h -> all.add(h.sensor()));
            return List.copyOf(all);
        }

        /** The same walk with each sensor where it is known to hang now, facing as it was said to before the walk. */
        Saved where(IntFunction<Placement> known) {
            Map<Integer, Placement> there = new TreeMap<>(others);
            there.put(living, placement);
            for (int n : all()) {
                Placement now = known.apply(n), was = there.get(n);
                if (now != null) {
                    there.put(n, was == null ? now : was.at(now.x(), now.z(), now.height()));
                }
            }
            Placement mine = there.remove(living);
            return new Saved(at, living, mine, there, sensors, dots, windows, heard, fitter, found);
        }

        Saved fittedNow(List<Found> found) {
            return new Saved(at, living, placement, others, all(), dots, windows, heard, WalkFit.VERSION, found);
        }
    }

    /** What a walk says: what came of every sensor, and the new places of those that got one, by number. */
    record Fitted(List<Found> found, Map<Integer, Placement> placed) {
        /** A walk that told nothing (nobody seen, too few dots) is no calibration. */
        boolean told() {
            return found.stream().anyMatch(f -> f.outcome() == Outcome.PLACED || f.outcome() == Outcome.KEPT);
        }

        /** The sensors that seem to have been moved or turned. */
        List<Integer> moved() {
            return found.stream().filter(f -> f.outcome() == Outcome.MOVED).map(Found::sensor).toList();
        }

        Found of(int sensor) {
            return found.stream().filter(f -> f.sensor() == sensor).findFirst().orElse(null);
        }
    }

    /** The walk under way, or the last one's result, as one copy leaves it for the next. */
    private record Open(Stage stage, List<Dot> dots, Map<Integer, long[]> windows, List<Heard> heard, int at, long touched,
                        boolean near, List<Found> found) {
    }

    /** The file the walk under way is kept in, inside the walks' folder. */
    static final String OPEN = "open.json";
    /** The file of a finished walk, by when it was finished. */
    private static final Pattern WALK = Pattern.compile("walk-\\d{1,18}\\.json");

    static final long TICK = 200;
    /** How long someone is read on a dot, longer while no sensor sees them, and from how long before they said so (ms). */
    static final long HOLD = 6000, HOLD_MOST = 15_000, BEFORE = 1000;
    /** How long someone sits or lies to be read (ms). */
    static final long REST = 15_000;
    /** A tracker slot counts on a dot once it held someone in this many looks: two seconds. */
    static final int LOOKS = 10;
    /** A sensor is placed from no fewer dots than this. */
    static final int LEAST = 3;
    /** Between two moments used that two sensors shared (ms), and how close together their readings must be. */
    static final long APART = 1000;
    static final long IDLE = 600_000;
    /** How long after starting or taking the house the last walk is looked at (ms): every part has its files by then. */
    static final long SETTLE = 10_000;
    /** A new place must do better than the old one by this much (m), or the old one stays. */
    static final double BETTER = 0.03;
    /** A place that still puts someone further than this (m) from the dots is no place to trust. */
    static final double GOOD = 0.75;
    /**
     * A sensor still this far off (m) on dots it was not told about, however it is aimed, seems to have been moved. One
     * that hangs where it is said to comes out near 0.35 on a real walk. It takes a dot more than aiming does.
     */
    static final double LOST = 0.5;
    static final int LOST_LEAST = 4;

    private final Placements placements;
    private final Supplier<List<Integer>> numbers;
    private final IntFunction<Reading> readings;
    private final int living;
    private final LongSupplier clock;
    private final Path dir;
    private final ObjectMapper json = new ObjectMapper();
    private final ScheduledExecutorService timer;

    private Stage stage = Stage.NONE;
    private final List<Dot> dots = new ArrayList<>();
    private final Map<Integer, long[]> windows = new TreeMap<>();
    private final List<Heard> heard = new ArrayList<>();
    private int at;
    private long since, touched;
    private boolean near;
    private List<Found> found;
    /** The other copy has the house: the page may still look for a moment, and nothing changes any more. */
    private boolean released;
    private Standby standby = Standby.alone();
    /** Whether the last walk must still be looked at, whether it was fitted an older way, and from when. */
    private boolean again;
    private long againFrom;

    @Autowired
    public Walk(Placements placements, MoreSensors sensors, Standby standby, @Value("${home.sensor.walks-dir:}") String dir) {
        this(placements, sensors::numbers, sensors::reading, sensors.followed(), System::currentTimeMillis,
                dir.isBlank() ? null : Path.of(dir), Executors.newScheduledThreadPool(2, r -> {
                    Thread t = new Thread(r, "calibration-walk");
                    t.setDaemon(true);
                    return t;
                }));
        this.standby = standby;
        // A copy that waits for the house looks at it once it takes the house.
        this.again = standby.active();
        if (standby.active()) {
            take();
        }
        timer.scheduleAtFixedRate(this::safeTick, TICK, TICK, TimeUnit.MILLISECONDS);
        // Apart from the walk's own clock: fitting takes seconds, and a walk that begins meanwhile must be heard.
        timer.scheduleWithFixedDelay(this::refit, 1, 1, TimeUnit.SECONDS);
    }

    Walk(Placements placements, Supplier<List<Integer>> numbers, IntFunction<Reading> readings, int living, LongSupplier clock,
         Path dir, ScheduledExecutorService timer) {
        this.placements = placements;
        this.numbers = numbers;
        this.readings = readings;
        this.living = living;
        this.clock = clock;
        this.dir = dir;
        this.timer = timer;
        this.again = true;
        this.againFrom = clock.getAsLong() + SETTLE;
    }

    @PreDestroy
    void stopTimer() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    public synchronized View view() {
        List<Integer> sees = numbers.get().stream().filter(n -> people(n).stream().anyMatch(p -> WalkFit.within(p[1], p[2]))).toList();
        long hold = hold();
        int seconds = (int) (hold / 1000);
        int left = stage != Stage.HOLDING ? seconds : (int) Math.max(0, Math.ceilDiv(since + hold - clock.getAsLong(), 1000));
        return new View(stage, at, stage == Stage.NONE ? spots() : List.copyOf(dots), seconds, left, sees, found);
    }

    public synchronized View start() {
        mine();
        List<Dot> spots = spots();
        if (spots.stream().filter(d -> d.pose() == Pose.STAND).count() < LEAST) {
            throw new Refused("The home file names no spots to stand on");
        }
        clear();
        dots.addAll(spots);
        stage = Stage.GOING;
        keep();
        log.info("A calibration walk over {} dots begins", dots.size());
        return view();
    }

    /** How long the dot the walk is at takes. */
    private long hold() {
        return at < dots.size() && dots.get(at).pose() != Pose.STAND ? REST : HOLD;
    }

    /** The person is on the dot, or as near to it as they can get. */
    public synchronized View here(boolean near) {
        mine();
        if (stage != Stage.GOING) {
            throw new Refused("There is no dot to stand on now");
        }
        this.near = near;
        stage = Stage.HOLDING;
        since = touched = clock.getAsLong();
        keep();
        return view();
    }

    /** Nobody can stand on this one: on to the next dot. */
    public synchronized View skip() {
        mine();
        if (stage != Stage.GOING && stage != Stage.HOLDING) {
            throw new Refused("There is no dot to skip now");
        }
        dots.set(at, dots.get(at).as(Stood.NOT, List.of()));
        next();
        return view();
    }

    /** Back to the dot before, to stand on it again. */
    public synchronized View back() {
        mine();
        if (stage == Stage.HOLDING) {
            stage = Stage.GOING;
        } else if (stage == Stage.GOING && at > 0) {
            at--;
            dots.set(at, dots.get(at).as(null, List.of()));
            windows.remove(at);
        } else {
            throw new Refused("There is no dot before this one");
        }
        touched = clock.getAsLong();
        keep();
        return view();
    }

    public synchronized View stop() {
        mine();
        clear();
        keep();
        return view();
    }

    /** Refuses a step in the second or two between handing the house over and the page reaching the other copy. */
    private void mine() {
        if (released) {
            throw new Refused("One moment, the app is updating");
        }
    }

    /** Leaves the walk on the disk for the other copy, and still shows it until the page gets there. */
    @Override
    public synchronized void release() {
        if (!released && stage != Stage.NONE) {
            keep();
            log.info("Left the calibration walk at dot {} for the next copy", at + 1);
        }
        released = true;
        again = false;
    }

    /** Puts the walk as it is now on the disk, or takes it off once there is none. Called with the lock held. */
    private void keep() {
        if (dir == null) {
            return;
        }
        Path file = dir.resolve(OPEN);
        try {
            if (stage == Stage.NONE) {
                Files.deleteIfExists(file);
                return;
            }
            Files.createDirectories(dir);
            Path tmp = dir.resolve(OPEN + ".tmp");
            Files.writeString(tmp, json.writeValueAsString(new Open(stage, dots, windows, heard, at, touched, near, found)),
                    StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the calibration walk in {}: {}", dir, e.getMessage());
        }
    }

    /**
     * Goes on with the walk the copy before left, if it left one: a dot that was being read is read afresh, and places
     * that were being worked out are worked out again.
     */
    @Override
    public synchronized void take() {
        released = false;
        again = true;
        againFrom = clock.getAsLong() + SETTLE;
        clear();
        Path file = dir == null ? null : dir.resolve(OPEN);
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            Open o = json.readValue(Files.readString(file, StandardCharsets.UTF_8), Open.class);
            long now = clock.getAsLong();
            boolean walking = o.stage() == Stage.GOING || o.stage() == Stage.HOLDING;
            if (o.stage() == null || o.dots() == null || walking && now - o.touched() > IDLE) {
                Files.delete(file);
                return;
            }
            dots.addAll(o.dots());
            if (o.windows() != null) {
                windows.putAll(o.windows());
            }
            if (o.heard() != null) {
                heard.addAll(o.heard());
            }
            at = o.at();
            near = o.near();
            found = o.found();
            stage = o.stage();
            since = now;
            // When the last dot was done is what the finished walk goes by.
            touched = walking ? now : o.touched();
            log.info("Going on with the calibration walk at dot {}", at + 1);
        } catch (IOException | JacksonException e) {
            log.warn("Could not go on with the calibration walk in {}: {}", file, e.getMessage());
        }
    }

    private void clear() {
        stage = Stage.NONE;
        dots.clear();
        windows.clear();
        heard.clear();
        found = null;
        at = 0;
        touched = clock.getAsLong();
    }

    private void next() {
        at++;
        stage = at < dots.size() ? Stage.GOING : Stage.WORKING;
        touched = clock.getAsLong();
        keep();
    }

    private void safeTick() {
        try {
            tick();
        } catch (RuntimeException e) {
            log.warn("The calibration walk failed: {}", e.toString(), e);
            synchronized (this) {
                if (!released) {
                    stop();
                }
            }
        }
    }

    /** Five times a second while a walk is on: hears every sensor, and finishes a dot that has been read. */
    void tick() {
        synchronized (this) {
            if (released || stage == Stage.NONE || stage == Stage.DONE) {
                return;
            }
            long now = clock.getAsLong();
            if (stage != Stage.WORKING && now - touched > IDLE) {
                log.info("The calibration walk was left alone for ten minutes and is over");
                clear();
                keep();
                return;
            }
            if (stage != Stage.WORKING) {
                for (int n : numbers.get()) {
                    List<double[]> people = people(n);
                    if (!people.isEmpty()) {
                        heard.add(new Heard(now, n, people));
                    }
                }
            }
            if (stage == Stage.HOLDING && now - since >= hold()) {
                List<Integer> seen = numbers.get().stream().filter(n -> !slots(heard, n, since - BEFORE, now).isEmpty()).toList();
                // Someone standing is waited for a little longer; someone lying still may well be seen by no tracker.
                if (seen.isEmpty() && dots.get(at).pose() == Pose.STAND && now - since < HOLD_MOST) {
                    return;
                }
                dots.set(at, dots.get(at).as(near ? Stood.NEAR : Stood.ON, seen));
                windows.put(at, new long[] {since - BEFORE, now});
                next();
            }
            if (stage != Stage.WORKING) {
                return;
            }
        }
        List<Found> result = work();
        synchronized (this) {
            if (stage == Stage.WORKING && !released) {
                found = result;
                stage = Stage.DONE;
                keep();
            }
        }
    }

    /** Everyone a sensor holds now, as {slot, x, y}. */
    private List<double[]> people(int n) {
        Reading r = readings.apply(n);
        return r == null || !r.online() || r.tracker() == null ? List.of()
                : r.tracker().targets().stream().map(t -> new double[] {t.n(), t.x(), t.y()}).toList();
    }

    /**
     * Each slot a sensor held someone in long enough between two moments: the middle of what it read, {x, y}. What it
     * read from beyond its reach is left out, so a dot seen only from there counts as not seen.
     */
    private static List<double[]> slots(List<Heard> heard, int n, long from, long to) {
        Map<Integer, List<double[]>> by = new TreeMap<>();
        for (Heard h : heard) {
            if (h.sensor() == n && h.at() >= from && h.at() <= to) {
                h.people().stream().filter(p -> WalkFit.within(p[1], p[2]))
                        .forEach(p -> by.computeIfAbsent((int) p[0], k -> new ArrayList<>()).add(p));
            }
        }
        return by.values().stream().filter(l -> l.size() >= LOOKS).map(l -> new double[] {middle(l, 1), middle(l, 2)}).toList();
    }

    private static double middle(List<double[]> l, int i) {
        double[] v = l.stream().mapToDouble(p -> p[i]).sorted().toArray();
        return v.length % 2 == 1 ? v[v.length / 2] : (v[v.length / 2 - 1] + v[v.length / 2]) / 2;
    }

    /**
     * Places the sensors by what the walk heard, keeps the places that hold up, and says what came of each. Null once the
     * other copy has the house: that one works them out itself.
     */
    private List<Found> work() {
        Saved s;
        Path file;
        synchronized (this) {
            // Its file goes by when the last dot was done. It is there already when the app stopped while working this out,
            // and says how the sensors were before the walk, which the places may no longer do.
            file = dir == null ? null : dir.resolve("walk-" + touched + ".json");
            Saved before = read(file);
            s = before != null ? before : new Saved(touched, living, placements.current(), placements.others(), numbers.get(), List.copyOf(dots),
                    new TreeMap<>(windows), List.copyOf(heard), WalkFit.VERSION, null).where(placements::known);
        }
        if (s.found() != null) {
            return s.found();
        }
        // Before the fitting, so what was heard is kept even if that fails.
        write(file, s);
        Fitted f = fitted(s);
        synchronized (this) {
            return released ? null : placed(s, f, file);
        }
    }

    /** Called with the lock held, so the house does not change hands meanwhile. */
    private List<Found> placed(Saved s, Fitted f, Path file) {
        Long last = placements.state().walked();
        if (f.told() && (last == null || last < s.at())) {
            Found own = f.of(living);
            boolean moved = own != null && own.placed();
            Map<Integer, Placement> others = new TreeMap<>(f.placed());
            others.remove(living);
            placements.walked(s.at(), moved ? f.placed().get(living) : null, own == null ? 0 : own.dots(), moved ? own.after() : 0, others);
        }
        placements.seemMoved(f.moved());
        write(file, s.fittedNow(f.found()));
        return f.found();
    }

    /**
     * Fits the last walk again when that was done an older way, so a better way of fitting needs no new walk. Once for
     * each way of fitting, by the copy that has the house, and never while someone is walking.
     */
    void refit() {
        synchronized (this) {
            if (!again || released || walking() || !standby.active() || clock.getAsLong() < againFrom) {
                return;
            }
            again = false;
        }
        try {
            Path file = newest();
            if (file == null) {
                return;
            }
            Saved s = json.readValue(Files.readString(file, StandardCharsets.UTF_8), Saved.class);
            Placements.State kept = placements.state();
            boolean later = kept.walked() != null && kept.walked() >= s.at();
            // The second: its places are in use already, and only its file could not be written. The third: the places
            // are from a walk after this one, whose own file is not there.
            if (s.fitter() != null && s.fitter() >= WalkFit.VERSION || later && kept.fitter() != null && kept.fitter() >= WalkFit.VERSION
                    || later && kept.walked() - s.at() > IDLE) {
                return;
            }
            if (s.placement() == null || s.others() == null || s.dots() == null || s.windows() == null || s.heard() == null
                    || s.living() != living) {
                log.warn("The last calibration walk cannot be fitted again: {} is not complete, or another sensor is the living room's now", file);
                return;
            }
            // Where the sensors hang is not the walk's to say: that is known by hand, also since the walk.
            s = s.where(placements::known);
            Fitted f = fitted(s);
            synchronized (this) {
                if (released || walking()) {
                    // The other copy has the house, or a new walk began: this one is looked at again after it.
                    again = !released;
                    return;
                }
                if (f.told()) {
                    apply(s, f);
                }
                placements.seemMoved(f.moved());
                if (stage == Stage.DONE) {
                    found = f.found();
                    keep();
                }
                write(file, s.fittedNow(f.found()));
            }
            log.info("Fitted the last calibration walk again, the new way ({})", WalkFit.VERSION);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not fit the last calibration walk again; the sensors stay where they are: {}", e.toString(), e);
        }
    }

    /**
     * Leaves every sensor as the walk would have left it had it been fitted this way at once. One that is not aimed anew
     * goes back to how it was said to face before the walk: what the older fit made of it did not hold up.
     */
    private void apply(Saved s, Fitted f) {
        Map<Integer, Placement> to = new TreeMap<>(s.others());
        to.put(living, s.placement());
        to.putAll(f.placed());
        Placement mine = to.remove(living);
        Map<Integer, Placement> now = placements.others();
        to.entrySet().removeIf(e -> e.getValue().equals(now.get(e.getKey())));
        Found own = f.of(living);
        // A walk's time as the reminders know it: older releases took it a moment after the file's own.
        Long walked = placements.state().walked();
        long walk = walked != null && walked >= s.at() ? walked : s.at();
        placements.refitted(clock.getAsLong(), walk, mine.equals(placements.current()) ? null : mine, own == null ? 0 : own.dots(),
                own == null || own.after() == null ? 0 : own.after(), to);
    }

    /** Whether someone is on a walk, or its places are being worked out. */
    private boolean walking() {
        return stage != Stage.NONE && stage != Stage.DONE;
    }

    /** The file of the last walk, or null. */
    private Path newest() throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(f -> WALK.matcher(f.getFileName().toString()).matches())
                    .max(Comparator.comparingLong(f -> Long.parseLong(f.getFileName().toString().replaceAll("\\D", "")))).orElse(null);
        }
    }

    /**
     * What a walk says of how the sensors face, lean and read, from what it heard and where they hang.
     */
    static Fitted fitted(Saved walk) {
        List<WalkFit.Dot> spots = new ArrayList<>();
        List<WalkFit.Sight> sights = new ArrayList<>();
        List<Integer> all = walk.all();
        for (Map.Entry<Integer, long[]> e : walk.windows().entrySet()) {
            long[] w = e.getValue();
            Dot d = walk.dots().get(e.getKey());
            if (d.pose() != Pose.STAND) {
                continue;
            }
            for (int n : all) {
                List<double[]> seen = slots(walk.heard(), n, w[0], w[1]);
                if (!seen.isEmpty()) {
                    sights.add(new WalkFit.Sight(spots.size(), n, seen));
                }
            }
            spots.add(new WalkFit.Dot(d.x(), d.z(), d.stood() == Stood.NEAR ? WalkFit.Dot.NEAR : WalkFit.Dot.ON));
        }
        List<WalkFit.Pair> pairs = shared(walk);
        Map<Integer, Placement> was = new TreeMap<>(walk.others());
        was.put(walk.living(), walk.placement());
        was.keySet().retainAll(all);
        // One nobody ever said the place of cannot be aimed, and says nothing of the others.
        List<Integer> hung = List.copyOf(was.keySet());
        WalkFit fit = new WalkFit(spots, sights, pairs, was);
        Set<Integer> moved = new TreeSet<>(), kept = new HashSet<>();
        Map<Integer, List<WalkFit.Sight>> own = new TreeMap<>();
        for (int n : hung) {
            own.put(n, sights.stream().filter(s -> s.sensor() == n).toList());
            if (own.get(n).size() < LEAST) {
                kept.add(n);
            }
        }
        Map<Integer, Double> before = new TreeMap<>(), after = new TreeMap<>();
        for (int n : hung) {
            before.put(n, fit.off(was.get(n), own.get(n)));
        }
        after.putAll(without(fit, kept, own, spots.size()));
        // The one furthest off first, and the others again without it: where one was moved, it pulls the others along.
        for (Integer lost; (lost = lost(after, own, kept)) != null; ) {
            moved.add(lost);
            kept.add(lost);
            fit = new WalkFit(spots, sights.stream().filter(s -> !moved.contains(s.sensor())).toList(),
                    pairs.stream().filter(p -> !moved.contains(p.a()) && !moved.contains(p.b())).toList(), was);
            after.putAll(without(fit, kept, own, spots.size()));
        }
        // And once more without the sensors that did no better.
        Set<Integer> worse = new HashSet<>();
        for (int n : hung) {
            if (!kept.contains(n) && (after.get(n) > before.get(n) - BETTER || after.get(n) > GOOD)) {
                worse.add(n);
            }
        }
        if (!worse.isEmpty()) {
            kept.addAll(worse);
            after.putAll(without(fit, kept, own, spots.size()));
            for (int n : hung) {
                if (!kept.contains(n) && (after.get(n) > before.get(n) - BETTER || after.get(n) > GOOD)) {
                    kept.add(n);
                }
            }
        }
        Map<Integer, Placement> now = fit.fit(kept, -1);
        List<Found> out = new ArrayList<>();
        for (int n : all) {
            if (!hung.contains(n)) {
                out.add(new Found(n, (int) sights.stream().filter(s -> s.sensor() == n).count(), null, null, Outcome.UNKNOWN));
                continue;
            }
            boolean placed = !kept.contains(n);
            int seen = own.get(n).size();
            Outcome outcome = seen == 0 ? Outcome.UNSEEN : seen < LEAST ? Outcome.FEW : placed ? Outcome.PLACED
                    : moved.contains(n) ? Outcome.MOVED
                    : before.get(n) <= GOOD ? Outcome.KEPT : Outcome.UNSURE;
            out.add(new Found(n, seen, seen == 0 ? null : before.get(n), seen == 0 ? null : placed ? after.get(n) : before.get(n), outcome));
        }
        now.keySet().removeAll(kept);
        log.info("The calibration walk found {}, from {} dots and {} shared moments", out, spots.size(), pairs.size());
        return new Fitted(out, now);
    }

    /** How far off (m) each sensor that is free is on dots it was not told about: each dot left out in turn. */
    private static Map<Integer, Double> without(WalkFit fit, Set<Integer> kept, Map<Integer, List<WalkFit.Sight>> own, int dots) {
        Map<Integer, double[]> sum = new TreeMap<>();
        for (int d = 0; d < dots; d++) {
            int left = d;
            Map<Integer, Placement> p = fit.fit(kept, d);
            own.forEach((n, l) -> l.stream().filter(s -> s.dot() == left && !kept.contains(n)).forEach(s -> {
                double[] t = sum.computeIfAbsent(n, k -> new double[2]);
                t[0] += fit.miss(p.get(n), s);
                t[1]++;
            }));
        }
        Map<Integer, Double> out = new TreeMap<>();
        sum.forEach((n, t) -> out.put(n, t[0] / t[1]));
        return out;
    }

    /** The free sensor furthest off, when that is so far that it seems to have been moved; else null. */
    private static Integer lost(Map<Integer, Double> after, Map<Integer, List<WalkFit.Sight>> own, Set<Integer> kept) {
        return after.entrySet().stream().filter(e -> !kept.contains(e.getKey())).max(Map.Entry.comparingByValue())
                .filter(e -> e.getValue() > LOST && own.get(e.getKey()).size() >= LOST_LEAST).map(Map.Entry::getKey).orElse(null);
    }

    /** The moments two sensors each held just one person, one a second for each two; none read from beyond a sensor's reach. */
    private static List<WalkFit.Pair> shared(Saved walk) {
        Map<Long, Map<Integer, double[]>> looks = new TreeMap<>();
        // Not while sitting or lying: a body lower down is read nearer than it is.
        List<long[]> resting = walk.windows().entrySet().stream()
                .filter(e -> walk.dots().get(e.getKey()).pose() != Pose.STAND).map(Map.Entry::getValue).toList();
        for (Heard h : walk.heard()) {
            if (h.people().size() == 1 && WalkFit.within(h.people().getFirst()[1], h.people().getFirst()[2])
                    && resting.stream().noneMatch(w -> h.at() >= w[0] && h.at() <= w[1])) {
                double[] p = h.people().getFirst();
                looks.computeIfAbsent(h.at(), k -> new TreeMap<>()).put(h.sensor(), new double[] {p[1], p[2]});
            }
        }
        List<WalkFit.Pair> out = new ArrayList<>();
        Map<List<Integer>, Long> last = new LinkedHashMap<>();
        looks.forEach((t, by) -> {
            List<Integer> who = List.copyOf(by.keySet());
            for (int i = 0; i < who.size(); i++) {
                for (int k = i + 1; k < who.size(); k++) {
                    List<Integer> two = List.of(who.get(i), who.get(k));
                    if (t - last.getOrDefault(two, 0L) >= APART) {
                        last.put(two, t);
                        out.add(new WalkFit.Pair(two.get(0), by.get(two.get(0)), two.get(1), by.get(two.get(1))));
                    }
                }
            }
        });
        return out;
    }

    /** What {@link #write} left there, or null. */
    private Saved read(Path file) {
        if (file == null || !Files.exists(file)) {
            return null;
        }
        try {
            return json.readValue(Files.readString(file, StandardCharsets.UTF_8), Saved.class);
        } catch (IOException | JacksonException e) {
            log.warn("Could not read what the walk heard in {}: {}", file, e.getMessage());
            return null;
        }
    }

    /** What the walk heard and what came of it, one file a walk, to be fitted again later. */
    private void write(Path file, Saved walk) {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(dir);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, json.writeValueAsString(walk), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep what the walk heard in {}: {}", dir, e.getMessage());
        }
    }

    /** The dots to stand on, in walking order: the home file's, else the middle of each area; then where to sit and lie. */
    private static List<Dot> spots() {
        Home.Plan plan = Home.get().plan();
        List<double[]> stand = Home.get().stand();
        if (stand == null) {
            stand = plan == null || plan.areas() == null ? List.of() : plan.areas().stream().map(Home.Area::at).toList();
        }
        List<Dot> out = new ArrayList<>();
        stand.forEach(s -> out.add(new Dot(s[0], s[1], FloorPlan.room(s), Pose.STAND, null, null, List.of())));
        if (Home.get().rest() != null) {
            for (Home.Rest r : Home.get().rest()) {
                Pose pose = "LIE".equalsIgnoreCase(r.pose()) ? Pose.LIE : Pose.SIT;
                out.add(new Dot(r.at()[0], r.at()[1], FloorPlan.room(r.at()), pose, r.name(), null, List.of()));
            }
        }
        return out;
    }
}
