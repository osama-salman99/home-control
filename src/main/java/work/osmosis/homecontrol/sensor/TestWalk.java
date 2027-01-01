package work.osmosis.homecontrol.sensor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A walk to measure the app against. The owner walks a fixed route through the home with the phone in hand and taps
 * once for each step: on walking into a room, on reaching a place, on closing the bathroom or the front door behind
 * them. Each tap is one line in a file of its own walk ({@code walk-<start, ms since 1970>.jsonl}): which step it
 * was, where the owner was from that moment on and in which posture, how long they stayed, and three times (the
 * phone's clock at the tap, the phone's clock when the line was sent, this server's clock when it came). So the file
 * says where the owner really was at every moment of the walk without asking a sensor, the bathroom and outside
 * included, and the rooms, the people count and the lights of those minutes are scored against it afterwards from the
 * recordings. A walk changes nothing in the app: no sensor is corrected and the lights rule is told nothing.
 *
 * <p>Nothing is kept in memory. Which step a walk is at is read from its file at every tap, so a restart in the
 * middle of a walk loses nothing, and a tap sent twice (the answer got lost on the way) is written once. The phone
 * holds its own progress and sends the time of each tap with it, so a tap that could not be sent at once, outside the
 * front door, still carries its real time: the offset between the two clocks is the smallest "came minus sent" of
 * the walk.
 */
@Service
public class TestWalk {

    /** Where the owner is from a tap on: one of the rule's three areas, the bathroom, or out of the home. */
    public enum Where { LIVING_ROOM, KITCHEN, BEDROOM, BATHROOM, OUTSIDE }

    public enum Pose { WALK, STAND, SIT, LIE }

    /**
     * One step: what to do ({@code say}), the button's words ({@code tap}), where and how the owner is once they
     * tapped, and how long they then stay there ({@code seconds}, 0 to go straight on) doing {@code during}.
     */
    public record Step(String key, String say, String tap, Where where, Pose pose, int seconds, String during) {
    }

    /** The route. A step's place in this list is its number in the file; the key says which step a line was for. */
    public static final List<Step> STEPS = List.of(
            new Step("start", "Stand in the living room", "Start", Where.LIVING_ROOM, Pose.STAND, 10, "Stand still"),
            new Step("into-kitchen", "Walk into the kitchen", "I\u2019m in the kitchen", Where.KITCHEN, Pose.WALK, 0, ""),
            new Step("counter", "Stand at the counter", "I\u2019m there", Where.KITCHEN, Pose.STAND, 45, "Work at the counter"),
            new Step("bathroom-door", "Stand outside the bathroom door", "I\u2019m there", Where.KITCHEN, Pose.STAND, 20, "Stand still"),
            new Step("bathroom", "Go in, close the door", "Door is closed", Where.BATHROOM, Pose.STAND, 40, "Stay in the bathroom"),
            new Step("out-of-bathroom", "Step out of the bathroom", "I\u2019m out", Where.KITCHEN, Pose.WALK, 0, ""),
            new Step("into-living-room", "Walk into the living room", "I\u2019m in the living room", Where.LIVING_ROOM, Pose.WALK, 0, ""),
            new Step("couch", "Sit on the couch", "I\u2019m sitting", Where.LIVING_ROOM, Pose.SIT, 60, "Sit still"),
            new Step("into-bedroom", "Walk into the bedroom", "I\u2019m in the bedroom", Where.BEDROOM, Pose.WALK, 0, ""),
            new Step("bed", "Lie on the bed", "I\u2019m lying down", Where.BEDROOM, Pose.LIE, 60, "Lie still"),
            new Step("get-up", "Tap, then get up", "Getting up", Where.BEDROOM, Pose.STAND, 12, "Stand by the bed"),
            new Step("back-to-living-room", "Walk into the living room", "I\u2019m in the living room", Where.LIVING_ROOM, Pose.WALK, 0, ""),
            new Step("by-couch", "Stand by the couch", "I\u2019m there", Where.LIVING_ROOM, Pose.STAND, 15, "Stand still"),
            new Step("to-front-door", "Walk into the kitchen", "I\u2019m in the kitchen", Where.KITCHEN, Pose.WALK, 0, ""),
            new Step("outside", "Go out, close the front door", "Door is closed", Where.OUTSIDE, Pose.STAND, 60, "Wait outside"),
            new Step("come-home", "Come back in", "I\u2019m inside", Where.KITCHEN, Pose.WALK, 0, ""),
            new Step("home-to-living-room", "Walk through the living room", "I\u2019m in the living room", Where.LIVING_ROOM, Pose.WALK, 0, ""),
            new Step("home-to-bedroom", "Keep going to the bedroom", "I\u2019m in the bedroom", Where.BEDROOM, Pose.WALK, 10, "Stand still"),
            new Step("end", "Walk into the living room", "I\u2019m in the living room", Where.LIVING_ROOM, Pose.WALK, 10, "Stand still"));

    /** What the page asks: the route, and the walk last taken, if any. */
    public record View(List<Step> steps, Last last) {
    }

    /** A walk on file: when it started (its name), how many of its steps are tapped, and whether it was stopped. */
    public record Last(long walk, int taps, int of, boolean stopped) {
    }

    /**
     * What the phone sends with a tap: the walk (the phone's clock when it started, ms since 1970), the step's number,
     * the phone's clock at the tap and when this was sent.
     */
    public record Tap(Long walk, Integer step, Long clientAt, Long sentAt) {
    }

    /** Refused, with the reason the page shows and how many steps the walk's file holds, to go on from. */
    public static class Refused extends RuntimeException {
        private final int taps;

        Refused(String reason, int taps) {
            super(reason);
            this.taps = taps;
        }

        public int taps() {
            return taps;
        }
    }

    /** A walk takes ten minutes; a phone's clock is rarely a minute off. */
    static final Duration OPEN_FOR = Duration.ofHours(2), AHEAD = Duration.ofMinutes(2);
    /** A tap held back without a connection is sent within minutes, not hours. */
    static final Duration HELD = Duration.ofMinutes(30);
    /** Every step tapped and taken back a few times over is well under this. */
    static final int MAX_LINES = 400;
    static final int MAX_WALKS_A_DAY = 20;
    private static final Pattern NAME = Pattern.compile("walk-(\\d{13})\\.jsonl");

    private final ObjectMapper json;
    private final Path dir;
    private final Clock clock;

    @Autowired
    public TestWalk(ObjectMapper json, @Value("${home.sensor.test-walks-dir:data/test-walks}") String dir) {
        this(json, dir, Clock.systemUTC());
    }

    TestWalk(ObjectMapper json, String dir, Clock clock) {
        this.json = json;
        this.dir = dir == null || dir.isBlank() ? null : Path.of(dir);
        this.clock = clock;
    }

    public synchronized View view() {
        long newest = walks().stream().mapToLong(Long::longValue).max().orElse(-1);
        if (newest < 0) {
            return new View(STEPS, null);
        }
        List<JsonNode> lines = lines(newest);
        return new View(STEPS, new Last(newest, taps(lines), STEPS.size(), stopped(lines)));
    }

    /** Writes the tap of the walk's next step; the same tap sent again is not written twice. */
    public synchronized Last tap(Tap t) {
        long now = clock.millis();
        List<JsonNode> lines = open(t, now, false);
        int taps = taps(lines);
        if (t.step() == null || t.step() < 0 || t.step() >= STEPS.size()) {
            throw new Refused("That step is not on the route", taps);
        }
        if (t.step() == taps - 1 && sameTap(lines, t)) {
            return new Last(t.walk(), taps, STEPS.size(), false);
        }
        if (t.step() != taps) {
            throw new Refused("The walk is at another step", taps);
        }
        Step step = STEPS.get(t.step());
        Map<String, Object> line = line(t, now, "tap");
        line.put("step", t.step());
        line.put("key", step.key());
        line.put("where", step.where());
        line.put("pose", step.pose());
        line.put("seconds", step.seconds());
        keep(t.walk(), line, lines.size());
        return new Last(t.walk(), taps + 1, STEPS.size(), false);
    }

    /** Takes back the tap of step {@code step}, the last one: it was a slip of the thumb. Asked twice, done once. */
    public synchronized Last back(Tap t) {
        long now = clock.millis();
        List<JsonNode> lines = open(t, now, false);
        int taps = taps(lines);
        if (t.step() != null && t.step() == taps) {
            return new Last(t.walk(), taps, STEPS.size(), false);
        }
        if (t.step() == null || t.step() < 0 || t.step() != taps - 1) {
            throw new Refused("The walk is at another step", taps);
        }
        Map<String, Object> line = line(t, now, "back");
        line.put("step", t.step());
        line.put("key", STEPS.get(t.step()).key());
        keep(t.walk(), line, lines.size());
        return new Last(t.walk(), taps - 1, STEPS.size(), false);
    }

    /** The owner gave the walk up: from here on the file says nothing about where they are. */
    public synchronized Last stop(Tap t) {
        long now = clock.millis();
        List<JsonNode> lines = open(t, now, true);
        int taps = taps(lines);
        if (!lines.isEmpty() && !stopped(lines)) {
            keep(t.walk(), line(t, now, "stop"), lines.size());
        }
        return new Last(t.walk(), taps, STEPS.size(), !lines.isEmpty());
    }

    /** The walk's lines so far, once everything the phone sent holds up. */
    private List<JsonNode> open(Tap t, long now, boolean stopping) {
        if (dir == null) {
            throw new Refused("Test walks are not kept here", 0);
        }
        if (t == null || t.walk() == null || t.clientAt() == null || t.sentAt() == null) {
            throw new Refused("That tap is not complete", 0);
        }
        if (t.walk() < now - OPEN_FOR.toMillis() || t.walk() > now + AHEAD.toMillis()) {
            throw new Refused("That walk is over. Start a new one.", 0);
        }
        if (Math.abs(t.sentAt() - now) > HELD.toMillis() || t.clientAt() > t.sentAt() + 1000 || t.clientAt() < t.walk() - 1000
                || t.sentAt() - t.clientAt() > HELD.toMillis()) {
            throw new Refused("That tap\u2019s time does not fit the walk", 0);
        }
        List<JsonNode> lines = lines(t.walk());
        if (lines.isEmpty() && walks().stream().filter(w -> w > now - Duration.ofDays(1).toMillis()).count() >= MAX_WALKS_A_DAY) {
            throw new Refused("That is a lot of walks for one day", 0);
        }
        if (stopped(lines) && !stopping) {
            throw new Refused("That walk was stopped. Start a new one.", taps(lines));
        }
        return lines;
    }

    private static Map<String, Object> line(Tap t, long now, String what) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("at", now);
        line.put("what", what);
        line.put("walk", t.walk());
        line.put("clientAt", t.clientAt());
        line.put("sentAt", t.sentAt());
        return line;
    }

    /** How many steps are tapped and not taken back. */
    private static int taps(List<JsonNode> lines) {
        int taps = 0;
        for (JsonNode l : lines) {
            String what = l.path("what").asString("");
            taps += what.equals("tap") ? 1 : what.equals("back") ? -1 : 0;
        }
        return Math.max(0, taps);
    }

    private static boolean stopped(List<JsonNode> lines) {
        return !lines.isEmpty() && lines.get(lines.size() - 1).path("what").asString("").equals("stop");
    }

    /** Whether the walk's last line is this very tap: the phone sends one again when no answer came. */
    private static boolean sameTap(List<JsonNode> lines, Tap t) {
        JsonNode last = lines.isEmpty() ? null : lines.get(lines.size() - 1);
        return last != null && last.path("what").asString("").equals("tap") && last.path("step").asInt(-1) == t.step()
                && last.path("clientAt").asLong(-1) == t.clientAt();
    }

    private Path file(long walk) {
        return dir.resolve("walk-" + walk + ".jsonl");
    }

    private List<JsonNode> lines(long walk) {
        List<JsonNode> out = new ArrayList<>();
        Path file = dir == null ? null : file(walk);
        if (file == null || !Files.isRegularFile(file)) {
            return out;
        }
        try {
            for (String l : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (!l.isBlank()) {
                    out.add(json.readTree(l));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the walk", e);
        }
        return out;
    }

    /** The walks on file, by their start. */
    private List<Long> walks() {
        List<Long> out = new ArrayList<>();
        if (dir == null || !Files.isDirectory(dir)) {
            return out;
        }
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(f -> {
                Matcher m = NAME.matcher(f.getFileName().toString());
                if (m.matches()) {
                    out.add(Long.parseLong(m.group(1)));
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Could not list the walks", e);
        }
        return out;
    }

    private void keep(long walk, Map<String, Object> line, int linesSoFar) {
        if (linesSoFar >= MAX_LINES) {
            throw new Refused("That walk is full. Start a new one.", 0);
        }
        try {
            Files.createDirectories(dir);
            Files.writeString(file(walk), json.writeValueAsString(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not keep the tap", e);
        }
    }
}
