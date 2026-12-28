package work.osmosis.homecontrol.notify;

import work.osmosis.homecontrol.home.Home;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.HomePresence;

/**
 * Asks the phone "Where are you?" now and then, at moments picked at random. The answers given
 * by hand come mostly when the lights got it wrong, so they make the lights rule look worse than it is and say
 * little about the moments it gets right; answers to a question asked at random are a fair sample of the day. A tap
 * on the notification opens the sensor's four buttons, and the answer given within {@link #ANSWER_WITHIN} is kept
 * with when it was asked ({@link #answered}).
 *
 * <p>{@link #PER_DAY} a day, steering clear of the times someone is most likely asleep or out, {@link #GAP} apart
 * at least, only between {@link #FROM} and {@link #UNTIL}, every minute of it as likely
 * as the next. The day's moments are drawn when it starts and kept, so a restart neither draws again nor moves them.
 * A moment when no sensor has seen anybody for {@link #AWAY_AFTER} (out, or asleep in a room none of them sees) is
 * not asked but drawn again, later that day, so the questions land while someone is home and up. Timing by the
 * habits of past weeks did no better than chance in testing on recordings; looking back at the last hour does
 * clearly better. It looks back an hour, not at the moment itself: asking only while a sensor sees
 * someone would leave out the moments they miss, which are what the score is for. A moment while no sensor at all is answering, or that has passed while nothing was
 * running, waits {@link #LATE} for that to be over (an update takes seconds) and is then skipped, not moved; an answer given anyway does not move one either, since those come mostly when the
 * lights were wrong and skipping the time after them would leave the sample leaning the rule's way. The owner can switch it off on the sensor's sheet. What it has asked today, and whether it is on, are
 * kept next to the jar, so a deploy neither forgets the setting nor asks twice.
 */
@Service
public class WhereAsk implements Handover {

    private static final Logger log = LoggerFactory.getLogger(WhereAsk.class);
    /** What {@link #plan} draws. */
    static final int PER_DAY = 8;
    static final LocalTime FROM = LocalTime.of(9, 0), UNTIL = LocalTime.of(23, 59);
    static final Duration GAP = Duration.ofMinutes(45), ANSWER_WITHIN = Duration.ofMinutes(20), LATE = Duration.ofMinutes(5);
    /** Nobody seen for this long: whoever lives here is out or asleep. */
    static final Duration AWAY_AFTER = Duration.ofHours(1);
    static final String URL = "/?ask=where", TAG = "where-ask";

    /** What the page shows and sets. */
    public record Settings(boolean on) {
    }

    public record Request(Boolean on) {
    }

    private final HomePresence home;
    private final WebPush push;
    private final Path file;
    private final Supplier<Instant> clock;
    private final Random random;
    private final Executor sender;
    private final Supplier<History.Outline> recent;
    private final ObjectMapper json = new ObjectMapper();
    private Standby standby = Standby.alone();

    private boolean on = true;
    private LocalDate day;
    /** The day's moments still to come, oldest first. */
    private List<Instant> planned = new ArrayList<>();
    private Instant lastAsked, lastAnswer, pending;

    @Autowired
    public WhereAsk(HomePresence home, WebPush push, @Value("${home.where-ask.file:data/where-ask.json}") String file,
                    Standby standby) {
        this(home, push, file.isBlank() ? null : Path.of(file), Instant::now, new Random(), home::outline,
                Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "where-ask");
                    t.setDaemon(true);
                    return t;
                }));
        this.standby = standby;
    }

    WhereAsk(HomePresence home, WebPush push, Path file, Supplier<Instant> clock, Random random,
             Supplier<History.Outline> recent, Executor sender) {
        this.home = home;
        this.recent = recent;
        this.push = push;
        this.file = file;
        this.clock = clock;
        this.random = random;
        this.sender = sender;
        load();
    }

    public synchronized Settings settings() {
        return new Settings(on);
    }

    public void set(Request r) {
        if (r.on() == null) {
            return;
        }
        synchronized (this) {
            if (r.on() == on) {
                return;
            }
            on = r.on();
            save();
        }
        log.info(r.on() ? "The phone is asked where you are now and then" : "The phone is no longer asked where you are");
    }

    @Override
    public synchronized void take() {
        load();
    }

    /**
     * An answer was given now. Gives back when the phone asked, if this answers that question, and the question
     * counts as answered.
     */
    public synchronized Instant answered() {
        // The other copy may have asked since this one read the file (a deploy): the file says.
        load();
        Instant now = clock.get();
        lastAnswer = now;
        Instant q = pending != null && !now.isAfter(pending.plus(ANSWER_WITHIN)) ? pending : null;
        pending = null;
        save();
        return q;
    }

    /** Each minute: whether to ask now. */
    @Scheduled(fixedRate = 60_000, initialDelay = 60_000)
    void look() {
        try {
            if (standby.active() && due()) {
                sender.execute(this::ask);
            }
        } catch (RuntimeException e) {
            log.warn("Could not look whether to ask where you are: {}", e.getMessage());
        }
    }

    /** True, and taken as asked, when one of the day's moments has come. */
    synchronized boolean due() {
        Instant now = clock.get();
        LocalDate today = now.atZone(Home.zoneId()).toLocalDate();
        if (!today.equals(day)) {
            day = today;
            planned = plan(today, now, random);
            save();
        }
        Instant next = planned.isEmpty() ? null : planned.getFirst();
        if (next == null || now.isBefore(next)) {
            return false;
        }
        boolean late = now.isAfter(next.plus(LATE)), heard = home.anyOnline();
        if (on && !late && !heard) {
            return false;
        }
        planned.removeFirst();
        boolean ask = on && !late && heard;
        if (ask && !seenWithin(now, AWAY_AFTER)) {
            ask = false;
            planned = again(today, now, planned, random);
        }
        if (ask) {
            lastAsked = now;
            pending = now;
        }
        save();
        return ask;
    }

    /** Up to {@link #PER_DAY} moments of {@code day} after {@code after}, oldest first ({@link #draw}). */
    static List<Instant> plan(LocalDate day, Instant after, Random random) {
        return draw(day, after, List.of(), PER_DAY, random);
    }

    /** {@code planned} with one more moment of {@code day} after {@code now}, if one fits, for one not asked. */
    static List<Instant> again(LocalDate day, Instant now, List<Instant> planned, Random random) {
        return draw(day, now, planned, 1, random);
    }

    /**
     * {@code kept} and up to {@code more} moments of {@code day} after {@code after}, drawn one by one, each minute of
     * the window as likely as any other left, none within {@link #GAP} of another. Oldest first.
     */
    static List<Instant> draw(LocalDate day, Instant after, List<Instant> kept, int more, Random random) {
        int window = (int) Duration.between(FROM, UNTIL).toMinutes(), gap = (int) GAP.toMinutes();
        boolean[] open = new boolean[window];
        List<Instant> out = new ArrayList<>(kept);
        for (int m = 0; m < window; m++) {
            Instant t = at(day, m);
            open[m] = t.isAfter(after) && out.stream().allMatch(k -> Math.abs(Duration.between(k, t).toMinutes()) >= gap);
        }
        for (int n = 0; n < more; n++) {
            int left = 0;
            for (boolean o : open) {
                left += o ? 1 : 0;
            }
            if (left == 0) {
                break;
            }
            int pick = (int) (random.nextDouble() * left), m = -1;
            while (pick >= 0) {
                if (open[++m]) {
                    pick--;
                }
            }
            out.add(at(day, m));
            for (int k = Math.max(0, m - gap + 1); k < Math.min(window, m + gap); k++) {
                open[k] = false;
            }
        }
        out.sort(null);
        return out;
    }

    private static Instant at(LocalDate day, int minute) {
        return day.atTime(FROM).plusMinutes(minute).atZone(Home.zoneId()).toInstant();
    }

    /** Whether any sensor saw anyone in the time up to {@code now}; true when it cannot tell. */
    boolean seenWithin(Instant now, Duration back) {
        History.Outline o;
        try {
            o = recent.get();
        } catch (RuntimeException e) {
            log.warn("Could not read whether anyone was home: {}", e.getMessage());
            return true;
        }
        if (o == null || o.minutes() == null || o.minutes().isEmpty()) {
            return true;
        }
        long since = now.minus(back).toEpochMilli();
        String m = o.minutes();
        for (int i = m.length() - 1; i >= 0 && o.from() + i * o.step() >= since; i--) {
            char c = m.charAt(i);
            if (c != '.' && c != '0') {
                return true;
            }
        }
        return false;
    }

    /** Stopping: a question on its way to the phone is still sent, as it is on the disk as asked. */
    @PreDestroy
    void finish() {
        if (sender instanceof ExecutorService s) {
            s.close();
        }
    }

    private void ask() {
        log.info("Asking the phone where you are");
        if (!push.send("Where are you?", "Tap to say which room you’re in. It helps the lights learn.", URL, TAG)) {
            log.warn("Could not ask the phone where you are");
            synchronized (this) {
                // Never seen: an answer soon after is one given anyway, not a fair sample.
                pending = null;
                save();
            }
        }
    }

    private void load() {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            JsonNode n = json.readTree(Files.readString(file, StandardCharsets.UTF_8));
            on = n.path("on").asBoolean(true);
            day = parse(n.path("day").asString(""), LocalDate::parse);
            planned = new ArrayList<>();
            if (!n.has("planned") || n.path("perDay").asInt(0) != PER_DAY) {
                // Kept before the day was planned ahead, or with another number a day: plan the rest of it now.
                day = null;
            }
            for (JsonNode p : n.path("planned")) {
                Instant i = parse(p.asString(""), Instant::parse);
                if (i != null) {
                    planned.add(i);
                }
            }
            lastAsked = parse(n.path("lastAsked").asString(""), Instant::parse);
            lastAnswer = parse(n.path("lastAnswer").asString(""), Instant::parse);
            pending = parse(n.path("pending").asString(""), Instant::parse);
        } catch (IOException | JacksonException | java.time.format.DateTimeParseException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
        }
    }

    private static <T> T parse(String s, java.util.function.Function<String, T> f) {
        return s.isBlank() ? null : f.apply(s);
    }

    /** Called with the lock held. */
    private void save() {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("on", on);
            m.put("day", Objects.toString(day, ""));
            m.put("perDay", PER_DAY);
            m.put("planned", planned.stream().map(Instant::toString).toList());
            m.put("lastAsked", Objects.toString(lastAsked, ""));
            m.put("lastAnswer", Objects.toString(lastAnswer, ""));
            m.put("pending", Objects.toString(pending, ""));
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, json.writeValueAsString(m), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Could not keep the where-ask state in {}: {}", file, e.getMessage());
        }
    }
}
