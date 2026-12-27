package work.osmosis.homecontrol.notify;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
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
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.placement.SelfCheck;

/**
 * Reminds the phone to walk the calibration again once a month: sensors get bumped, curtains and furniture move, and
 * a walk takes two minutes. One reminder {@link #EVERY} after the last walk, by day, and another a month later if
 * nobody walked. A home that was never calibrated is not reminded: the page says so where the walk starts.
 *
 * <p>Sooner when the nightly look finds the sensors have come to disagree ({@link SelfCheck#wantsWalk}), or the last walk
 * found one that stays far off however it is aimed: the phone is told which seems to have been moved or turned, at the
 * next daytime hour, and again every {@link #AGAIN} while it stays so and nobody walks.
 *
 * <p>When it reminded is kept in a small file next to the jar, so a restart does not remind again.
 */
@Service
public class CalibrationReminder implements Handover {

    private static final Logger log = LoggerFactory.getLogger(CalibrationReminder.class);
    static final Duration EVERY = Duration.ofDays(30);
    /** How long after a reminder that the sensors disagree the next one may come. */
    static final Duration AGAIN = Duration.ofDays(7);

    /** Why a reminder is due: a month has gone by, or the sensors have come to disagree. */
    enum Why { MONTH, APART }

    /** The hours of the day, in the home's time, when it reminds. */
    static final int FROM = 10, UNTIL = 20;
    /** The link opens the page on the walk's own section. */
    static final String URL = "/?ask=calibrate", TAG = "calibrate";

    private final Placements placements;
    private final BooleanSupplier disagree;
    /** The sensors that seem to have been moved or turned. */
    private final Supplier<List<Integer>> moved;
    private final WebPush push;
    private final Ntfy ntfy;
    private final Path file;
    private final Supplier<Instant> clock;
    private final ObjectMapper json = new ObjectMapper();
    private Standby standby = Standby.alone();
    /** When it last reminded; 0 for never. */
    private long reminded;

    @Autowired
    public CalibrationReminder(Placements placements, SelfCheck selfCheck, WebPush push, Ntfy ntfy,
                               @Value("${home.sensor.reminder-file:data/calibration-reminder.json}") String file, Standby standby) {
        this(placements, selfCheck::wantsWalk, () -> moved(placements, selfCheck), push, ntfy, file.isBlank() ? null : Path.of(file), Instant::now);
        this.standby = standby;
    }

    CalibrationReminder(Placements placements, BooleanSupplier disagree, Supplier<List<Integer>> moved, WebPush push, Ntfy ntfy, Path file, Supplier<Instant> clock) {
        this.placements = placements;
        this.disagree = disagree;
        this.moved = moved;
        this.push = push;
        this.ntfy = ntfy;
        this.file = file;
        this.clock = clock;
        load();
    }

    @Override
    public synchronized void take() {
        load();
    }

    /** Each hour: whether a month has gone by. */
    @Scheduled(fixedRate = 3_600_000, initialDelay = 300_000)
    void look() {
        try {
            Why why = standby.active() ? due() : null;
            if (why != null) {
                tell(why);
            }
        } catch (RuntimeException e) {
            log.warn("Could not look whether a calibration is due: {}", e.getMessage());
        }
    }

    /**
     * Why a reminder is due now, taken as reminded; null for none. By day only: the last walk and the last reminder
     * are both a month old, or the sensors disagree and were not said to in the last week.
     */
    synchronized Why due() {
        Long walked = placements.state().walked();
        Instant now = clock.get();
        int hour = now.atZone(Home.zoneId()).getHour();
        if (walked == null || hour < FROM || hour >= UNTIL) {
            return null;
        }
        long since = now.toEpochMilli() - Math.max(walked, reminded);
        Why why = (disagree.getAsBoolean() || !moved.get().isEmpty()) && now.toEpochMilli() - reminded >= AGAIN.toMillis() ? Why.APART
                : since >= EVERY.toMillis() ? Why.MONTH : null;
        if (why != null) {
            reminded = now.toEpochMilli();
            save();
        }
        return why;
    }

    /** The sensors that seem to have been moved or turned: by the last walk, else by the nightly look. */
    public static List<Integer> moved(Placements placements, SelfCheck selfCheck) {
        List<Integer> walk = placements.state().moved();
        return walk != null && !walk.isEmpty() ? walk : selfCheck.moved();
    }

    static String title(List<Integer> moved) {
        return moved.isEmpty() ? "A sensor seems to have moved or turned"
                : "Sensor " + moved.stream().map(String::valueOf).collect(Collectors.joining(" or ")) + " seems to have moved or turned";
    }

    private void tell(Why why) {
        boolean apart = why == Why.APART;
        log.info(apart ? "The sensors have come to disagree; reminding the phone to calibrate"
                : "The sensors were last calibrated a month ago; reminding the phone");
        // The ntfy topic is public to anyone who guesses its name, so it says nothing about the home.
        if (!push.send(apart ? title(moved.get()) : "Time to calibrate the sensors",
                apart ? "If it was only turned, a two-minute walk puts it right." : "A two-minute walk keeps them accurate.", URL, TAG)
                && !ntfy.send("Home Control", "Open the app to see a reminder.", SiteAddress.url())) {
            log.warn("Could not remind the phone to calibrate the sensors");
        }
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            reminded = json.readTree(Files.readString(file, StandardCharsets.UTF_8)).path("reminded").asLong(0);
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
            Files.writeString(tmp, json.writeValueAsString(Map.of("reminded", reminded)), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep when the phone was reminded in {}: {}", file, e.getMessage());
        }
    }
}
