package work.osmosis.homecontrol.reflex;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Recordings;

/**
 * A restart changes nothing in the home: whoever was in a room, lay in bed or was being waited for still is. As soon as this copy
 * has the house, all of it is worked out again from the recordings ({@link PastRooms}), and {@link Presence} goes on from there. Until
 * then the lights are left as they are. A copy that starts while another has the house goes through them before it says it is up, so
 * the other one keeps the house meanwhile, and only the last seconds are left to do.
 */
@Component
public class StillThere implements Handover, SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(StillThere.class);
    /** After this long (ms) with nothing recorded, anyone may have come or gone: the first readings are the starting point again. */
    static final long UNSEEN = 300_000;
    /** How long (ms) a waiting copy may take over it before it says it is up; the deployer gives up on it after a minute. */
    private static final long PREPARE_MOST = 35_000;
    private static final Map<String, FloorPlan.Room> SAID = Map.of("living room", FloorPlan.Room.LIVING_ROOM, "kitchen", FloorPlan.Room.KITCHEN,
            "bedroom", FloorPlan.Room.BEDROOM, "not in any", FloorPlan.Room.NONE);

    private final Presence presence;
    private final PastRooms.Records records;
    private final Path answers;
    private final Standby standby;
    private final LongSupplier clock;
    private final ObjectMapper json = new ObjectMapper();
    /** Which of the two feeds this is for, as the log says it; empty for the one the app goes by. */
    private final String of;
    private PastRooms ahead;

    @Autowired
    public StillThere(Presence presence, Recordings recordings, MoreSensors sensors, Placements placements, Standby standby,
                      @Value("${home.sensor.feedback-file:data/feedback.jsonl}") String answers) {
        this(presence, new PastRooms.Records() {
            @Override
            public List<History.Frame> sampled(int number, long at, int count, long step) {
                return recordings.sampled(number, at, count, step);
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
        }, answers.isBlank() ? null : Path.of(answers), standby, System::currentTimeMillis);
    }

    StillThere(Presence presence, PastRooms.Records records, Path answers, Standby standby, LongSupplier clock) {
        this(presence, records, answers, standby, clock, "");
    }

    /** For a feed the app does not go by ({@link SideBySide}), named {@code of} in the log; whoever made it starts it. */
    StillThere(Presence presence, PastRooms.Records records, Path answers, Standby standby, LongSupplier clock, String of) {
        this.of = of.isEmpty() ? "" : " (" + of + ")";
        this.presence = presence;
        this.records = records;
        this.answers = answers;
        this.standby = standby;
        this.clock = clock;
        presence.waits();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void started() {
        if (standby.active()) {
            take();
        }
    }

    /** Before the web server is there: the deployer hands the house over once it answers. */
    @Override
    public void afterSingletonsInstantiated() {
        if (standby.active()) {
            return;
        }
        Thread preparing = Thread.ofVirtual().name("still-there").start(this::prepare);
        try {
            // On a busy day the deployer would give up on this copy: it then says it is up, and the lights wait for the rest.
            preparing.join(PREPARE_MOST);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** On a thread of its own: it takes a moment, and nothing else about taking the house over may wait for it. */
    @Override
    public void take() {
        presence.waits();
        long took = clock.getAsLong();
        Thread.ofVirtual().name("still-there").start(() -> look(took));
    }

    /** Goes through what is recorded so far, while the other copy has the house; its last seconds may not be on the disk yet. */
    synchronized void prepare() {
        try {
            long to = clock.getAsLong() - 5000;
            PastRooms past = new PastRooms(records, told(to), to);
            past.through(to);
            ahead = past;
            log.info("Went through the recordings ahead of time in {} ms", clock.getAsLong() - 5000 - to);
        } catch (RuntimeException e) {
            log.warn("Could not go through the recordings ahead of time", e);
        }
    }

    /** Goes on from the recordings: as it was when this copy took the house ({@code took}), then as it is now. */
    synchronized void look(long took) {
        try {
            long began = clock.getAsLong();
            PastRooms past = ahead;
            ahead = null;
            // An answer given since it was prepared has to be told at its own moment too.
            if (past == null || past.reached() > took || took - past.reached() > UNSEEN || told(took).size() != past.answers()) {
                past = new PastRooms(records, told(took), took);
            }
            past.through(took);
            Presence.Snapshot then = past.presence.now();
            if (took - past.heard() > UNSEEN) {
                presence.restingFrom(past.presence);
                log.info("Nothing was recorded for a while: where people are starts from what the sensors say now{}", of);
                return;
            }
            past.through(clock.getAsLong());
            presence.goOnFrom(past.presence, then);
            log.info("Going on from the recordings, gone through in {} ms{}", clock.getAsLong() - began, of);
        } catch (RuntimeException e) {
            log.warn("Could not tell from the recordings who was where{}", of, e);
        } finally {
            presence.goesOn();
        }
    }

    /** What was answered on the page in the time gone through up to {@code to}. A spot marked on the plan moves nobody, so it is none. */
    private List<PastRooms.Told> told(long to) {
        long from = to - PastRooms.RUN_UP;
        List<PastRooms.Told> out = new ArrayList<>();
        if (answers == null || !Files.exists(answers)) {
            return out;
        }
        try {
            for (String line : Files.readAllLines(answers, StandardCharsets.UTF_8)) {
                try {
                    JsonNode n = json.readTree(line);
                    FloorPlan.Room room = SAID.get(n.path("said").asString(""));
                    long at = room == null ? 0 : Instant.parse(n.path("at").asString("")).toEpochMilli();
                    if (at >= from) {
                        out.add(new PastRooms.Told(at, room));
                    }
                } catch (RuntimeException bad) {
                    // An empty or half-written line: the others still count.
                }
            }
        } catch (IOException e) {
            log.warn("Could not read the answers in {}: {}", answers, e.getMessage());
        }
        return out;
    }
}
