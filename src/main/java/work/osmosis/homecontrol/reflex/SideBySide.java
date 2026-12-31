package work.osmosis.homecontrol.reflex;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.sensor.Feed;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.OtherFeed;
import work.osmosis.homecontrol.sensor.Reading;

/**
 * The two feeds run next to each other ({@link Feed}). The app goes by one of them, {@code home.sensor.drives}: its
 * people, its rooms, and so the lights. The other is worked out here by the very same rules, from the same sensors at
 * the same moments: a second {@link Presence} with people of its own, heard through {@link OtherFeed}. It switches
 * nothing. This class knows no lights and no lights rule, and nothing else in the app reads what it makes of the home.
 *
 * <p>Every time what the two say of a room changes, a line goes into {@code data/side-by-side.jsonl}: the moment, the
 * feed the app goes by, and for each feed the three rooms (living room, kitchen, bedroom: {@code S} someone seen,
 * {@code s} someone held without being seen, {@code n} nobody, {@code u} not known) and how many people it counts.
 * A feed that is still being worked out after a restart is null. The other feed is recorded in full as well
 * ({@link OtherFeed}), so both can be played back and scored against where people really were. The file never
 * grows without end: past 20 MB it starts anew and the old one is kept beside it once.
 *
 * <p>Across a restart nothing is lost: which feed the app goes by is a setting, the lines are in the file, and the
 * other feed goes on from its own recordings the way the first does ({@link StillThere}), after the first is done.
 * Someone saying where they are ({@link Presence#told}) is told to both.
 */
@Component
public class SideBySide implements Handover {

    private static final Logger log = LoggerFactory.getLogger(SideBySide.class);
    /** The most lines held while the file cannot be written; the oldest go first. */
    static final int HELD_MOST = 5_000;
    /** Past this many bytes the file starts anew, and what it held stays beside it as {@code <file>.1} until the next time. */
    long most = 20L << 20;
    /** How long (ms) the other feed waits for the first to be worked out after a restart before it starts on its own. */
    static final long FIRST_MOST = 90_000;

    private final Presence drives;
    /** Null with one feed only (the pretend sensor): then this does nothing at all. */
    private final Presence beside;
    private final StillThere still;
    private final Feed feed;
    private final Path file;
    private final Standby standby;
    private final LongSupplier clock;
    private final ObjectMapper json = new ObjectMapper();
    private final Deque<String> lines = new ArrayDeque<>();
    /** What the last line said, without its moment. */
    private String last;
    private long failed;

    @Autowired
    public SideBySide(Presence presence, OtherFeed other, MoreSensors sensors, Placements placements, Standby standby,
                      @Value("${home.sensor.feedback-file:data/feedback.jsonl}") String answers,
                      @Value("${home.sensor.side-by-side-file:data/side-by-side.jsonl}") String file) {
        this.drives = presence;
        this.feed = other.feed().other();
        this.file = file.isBlank() ? null : Path.of(file);
        this.standby = standby;
        this.clock = System::currentTimeMillis;
        if (!other.there()) {
            beside = null;
            still = null;
            return;
        }
        beside = new Presence(new Presence.Eyes() {
            @Override
            public List<Integer> numbers() {
                return sensors.numbers();
            }

            @Override
            public Reading reading(int number) {
                return other.reading(number);
            }

            @Override
            public Placement placement(int number) {
                return number == sensors.followed() ? placements.current() : placements.others().get(number);
            }

            @Override
            public Integer in(FloorPlan.Room room) {
                return sensors.in(room);
            }

            @Override
            public void watch(IntConsumer onReading) {
                other.watch(onReading);
            }
        }, null, Clock.systemUTC());
        still = new StillThere(beside, new PastRooms.Records() {
            @Override
            public List<History.Frame> sampled(int number, long at, int count, long step) {
                return other.sampled(number, at, count, step);
            }

            @Override
            public Placement placement(int number, long at) {
                return number == sensors.followed() ? placements.at(at) : placements.others().get(number);
            }

            @Override
            public List<Integer> numbers() {
                return sensors.numbers();
            }

            @Override
            public Integer in(FloorPlan.Room room) {
                return sensors.in(room);
            }
        }, answers.isBlank() ? null : Path.of(answers), standby, clock, "the " + other.feed().word() + " feed, beside the one the app goes by");
        wire();
    }

    /** Two feeds as given: {@code drives} is the one the app goes by, {@code beside} the other, kept waiting until {@link #take}. */
    SideBySide(Presence drives, Presence beside, StillThere still, Feed feed, Path file, Standby standby, LongSupplier clock) {
        this.drives = drives;
        this.beside = beside;
        this.still = still;
        this.feed = feed;
        this.file = file;
        this.standby = standby;
        this.clock = clock;
        wire();
    }

    private void wire() {
        drives.listen(this::compare);
        beside.listen(this::compare);
        drives.listenTold(room -> {
            try {
                beside.told(room);
            } catch (RuntimeException e) {
                failed("be told where someone said they are", e);
            }
        });
    }

    /** What the other feed makes of the home now; null with one feed only, or while it is still being worked out. */
    Presence.Snapshot beside() {
        return beside != null && beside.known() ? beside.now() : null;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void started() {
        if (standby.active()) {
            take();
        }
    }

    /** The other feed goes on from its own recordings, on a thread of its own and once the first feed is done with its. */
    @Override
    public void take() {
        if (beside == null) {
            return;
        }
        long took = clock.getAsLong();
        begin(took);
        Thread.ofVirtual().name("side-by-side").start(() -> {
            try {
                for (long waited = 0; !drives.known() && waited < FIRST_MOST; waited += 100) {
                    Thread.sleep(100);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            goOn(took);
        });
    }

    /** The other feed waits to be worked out, and the file says that what follows starts anew. */
    void begin(long took) {
        beside.waits();
        synchronized (lines) {
            last = null;
            hold(line(took, Map.<String, Object>of("began", true)));
        }
    }

    /** From the other feed's recordings up to now; whatever fails in there, it goes on from what the sensors say now. */
    void goOn(long took) {
        still.look(took);
        compare();
    }

    /** Before the other copy takes the house: what is still held goes to the file. */
    @Override
    public void release() {
        write();
    }

    /** Either feed heard something: a line if what the two say of the rooms, or how many people they count, changed. */
    private void compare() {
        if (beside == null || !standby.active()) {
            return;
        }
        try {
            Presence.Snapshot a = drives.known() ? drives.now() : null, b = beside.known() ? beside.now() : null;
            Map<String, Object> said = new LinkedHashMap<>();
            said.put(feed.word(), letters(a));
            said.put(feed.other().word(), letters(b));
            Map<String, Object> people = new LinkedHashMap<>();
            people.put(feed.word(), a == null ? null : a.people().size());
            people.put(feed.other().word(), b == null ? null : b.people().size());
            said.put("people", people);
            String now = said.toString();
            synchronized (lines) {
                if (now.equals(last)) {
                    return;
                }
                last = now;
                hold(line(clock.getAsLong(), said));
            }
        } catch (RuntimeException e) {
            failed("be compared", e);
        }
    }

    private String line(long at, Map<String, Object> said) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("at", at);
        out.put("drives", feed.word());
        out.putAll(said);
        return json.writeValueAsString(out);
    }

    private void hold(String line) {
        lines.add(line);
        while (lines.size() > HELD_MOST) {
            lines.removeFirst();
        }
    }

    /** The three rooms as the recordings' playback writes them: living room, kitchen, bedroom. */
    static String letters(Presence.Snapshot s) {
        if (s == null) {
            return null;
        }
        StringBuilder b = new StringBuilder();
        for (FloorPlan.Room r : List.of(FloorPlan.Room.LIVING_ROOM, FloorPlan.Room.KITCHEN, FloorPlan.Room.BEDROOM)) {
            Presence.InRoom i = s.rooms().get(r);
            b.append(i == null ? 'u' : i.is() == Presence.Is.SOMEONE ? (i.seen() ? 'S' : 's') : i.is() == Presence.Is.NOBODY ? 'n' : 'u');
        }
        return b.toString();
    }

    /** Never from a thread that brought a reading: the lines wait here for the disk. */
    @Scheduled(fixedRate = 1000)
    void write() {
        if (file == null || beside == null) {
            return;
        }
        List<String> batch;
        synchronized (lines) {
            if (lines.isEmpty()) {
                return;
            }
            batch = List.copyOf(lines);
            lines.clear();
        }
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            if (Files.exists(file) && Files.size(file) > most) {
                Files.move(file, file.resolveSibling(file.getFileName() + ".1"), StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(file, String.join("\n", batch) + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            synchronized (lines) {
                // Back in front of whatever came meanwhile, for the next try.
                for (int i = batch.size() - 1; i >= 0; i--) {
                    lines.addFirst(batch.get(i));
                }
                while (lines.size() > HELD_MOST) {
                    lines.removeFirst();
                }
            }
            failed("be written to " + file, new RuntimeException(e.getMessage()));
        }
    }

    private void failed(String what, RuntimeException e) {
        long now = System.currentTimeMillis();
        if (now - failed > 60_000) {
            failed = now;
            log.warn("The feed beside the one the app goes by could not {}", what, e);
        }
    }
}
