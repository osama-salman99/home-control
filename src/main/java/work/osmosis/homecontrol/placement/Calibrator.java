package work.osmosis.homecontrol.placement;

import work.osmosis.homecontrol.home.Home;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import work.osmosis.homecontrol.handover.Standby;

/**
 * Keeps the living room's sensor placed, on its own. Every few minutes it reads the week the recorder keeps and
 * looks for signs the sensor was moved: it went offline for a while (unplugged to be moved), what's right in front of
 * it started echoing differently, or the empty room did. From then on it waits for the spots people stay at and fits them to the spots known
 * from before ({@link Fit}). When it is sure, it moves the sensor there and keeps a line saying so; when the fit puts
 * the sensor where it already was, nothing changes. Once a night it also checks the last day against the days before,
 * for a move it didn't notice. The Recalibrate button starts the same from that moment, for a move it can't see.
 */
@Service
public class Calibrator {

    private static final Logger log = LoggerFactory.getLogger(Calibrator.class);
    static final long HOUR = 3_600_000, DAY = 24 * HOUR;
    /** How often it looks. */
    static final Duration EVERY = Duration.ofMinutes(5);
    /** The night's check runs in this hour, at home. */
    static final int NIGHT_HOUR = 4;
    /** Two stays this close (metres) are the same spot. */
    static final double SAME_SPOT = 0.6;
    /** A spot known from before must have come back at least this often, so a one-off isn't an anchor. */
    static final int VISITS = 2;
    /** A fit this close to where it stands (see {@link Placement#distance}) means it hasn't moved. */
    static final double MOVED = 0.2;
    /**
     * The empty room echoes differently when the still echo, summed over the bands, is this far from how it echoed
     * before, for {@link #ECHO_RUN} hours running, with at least {@link #ECHO_HOURS} hours to compare with. Something
     * left standing in the room changes it too, for a while: an hour or two, and then it goes back.
     * So it takes three, and once the echo is back to how it was, the sensor is taken to be where it was.
     */
    static final double ECHO_SHIFT = 25;
    static final int ECHO_HOURS = 6, ECHO_SECONDS = 300, ECHO_RUN = 3;
    static final String ECHOED = "the empty room started to echo differently";
    /**
     * What's right in front of it echoes differently when the stretches of {@link Tape#WINDOW} are further from how it
     * echoed in the {@link #NEAR_BEFORE} stretches before than half of that, and at least {@link #NEAR_FLOOR}, for
     * {@link #NEAR_RUN} stretches running. A sensor left where it stands stays well within that for days; one moved
     * without being unplugged sees its nearest bands drop to about nothing, so this sees a move 20 minutes in, where
     * the empty room's echo takes three hours.
     */
    static final double NEAR_SHARE = 0.5, NEAR_FLOOR = 3;
    static final int NEAR_BEFORE = 72, NEAR_RUN = 4;
    static final String NEARED = "what's right in front of it started to echo differently";
    /** Someone said it was moved (the "I moved it" button), and said it stays put (Stop). */
    static final String PRESSED = "you said you had moved it", STOPPED = "you stopped it, so it stays where it was";
    /** A press of the button finds a move this recent by itself (it went offline), rather than starting from now. */
    static final long RECENT = HOUR;

    /**
     * A stay this close to the sensor is the tracker's own noise (it sometimes reports a target right on itself), and
     * one beyond the outer walls is a reflection off a window, which moves with the sensor: neither makes an anchor.
     */
    static final double CLOSE = 0.3;

    /** What it last found, for the page: how many spots it has seen since it seemed to move, of how many it needs. */
    public record Progress(int spots, int needed) {
    }

    private final Placements placements;
    private final Path dir;
    private final Clock clock;
    private final ScheduledExecutorService timer;
    private final Map<Path, Tape> finished = new HashMap<>();
    private LocalDate nightDone;
    private volatile Progress progress = new Progress(0, Fit.SPOTS);
    private Standby standby = Standby.alone();

    @Autowired
    public Calibrator(Placements placements, @Value("${home.sensor.record-dir:}") String dir, Standby standby) {
        this(placements, dir.isBlank() ? null : Path.of(dir), Clock.systemUTC(), Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sensor-placement");
            t.setDaemon(true);
            return t;
        }));
        this.standby = standby;
        timer.scheduleWithFixedDelay(this::look, 1, EVERY.toMinutes(), TimeUnit.MINUTES);
    }

    Calibrator(Placements placements, Path dir, Clock clock, ScheduledExecutorService timer) {
        this.placements = placements;
        this.dir = dir;
        this.clock = clock;
        this.timer = timer;
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    public Progress progress() {
        return progress;
    }

    /**
     * The button: it has been moved. A move it noticed in the last hour is kept as the start; otherwise it places
     * itself from what it sees from now on. Waits a few seconds for the answer.
     */
    public void recalibrate() {
        try {
            timer.submit(() -> {
                long now = clock.millis();
                List<Tape> tapes = tapes(now);
                Placements.State s = placements.state();
                long from = Math.max(s.quietFrom(), now - RECENT);
                if (!suspect(tapes, from)) {
                    placements.relearn(now, PRESSED);
                }
                progress = new Progress(0, Fit.SPOTS);
                check(tapes, now);
            }).get(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            log.warn("Recalibrating the living room's sensor took too long or failed: {}", e.toString());
        }
    }

    /** Stop: it hasn't moved after all, so it stays where it stands and stops waiting for spots. */
    public void stopRelearning() {
        try {
            timer.submit(() -> {
                if (placements.state().relearn() != null) {
                    placements.checked(clock.millis(), STOPPED, true);
                }
                progress = new Progress(0, Fit.SPOTS);
            }).get(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            log.warn("Stopping the living room's sensor placing itself took too long or failed: {}", e.toString());
        }
    }

    /** One look: notice a move, place itself after one, and the night's check. */
    void look() {
        if (!standby.active()) {
            return;
        }
        try {
            long now = clock.millis();
            List<Tape> tapes = tapes(now);
            Placements.State s = placements.state();
            suspect(tapes, s.relearn() == null ? s.quietFrom() : Math.max(s.quietFrom(), s.relearn().from() + 1));
            if (placements.state().relearn() != null) {
                check(tapes, now);
            } else {
                night(tapes, now);
            }
        } catch (RuntimeException e) {
            log.warn("Could not check where the living room's sensor stands: {}", e.toString());
        }
    }

    /** Marks a move if the recording shows one after {@code from}: the latest time it went offline, or an echo changing. */
    private boolean suspect(List<Tape> tapes, long from) {
        Tape.Away away = null;
        for (Tape t : tapes) {
            for (Tape.Away a : t.aways()) {
                if (a.to() > from && (away == null || a.from() > away.from())) {
                    away = a;
                }
            }
        }
        Long echo = echoChanged(tapes, from), near = nearChanged(tapes, from);
        if (away == null && echo == null && near == null) {
            return false;
        }
        long none = Long.MIN_VALUE, offline = away == null ? none : away.from(), room = echo == null ? none : echo,
                front = near == null ? none : near;
        if (offline >= room && offline >= front) {
            long minutes = Math.max(1, Math.round((away.to() - away.from()) / 60_000.0));
            placements.relearn(away.from(), "it went offline for " + minutes + (minutes == 1 ? " minute" : " minutes"));
        } else if (front >= room) {
            placements.relearn(near, NEARED);
        } else {
            placements.relearn(echo, ECHOED);
        }
        return true;
    }

    /** The start of the stretch where what's right in front of it started to echo differently, after {@code from}, or null. */
    static Long nearChanged(List<Tape> tapes, long from) {
        List<Tape.Near> near = near(tapes, from, Long.MAX_VALUE);
        for (int i = NEAR_BEFORE; i + NEAR_RUN <= near.size(); i++) {
            double before = middle(near.subList(i - NEAR_BEFORE, i));
            boolean changed = true;
            for (int k = i; k < i + NEAR_RUN && changed; k++) {
                changed = nearApart(near.get(k).still(), before);
            }
            if (changed) {
                return near.get(i).at();
            }
        }
        return null;
    }

    /** Whether what's right in front of it, in the latest stretches after {@code from}, echoes as it did before then. */
    static boolean nearBack(List<Tape> tapes, long from) {
        List<Tape.Near> before = near(tapes, Long.MIN_VALUE, from), after = near(tapes, from, Long.MAX_VALUE);
        if (before.size() < NEAR_BEFORE || after.size() < NEAR_RUN) {
            return false;
        }
        double usual = middle(before.subList(before.size() - NEAR_BEFORE, before.size()));
        return after.subList(after.size() - NEAR_RUN, after.size()).stream().noneMatch(n -> nearApart(n.still(), usual));
    }

    private static boolean nearApart(double still, double usual) {
        return Math.abs(still - usual) > Math.max(NEAR_FLOOR, usual * NEAR_SHARE);
    }

    /** The stretches from {@code from} to {@code to}, oldest first; one split between two recordings counts once, by its longer part. */
    private static List<Tape.Near> near(List<Tape> tapes, long from, long to) {
        List<Tape.Near> near = new ArrayList<>();
        for (Tape t : tapes) {
            for (Tape.Near n : t.near()) {
                if (n.at() < from || n.at() >= to) {
                    continue;
                }
                if (!near.isEmpty() && near.getLast().at() == n.at()) {
                    if (n.seconds() > near.getLast().seconds()) {
                        near.set(near.size() - 1, n);
                    }
                } else {
                    near.add(n);
                }
            }
        }
        return near;
    }

    /** The hour the empty room's echo changed, after {@code from}, or null. */
    static Long echoChanged(List<Tape> tapes, long from) {
        List<Tape.Echo> hours = tapes.stream().map(Tape::echo).filter(e -> e.hour() >= from && e.seconds() >= ECHO_SECONDS).toList();
        for (int i = ECHO_HOURS; i + ECHO_RUN <= hours.size(); i++) {
            double[] before = median(hours.subList(0, i));
            boolean changed = true;
            for (int k = i; k < i + ECHO_RUN && changed; k++) {
                changed = apart(hours.get(k).still(), before) > ECHO_SHIFT;
            }
            if (changed) {
                return hours.get(i).hour();
            }
        }
        return null;
    }

    /** Whether the empty room's latest echo, after {@code from}, is back to how it echoed before then. */
    static boolean echoBack(List<Tape> tapes, long from) {
        List<Tape.Echo> before = tapes.stream().map(Tape::echo).filter(e -> e.hour() < from && e.seconds() >= ECHO_SECONDS).toList();
        Tape.Echo last = tapes.stream().map(Tape::echo).filter(e -> e.hour() > from && e.seconds() >= ECHO_SECONDS).reduce((a, b) -> b).orElse(null);
        return before.size() >= ECHO_HOURS && last != null
                && apart(last.still(), median(before.subList(before.size() - ECHO_HOURS, before.size()))) <= ECHO_SHIFT;
    }

    /** Places itself after the move it is waiting on, once it is sure. */
    private void check(List<Tape> tapes, long now) {
        Placements.State s = placements.state();
        if (s.relearn() == null) {
            return;
        }
        long from = s.relearn().from();
        if (s.relearn().why().equals(ECHOED) && echoBack(tapes, from)) {
            placements.checked(now, "the empty room echoes as before again, so it hadn't moved", true);
            return;
        }
        if (s.relearn().why().equals(NEARED) && nearBack(tapes, from)) {
            placements.checked(now, "what's right in front of it echoes as before again, so it hadn't moved", true);
            return;
        }
        List<Fit.Spot> seen = seen(tapes, from, now);
        Fit.Result r = Fit.fit(anchors(tapes, from), seen, s.placement());
        progress = new Progress(Math.min(seen.size(), Fit.SPOTS), Fit.SPOTS);
        apply(r, now, from, s.relearn().why(), true);
    }

    /** Once a night: the last day's spots against the days before, for a move it didn't notice. */
    private void night(List<Tape> tapes, long now) {
        ZonedDateTime home = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(now), Home.zoneId());
        if (home.getHour() != NIGHT_HOUR || home.toLocalDate().equals(nightDone)) {
            return;
        }
        nightDone = home.toLocalDate();
        long from = now - DAY;
        Fit.Result r = Fit.fit(anchors(tapes, from), seen(tapes, from, now), placements.current());
        if (r.sure() && r.placement().distance(placements.current()) > MOVED) {
            apply(r, now, from, "the night's check found it had moved", false);
        } else {
            placements.checked(now, r.sure() ? "the night's check found it in place" : "the night's check couldn't tell: " + r.problem(), false);
        }
    }

    private void apply(Fit.Result r, long now, long movedAt, String why, boolean settle) {
        if (!r.sure()) {
            placements.checked(now, "not sure yet: " + r.problem(), false);
        } else if (r.placement().distance(placements.current()) <= MOVED) {
            placements.checked(now, "it hadn't moved", settle);
        } else {
            placements.recalibrate(now, movedAt, why, r.placement(), r.spots(), r.error());
        }
    }

    /** The spots people stayed at from {@code from}, as the tracker saw them, one per place. */
    List<Fit.Spot> seen(List<Tape> tapes, long from, long to) {
        List<double[]> spots = new ArrayList<>();
        for (Tape t : tapes) {
            for (Tape.Stay s : t.stays()) {
                if (s.at() >= from && s.at() < to && Math.hypot(s.x(), s.y()) >= CLOSE) {
                    gather(spots, s.x(), s.y(), s.seconds());
                }
            }
        }
        return spots.stream().map(c -> new Fit.Spot(c[0], c[1], c[2])).toList();
    }

    /** The spots people kept coming back to before {@code to}, on the floor where the sensor stood then. */
    List<Fit.Spot> anchors(List<Tape> tapes, long to) {
        List<double[]> spots = new ArrayList<>();
        for (Tape t : tapes) {
            for (Tape.Stay s : t.stays()) {
                if (s.at() < to && Math.hypot(s.x(), s.y()) >= CLOSE) {
                    double[] f = placements.at(s.at()).floor(s.x(), s.y());
                    if (Fit.inFlat(f[0], f[1], 0)) {
                        gather(spots, f[0], f[1], s.seconds());
                    }
                }
            }
        }
        return spots.stream().filter(c -> c[3] >= VISITS).map(c -> new Fit.Spot(c[0], c[1], c[2])).toList();
    }

    /** Adds a stay to the spot it is close to, or as a spot of its own: {a, b, seconds, visits}. */
    private static void gather(List<double[]> spots, double a, double b, double seconds) {
        for (double[] c : spots) {
            if (Math.hypot(c[0] - a, c[1] - b) < SAME_SPOT) {
                double n = c[2] + seconds;
                c[0] = (c[0] * c[2] + a * seconds) / n;
                c[1] = (c[1] * c[2] + b * seconds) / n;
                c[2] = n;
                c[3]++;
                return;
            }
        }
        spots.add(new double[] {a, b, seconds, 1});
    }

    /** How far back the fit looks: the recorder keeps a year, far more than fits in memory or than the fit needs. */
    static final long LOOKS_BACK = Duration.ofDays(7).toMillis();

    /** Every hour of the last week the recorder kept, oldest first; a finished hour is read once. */
    synchronized List<Tape> tapes(long now) {
        TreeMap<Long, Path> files = new TreeMap<>();
        if (dir != null && Files.isDirectory(dir)) {
            try (Stream<Path> all = Files.walk(dir, 2)) {
                all.forEach(p -> {
                    String n = p.getFileName().toString();
                    int dot = n.indexOf('.');
                    if (dot > 0 && (n.endsWith(".rec") || n.endsWith(".rec.gz"))) {
                        try {
                            files.merge(Long.parseLong(n.substring(0, dot)), p, (a, b) -> a.toString().endsWith(".gz") ? a : b);
                        } catch (NumberFormatException ignored) {
                            // not a recording
                        }
                    }
                });
            } catch (IOException | java.io.UncheckedIOException e) {
                log.debug("Could not list the sensor recordings in {}: {}", dir, e.getMessage());
            }
        }
        files.headMap(now - LOOKS_BACK - HOUR).clear();
        finished.keySet().retainAll(files.values());
        List<Tape> tapes = new ArrayList<>();
        files.forEach((start, f) -> {
            Tape t = finished.get(f);
            if (t == null) {
                try {
                    t = Tape.read(f);
                } catch (IOException e) {
                    log.debug("Skipping the sensor recording {}: {}", f.getFileName(), e.getMessage());
                    return;
                }
                if (start / HOUR * HOUR + HOUR + 60_000 < now) {
                    finished.put(f, t);
                }
            }
            tapes.add(t);
        });
        return tapes;
    }

    private static double[] median(List<Tape.Echo> hours) {
        int gates = hours.getFirst().still().length;
        double[] m = new double[gates];
        for (int g = 0; g < gates; g++) {
            final int band = g;
            double[] v = hours.stream().mapToDouble(e -> e.still()[band]).sorted().toArray();
            m[g] = v[v.length / 2];
        }
        return m;
    }

    private static double middle(List<Tape.Near> near) {
        double[] v = near.stream().mapToDouble(Tape.Near::still).sorted().toArray();
        return v[v.length / 2];
    }

    private static double apart(double[] a, double[] b) {
        double d = 0;
        for (int g = 0; g < Math.min(a.length, b.length); g++) {
            d += Math.abs(a[g] - b[g]);
        }
        return d;
    }

}
