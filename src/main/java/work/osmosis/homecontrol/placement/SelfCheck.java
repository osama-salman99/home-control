package work.osmosis.homecontrol.placement;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.home.Home;
import work.osmosis.homecontrol.sensor.MoreSensors;

/**
 * Keeps a calibration from going stale between walks. Each night it goes through the last day's recordings for the
 * moments two sensors each held exactly one person, close enough together to be the same one, and looks at how far
 * apart the two put them. That says how well the sensors agree, with nobody doing anything for it.
 *
 * <p>Two things come of it. A small correction of how the sensors face, lean and read, never of where they hang: what
 * makes them agree best ({@link WalkFit#nudge}), worked out from half of the moments and used only when it also does
 * better on the other half, a few degrees a night at most, and never far from what the walk found. And a word to the
 * person: when the sensors disagree far more than they did after the walk two nights running, or would need a bigger
 * correction than this may make, one of them seems to have been moved or turned ({@link #wantsWalk}, {@link #moved}).
 * A walk aims it again; if it was moved, only the person can say where it hangs now.
 *
 * <p>This holds a calibration, it cannot make one, so it does nothing until a walk has been done.
 */
@Service
public class SelfCheck implements Handover {

    private static final Logger log = LoggerFactory.getLogger(SelfCheck.class);

    /** A stretch of the recordings, one look every {@code step} ms. */
    interface Recorded {
        List<MoreSensors.HomeMoment> from(long at, int count, long step);
    }

    /**
     * One night's look: when, how many shared moments it found, how far apart (m, the middle one) each two sensors put
     * the same person ("1-3"), over all of them together, and whether it corrected the places.
     */
    public record Night(long at, int moments, Map<String, Double> apart, Double all, boolean corrected) {
    }

    /**
     * What is kept: the walk this belongs to, how far apart the sensors were on the first night after it, the last
     * nights, newest first, whether a walk is wanted, and which way of fitting made the walk's places (null: the first).
     * Last, how far apart each two sensors were on the first night after the walk that they shared enough moments; and
     * the sensors that seem to have been moved or turned when a walk is wanted (null or none: it cannot tell which).
     */
    public record State(Long walk, Double first, List<Night> nights, boolean wantsWalk, Integer fitter,
                        Map<String, Double> firstApart, List<Integer> moved) {
        /** Whether this is about the places the sensors have now: of the same walk, fitted the same way. */
        boolean of(Placements.State p) {
            return walk != null && walk.equals(p.walked()) && Objects.equals(fitter, p.fitter());
        }
    }

    private record Shared(long at, WalkFit.Pair pair) {
    }

    /** One look a second, an hour of the recordings at a time. */
    static final long STEP = 1000;
    static final int HOUR = 3600;
    /** Two sensors' sightings this close (m) are taken to be the same person; further, to be two people. */
    static final double SAME = 2.5;
    /** Only moments this close (m) are fitted to: a correction is small, so what it fits to is near already. */
    static final double NEAR = 1.5;
    /** Fewer shared moments than this in a day say too little to go by. */
    static final int LEAST = 300;
    /** The most moments fitted to, spread evenly over the day. */
    static final int FIT_MOST = 2000;
    /** A correction must do better on the moments it was not worked out from by this much (m) and this share. */
    static final double GAIN = 0.02, GAIN_SHARE = 0.05;
    /** The most one night may turn a sensor and lean it (degrees), and change how it reads distances (m) and directions. */
    static final double STEP_TURN = 3, STEP_LEAN = 1.5, STEP_OFFSET = 0.03, STEP_BEARING = 0.03;
    /** The furthest the nights together may take a sensor from what the walk found; needing more wants a walk. */
    static final double FAR_TURN = 12, FAR_LEAN = 6, FAR_OFFSET = 0.15, FAR_BEARING = 0.15;
    /** A walk is wanted when the sensors are this many times further apart than after the walk, and by this much (m). */
    static final double WORSE = 2, WORSE_BY = 0.25;
    /** The same for just two of them (m): more, for they share fewer moments, and people in two rooms weigh heavier. */
    static final double PAIR_WORSE_BY = 0.5;
    /** The hours of the night, in the home's time, in which it looks. */
    static final int FROM = 3, UNTIL = 6;
    static final int KEEP = 30;

    private final Placements placements;
    private final Recorded recorded;
    private final int living;
    private final Path file;
    private final Supplier<Instant> clock;
    private final ObjectMapper json = new ObjectMapper();
    private Standby standby = Standby.alone();
    private State state = new State(null, null, List.of(), false, null, null, null);

    @Autowired
    public SelfCheck(Placements placements, MoreSensors sensors, Standby standby,
                     @Value("${home.sensor.self-check-file:data/self-check.json}") String file) {
        this(placements, sensors::homeSampled, sensors.followed(), file.isBlank() ? null : Path.of(file), Instant::now);
        this.standby = standby;
    }

    SelfCheck(Placements placements, Recorded recorded, int living, Path file, Supplier<Instant> clock) {
        this.placements = placements;
        this.recorded = recorded;
        this.living = living;
        this.file = file;
        this.clock = clock;
        load();
    }

    @Override
    public synchronized void take() {
        load();
    }

    public synchronized State state() {
        return state;
    }

    /** Whether the sensors have come to disagree so much that only a walk puts it right; over once one is done. */
    public synchronized boolean wantsWalk() {
        return state.wantsWalk() && state.of(placements.state());
    }

    /** The sensors that seem to have been moved or turned, while a walk is wanted; none when it cannot tell which. */
    public synchronized List<Integer> moved() {
        return wantsWalk() && state.moved() != null ? state.moved() : List.of();
    }

    /** Each hour: in the small hours, once a night. */
    @Scheduled(fixedRate = 3_600_000, initialDelay = 600_000)
    void look() {
        try {
            Instant now = clock.get();
            int hour = now.atZone(Home.zoneId()).getHour();
            if (!standby.active() || hour < FROM || hour >= UNTIL || placements.state().walked() == null) {
                return;
            }
            LocalDate today = now.atZone(Home.zoneId()).toLocalDate();
            synchronized (this) {
                if (!state.nights().isEmpty() && today.equals(
                        Instant.ofEpochMilli(state.nights().getFirst().at()).atZone(Home.zoneId()).toLocalDate())) {
                    return;
                }
            }
            check();
        } catch (RuntimeException e) {
            log.warn("The nightly look at the sensors failed: {}", e.toString(), e);
        }
    }

    /** Looks at the last day, corrects the places if that holds up, and keeps what it found. */
    synchronized Night check() {
        long now = clock.get().toEpochMilli();
        Placements.State places = placements.state();
        Long walk = places.walked();
        if (walk == null) {
            return null;
        }
        // A new walk, or the last one fitted again, starts afresh: how far apart the sensors were before says nothing now.
        State s = state.of(places) ? state : new State(walk, null, List.of(), false, places.fitter(), null, null);
        Map<Integer, Placement> at = placements.all(living);
        // Only what was recorded since the walk: before it the sensors hung, or were taken to hang, elsewhere.
        List<Shared> shared = gather(Math.max(now - 24L * HOUR * 1000, walk), now, at);
        if (!standby.active()) {
            // Handed over while going through the day, which takes a while: the other copy looks tonight itself.
            return null;
        }
        Map<String, Double> apart = apart(shared, at);
        Double all = shared.size() < LEAST ? null : middle(shared.stream().map(p -> off(p.pair(), at)).toList());
        Map<String, Double> known = s.firstApart() == null ? Map.of() : s.firstApart();
        // Far worse all at once is no drift: one was moved or turned, or there were guests. The others must not follow it.
        boolean bad = worse(all, apart, s.first(), known);
        boolean corrected = false;
        List<Integer> far = List.of();
        if (all != null) {
            List<Shared> near = shared.stream().filter(p -> off(p.pair(), at) < NEAR).toList();
            // Alternate minutes: neighbouring seconds are the same step of the same walk across the room.
            List<WalkFit.Pair> learn = thin(near.stream().filter(p -> p.at() / 60_000 % 2 == 0).map(Shared::pair).toList());
            List<WalkFit.Pair> test = near.stream().filter(p -> p.at() / 60_000 % 2 == 1).map(Shared::pair).toList();
            if (learn.size() >= LEAST / 4 && test.size() >= LEAST / 4) {
                Map<Integer, Placement> next = stepped(at, WalkFit.nudge(learn, at));
                double before = mean(test, at), after = mean(test, next);
                if (after < before - Math.max(GAIN, GAIN_SHARE * before)) {
                    far = tooFar(next);
                    if (far.isEmpty() && !bad && !s.wantsWalk()) {
                        Map<Integer, Placement> others = new TreeMap<>(next);
                        others.remove(living);
                        others.entrySet().removeIf(e -> e.getValue().equals(at.get(e.getKey())));
                        placements.nudged(now, next.get(living).equals(at.get(living)) ? null : next.get(living), near.size(), after, others);
                        corrected = true;
                        log.info("The nightly look brought the sensors from {} m apart to {} m, over {} shared moments",
                                round(before), round(after), near.size());
                    }
                }
            }
        }
        Map<String, Double> pairs = bad ? new TreeMap<>() : new TreeMap<>(apart);
        pairs.putAll(known);
        Double first = s.first() != null ? s.first() : all == null ? null : Double.valueOf(round(all));
        List<Night> nights = new ArrayList<>(KEEP);
        Night night = new Night(now, shared.size(), apart, all == null ? null : round(all), corrected);
        nights.add(night);
        s.nights().stream().limit(KEEP - 1).forEach(nights::add);
        // Two nights running, so one evening with guests walking about in two rooms calls for nothing.
        boolean wants = !far.isEmpty() || (nights.size() >= 2 && bad && worse(nights.get(1).all(), nights.get(1).apart(), first, pairs));
        List<Integer> moved = wants ? odd(night, first, pairs) : List.of();
        if (moved.isEmpty() && far.size() <= 2) {
            moved = far;
        }
        if (wants && !s.wantsWalk()) {
            log.info("The sensors have come to disagree ({} m apart, {} after the walk); {} seem to have been moved or turned", night.all(), first,
                    moved.isEmpty() ? "it cannot tell which" : moved);
        }
        state = new State(walk, first, List.copyOf(nights), wants, places.fitter(), Map.copyOf(pairs), moved);
        save();
        return night;
    }

    /**
     * Whether the sensors were much further apart than after the walk: over all of them together, or just two of them.
     * One moved sensor may share so few moments with the others that it does not show in all of them together.
     */
    private static boolean worse(Double all, Map<String, Double> apart, Double first, Map<String, Double> pairs) {
        return all != null && first != null && (all > Math.max(first * WORSE, first + WORSE_BY)
                || apart.entrySet().stream().anyMatch(e -> {
                    double was = pairs.getOrDefault(e.getKey(), e.getValue());
                    return e.getValue() > Math.max(was * WORSE, was + PAIR_WORSE_BY);
                }));
    }

    /**
     * The sensors that are in the most pairs that came apart and the fewest that did not: one when it can tell, two
     * when it is one of those, none when it could be any. Two that
     * shared too little before are taken to have been as far apart as all of them together.
     */
    private static List<Integer> odd(Night n, Double first, Map<String, Double> pairs) {
        Map<Integer, Integer> score = new TreeMap<>();
        n.apart().forEach((two, now) -> {
            double was = pairs.getOrDefault(two, first == null ? now : first);
            int bad = now > Math.max(was * WORSE, was + WORSE_BY) ? 1 : -1;
            for (String one : two.split("-")) {
                score.merge(Integer.valueOf(one), bad, Integer::sum);
            }
        });
        int most = score.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        List<Integer> out = most <= 0 ? List.of()
                : score.entrySet().stream().filter(e -> e.getValue() == most).map(Map.Entry::getKey).toList();
        return out.size() > 2 ? List.of() : out;
    }

    /**
     * The moments of a stretch in which two sensors each held one person, near enough together to be the same one; none
     * read from beyond a sensor's reach ({@link WalkFit#REACH}), where it may hold someone who is not there.
     */
    private List<Shared> gather(long from, long until, Map<Integer, Placement> at) {
        List<Shared> out = new ArrayList<>();
        for (long t = from; t < until; t += HOUR * 1000L) {
            int count = (int) Math.min(HOUR, (until - t) / STEP);
            for (MoreSensors.HomeMoment m : recorded.from(t, count, STEP)) {
                List<MoreSensors.Live> one = m.sensors().stream().filter(l -> l.seen() != null && l.seen().people().size() == 1
                        && WalkFit.within(l.seen().people().getFirst().x(), l.seen().people().getFirst().y())
                        && at.containsKey(l.number())).toList();
                for (int i = 0; i < one.size(); i++) {
                    for (int k = i + 1; k < one.size(); k++) {
                        MoreSensors.Live a = one.get(i), b = one.get(k);
                        WalkFit.Pair pair = a.number() < b.number() ? pair(a, b) : pair(b, a);
                        if (off(pair, at) < SAME) {
                            out.add(new Shared(m.at(), pair));
                        }
                    }
                }
            }
        }
        return out;
    }

    private static WalkFit.Pair pair(MoreSensors.Live a, MoreSensors.Live b) {
        MoreSensors.Spot p = a.seen().people().getFirst(), q = b.seen().people().getFirst();
        return new WalkFit.Pair(a.number(), new double[] {p.x(), p.y()}, b.number(), new double[] {q.x(), q.y()});
    }

    /** How far apart (m) two sensors hanging at {@code at} put the person of a shared moment. */
    private static double off(WalkFit.Pair p, Map<Integer, Placement> at) {
        double[] a = at.get(p.a()).floor(p.atA()[0], p.atA()[1]), b = at.get(p.b()).floor(p.atB()[0], p.atB()[1]);
        return Math.hypot(a[0] - b[0], a[1] - b[1]);
    }

    private static double mean(List<WalkFit.Pair> pairs, Map<Integer, Placement> at) {
        return pairs.stream().mapToDouble(p -> off(p, at)).average().orElse(0);
    }

    private static double middle(List<Double> all) {
        double[] v = all.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        return v.length % 2 == 1 ? v[v.length / 2] : (v[v.length / 2 - 1] + v[v.length / 2]) / 2;
    }

    /** The middle distance for each two sensors that shared enough moments. */
    private static Map<String, Double> apart(List<Shared> shared, Map<Integer, Placement> at) {
        Map<String, List<Double>> by = new TreeMap<>();
        shared.forEach(p -> by.computeIfAbsent(p.pair().a() + "-" + p.pair().b(), k -> new ArrayList<>()).add(off(p.pair(), at)));
        Map<String, Double> out = new TreeMap<>();
        by.forEach((k, v) -> {
            if (v.size() >= LEAST / 5) {
                out.put(k, round(middle(v)));
            }
        });
        return out;
    }

    private static List<WalkFit.Pair> thin(List<WalkFit.Pair> all) {
        if (all.size() <= FIT_MOST) {
            return all;
        }
        List<WalkFit.Pair> out = new ArrayList<>(FIT_MOST);
        for (int i = 0; i < FIT_MOST; i++) {
            out.add(all.get((int) ((long) i * all.size() / FIT_MOST)));
        }
        return out;
    }

    /** {@code to}, with no sensor taken further from {@code from} than one night may; each stays where it hangs. */
    static Map<Integer, Placement> stepped(Map<Integer, Placement> from, Map<Integer, Placement> to) {
        Map<Integer, Placement> out = new TreeMap<>();
        to.forEach((n, p) -> {
            Placement was = from.get(n);
            double turn = Math.clamp(Math.IEEEremainder(p.facing() - was.facing(), 360), -STEP_TURN, STEP_TURN);
            out.put(n, new Placement(was.x(), was.z(), was.height(),
                    turn == 0 ? was.facing() : Math.IEEEremainder(was.facing() + turn, 360),
                    was.lean() + Math.clamp(p.lean() - was.lean(), -STEP_LEAN, STEP_LEAN),
                    was.offset() + Math.clamp(p.offset() - was.offset(), -STEP_OFFSET, STEP_OFFSET),
                    was.bearing() + Math.clamp(p.bearing() - was.bearing(), -STEP_BEARING, STEP_BEARING)));
        });
        return out;
    }

    /** The sensors this would take further from what the walk found than nightly corrections may go. */
    private List<Integer> tooFar(Map<Integer, Placement> next) {
        Map<Integer, Placement> walked = placements.state().walkedAt();
        if (walked == null) {
            return List.of();
        }
        return next.entrySet().stream().filter(e -> {
            Placement w = walked.get(e.getKey() == living ? 0 : e.getKey()), p = e.getValue();
            return w != null && (Math.abs(Math.IEEEremainder(p.facing() - w.facing(), 360)) > FAR_TURN
                    || Math.abs(p.lean() - w.lean()) > FAR_LEAN || Math.abs(p.offset() - w.offset()) > FAR_OFFSET
                    || Math.abs(p.bearing() - w.bearing()) > FAR_BEARING);
        }).map(Map.Entry::getKey).toList();
    }

    private static double round(double m) {
        return Math.round(m * 100) / 100.0;
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            State s = json.readValue(Files.readString(file, StandardCharsets.UTF_8), State.class);
            state = new State(s.walk(), s.first(), s.nights() == null ? List.of() : List.copyOf(s.nights()), s.wantsWalk(), s.fitter(), s.firstApart(), s.moved());
        } catch (IOException | JacksonException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
        }
    }

    private void save() {
        if (file == null) {
            return;
        }
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, json.writeValueAsString(state), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the nightly look in {}: {}", file, e.getMessage());
        }
    }
}
