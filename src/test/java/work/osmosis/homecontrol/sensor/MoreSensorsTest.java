package work.osmosis.homecontrol.sensor;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.IntConsumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.reflex.FloorPlan.Room;

class MoreSensorsTest {

    /** A home with a second sensor that has said something, and a third that never has. */
    private static class Home implements SensorGateway {
        final LivingSensor second = new LivingSensor();
        IntConsumer listener = n -> { };

        void hear(String topic, String value) {
            if (LivingSensorTest.say(second, topic, value)) {
                listener.accept(2);
            }
        }

        @Override
        public Reading sensor() {
            return null;
        }

        @Override
        public void watch(Runnable onReading) {
        }

        @Override
        public List<Integer> more() {
            return List.of(2, 3);
        }

        @Override
        public Reading more(int number) {
            return number == 2 ? second.reading() : null;
        }

        @Override
        public void watchMore(IntConsumer onReading) {
            listener = listener.andThen(onReading);
        }
    }

    private static MoreSensors sensors(Home home, Path dir) {
        return new MoreSensors(home, new Sensors(home), new History(dir.resolve("sensor"), Duration.ofDays(7), Instant::now),
                dir.resolve("rooms.json").toString(), dir.resolve("sensor").toString(), 365, 7, Standby.alone());
    }

    /**
     * The moment to look back at for what was just heard. The recorder gives each message a moment of its own, a
     * millisecond after the one before, so a handful heard within one millisecond are filed a few ahead of the clock.
     */
    private static long justHeard() throws InterruptedException {
        Thread.sleep(20);
        return Instant.now().toEpochMilli();
    }

    private static void rooms(Path dir, String json) throws IOException {
        Files.writeString(dir.resolve("rooms.json"), json);
    }

    @Test
    void aSensorsRoomComesFromTheRoomsFile(@TempDir Path dir) throws Exception {
        assertThat(sensors(new Home(), dir).all()).extracting(MoreSensors.Entry::room).containsOnlyNulls();
        rooms(dir, "{\"1\": \"LIVING_ROOM\", \"3\": \"BEDROOM\"}");
        MoreSensors sensors = sensors(new Home(), dir);
        assertThat(sensors.all()).extracting(MoreSensors.Entry::number).containsExactly(1, 2, 3);
        assertThat(sensors.all()).extracting(MoreSensors.Entry::room).containsExactly(Room.LIVING_ROOM, null, Room.BEDROOM);
    }

    /** The lights rule asks which sensor hangs in a room, and hears each one by its number. */
    @Test
    void aRoomKnowsItsSensorAndEachReadingItsNumber(@TempDir Path dir) throws Exception {
        rooms(dir, "{\"1\": \"LIVING_ROOM\", \"2\": \"KITCHEN\", \"3\": \"KITCHEN\"}");
        Home home = new Home();
        MoreSensors sensors = sensors(home, dir);
        assertThat(sensors.in(Room.LIVING_ROOM)).isEqualTo(1);
        assertThat(sensors.in(Room.KITCHEN)).as("the lowest number of two").isEqualTo(2);
        assertThat(sensors.in(Room.BEDROOM)).isNull();
        List<Integer> heard = new ArrayList<>();
        sensors.watchEach(heard::add);
        home.hear("status", "online");
        assertThat(heard).containsExactly(2);
    }

    @Test
    void aRoomsFileThatCannotBeReadLeavesTheSensorsTheirNumbers(@TempDir Path dir) throws Exception {
        for (String wrong : List.of("{\"1\": \"GARAGE\"}", "{\"one\": \"KITCHEN\"}", "{")) {
            rooms(dir, wrong);
            assertThat(sensors(new Home(), dir).all()).extracting(MoreSensors.Entry::room).containsOnlyNulls();
        }
    }

    @Test
    void eachSensorShowsWhatItSeesFromWhereItHangs(@TempDir Path dir) {
        Home home = new Home();
        MoreSensors sensors = sensors(home, dir);
        home.hear("status", "online");
        MoreSensors.Seen nobody = sensors.all().get(1).seen();
        assertThat(nobody.people()).isEmpty();
        assertThat(nobody.moving()).isNull();
        assertThat(nobody.still()).isNull();
        assertThat(sensors.all().get(2).seen()).isNull();
        home.hear("sensor/ld2450_target-1_x/state", "-788");
        home.hear("sensor/ld2450_target-1_y/state", "1620");
        home.hear("sensor/ld2412_still_distance/state", "169");
        assertThat(sensors.all().get(1).seen()).isEqualTo(new MoreSensors.Seen(List.of(new MoreSensors.Spot(1, 0.788, 1.62, 0, null)), null, null));
        home.hear("binary_sensor/ld2412_presence/state", "ON");
        home.hear("binary_sensor/ld2412_still_target/state", "ON");
        assertThat(sensors.all().get(1).seen().still()).isEqualTo(1.69);
        home.hear("status", "offline");
        assertThat(sensors.all().get(1).seen()).isNull();
    }

    @Test
    void eachSensorCanBeLookedBackAt(@TempDir Path dir) throws Exception {
        Home home = new Home();
        MoreSensors sensors = sensors(home, dir);
        home.hear("status", "online");
        home.hear("sensor/ld2450_target-1_x/state", "-788");
        home.hear("sensor/ld2450_target-1_y/state", "1620");
        home.hear("binary_sensor/ld2450_presence/state", "ON");
        sensors.flush();
        assertThat(sensors.outline(2).minutes()).endsWith("1");
        assertThat(sensors.outline(3).minutes()).matches("\\.+");
        List<MoreSensors.Moment> now = sensors.moments(2, justHeard(), 0);
        assertThat(now).hasSize(1);
        assertThat(now.getFirst().seen().people()).containsExactly(new MoreSensors.Spot(1, 0.788, 1.62, 0, null));
        assertThat(sensors.moments(2, Instant.now().minus(Duration.ofHours(2)).toEpochMilli(), 0).getFirst().seen()).isNull();
        assertThat(sensors.outline(4)).isNull();
        assertThat(sensors.moments(4, 0, 0)).isNull();
    }

    @Test
    void theHomeShowsWhatEverySensorSeesAtOnce(@TempDir Path dir) throws Exception {
        Home home = new Home();
        MoreSensors sensors = sensors(home, dir);
        home.hear("status", "online");
        home.hear("sensor/ld2450_target-1_x/state", "-788");
        home.hear("sensor/ld2450_target-1_y/state", "1620");
        home.hear("binary_sensor/ld2450_presence/state", "ON");
        sensors.flush();
        assertThat(sensors.live()).extracting(MoreSensors.Live::number).containsExactly(1, 2, 3);
        assertThat(sensors.live().get(1).seen().people()).hasSize(1);
        assertThat(sensors.live().get(2).seen()).isNull();
        // The followed sensor and the third heard nothing: the home's strip shows what the second one saw.
        assertThat(sensors.homeOutline().minutes()).endsWith("1");
        MoreSensors.HomeMoment now = sensors.homeMoments(justHeard(), 0).getFirst();
        assertThat(now.sensors()).extracting(MoreSensors.Live::number).containsExactly(1, 2, 3);
        assertThat(now.sensors().get(1).seen().people()).hasSize(1);
        assertThat(now.sensors().get(0).seen()).isNull();
        assertThat(sensors.walked().get(1).cells()).singleElement().satisfies(c -> {
            assertThat(c.x()).isCloseTo(0.7, org.assertj.core.data.Offset.offset(1e-6));
            assertThat(c.y()).isCloseTo(1.7, org.assertj.core.data.Offset.offset(1e-6));
            assertThat(c.seconds()).isEqualTo(1);
        });
    }

    @Test
    void thePageHearsEachSensorInAFewWords(@TempDir Path dir) throws Exception {
        rooms(dir, "{\"2\": \"BEDROOM\"}");
        Home home = new Home();
        MoreSensors sensors = sensors(home, dir);
        HomePresence presence = new HomePresence(sensors);
        // Neither the living room's sensor nor the third has said anything: the home cannot be called empty.
        assertThat(presence.sensors()).isEmpty();
        assertThat(presence.now().empty()).isFalse();

        home.hear("status", "online");
        home.hear("binary_sensor/ld2412_presence/state", "ON");
        assertThat(presence.sensors()).singleElement().satisfies(s -> {
            assertThat(s.number()).isEqualTo(2);
            assertThat(s.room()).isEqualTo(Room.BEDROOM);
            assertThat(s.online()).isTrue();
            assertThat(s.present()).isTrue();
            assertThat(s.quietSince()).isNull();
        });
        assertThat(presence.now().present()).isTrue();

        // Gone quiet: no longer seeing anyone as far as the page goes, and quiet since it was last heard.
        home.hear("status", "offline");
        assertThat(presence.sensors()).singleElement().satisfies(s -> {
            assertThat(s.online()).isFalse();
            assertThat(s.present()).isFalse();
            assertThat(s.quietSince()).isNotNull();
        });
    }

    @Test
    void aSensorThatNeverSpeaksIsShownAsOffOnceTheOthersHaveSpoken(@TempDir Path dir) throws Exception {
        rooms(dir, "{\"3\": \"KITCHEN\"}");
        Home home = new Home();
        Instant[] now = {Instant.parse("2026-12-27T10:00:00Z")};
        HomePresence presence = new HomePresence(sensors(home, dir), () -> now[0]);
        now[0] = now[0].plusSeconds(600);
        assertThat(presence.sensors()).as("nothing heard at all: the app may just have started").isEmpty();
        home.hear("status", "online");
        assertThat(presence.sensors()).extracting(HomePresence.Status::number).containsExactly(2);
        now[0] = now[0].plus(HomePresence.SPOKEN);
        assertThat(presence.sensors()).extracting(HomePresence.Status::number).containsExactly(1, 2, 3);
        assertThat(presence.sensors().get(2)).isEqualTo(new HomePresence.Status(3, Room.KITCHEN, false, false, false, null));
        assertThat(presence.silent()).extracting(HomePresence.Status::number).containsExactly(1, 3);
        assertThat(presence.now().empty()).as("nobody watches the kitchen").isFalse();
    }

    /** Unplugged for an hour, then the app starts anew: still quiet for an hour, and the walked floor is still there. */
    @Test
    void aRestartKeepsSinceWhenASensorIsQuietAndTheFloorWalkedOn(@TempDir Path dir) {
        Home home = new Home();
        MoreSensors before = sensors(home, dir);
        home.hear("status", "online");
        home.hear("sensor/ld2450_target-1_x/state", "-788");
        home.hear("sensor/ld2450_target-1_y/state", "1620");
        home.hear("binary_sensor/ld2450_presence/state", "ON");
        before.flush();
        home.hear("status", "offline");
        Instant quiet = before.all().get(1).now().quietSince();
        List<MoreSensors.Walked> walked = before.walked();
        assertThat(walked.get(1).cells()).isNotEmpty();
        before.release();
        before.stop();

        Instant later = Instant.now().plusSeconds(3600);
        Home started = new Home() {
            @Override
            public Reading more(int number) {
                Reading r = super.more(number);
                return r == null ? null : new Reading(r.online(), later, r.tracker(), r.range(), r.air());
            }
        };
        started.hear("status", "offline");
        MoreSensors after = sensors(started, dir);
        assertThat(after.all().get(1).now().quietSince()).isBetween(quiet.minusSeconds(2), quiet.plusSeconds(2));
        assertThat(after.walked()).isEqualTo(walked);
        after.forgetWalked(2);
        assertThat(sensors(new Home(), dir).walked().get(1).cells()).as("hung elsewhere: over again").isEmpty();
    }

    @Test
    void eachSensorHasChartsOfItsOwn(@TempDir Path dir) {
        Home home = new Home();
        MoreSensors sensors = sensors(home, dir);
        home.hear("status", "online");
        home.hear("sensor/co2/state", "612");
        sensors.stop();
        assertThat(sensors.series(2, History.Air.CO2, History.Span.HOUR).mean()).hasSize(240);
        assertThat(sensors.series(1, History.Air.CO2, History.Span.HOUR).mean()).allMatch(Objects::isNull);
        assertThat(sensors.series(4, History.Air.CO2, History.Span.HOUR)).isNull();
    }

    @Test
    void theOneInTheLivingRoomKeepsItsNumberAndTheFirstIsRecordedApart(@TempDir Path dir) throws Exception {
        LivingSensor first = new LivingSensor();
        Home home = new Home() {
            @Override
            public int number() {
                return 3;
            }

            @Override
            public List<Integer> more() {
                return List.of(1, 2);
            }

            @Override
            public Reading more(int number) {
                return number == 1 ? first.reading() : super.more(number);
            }
        };
        MoreSensors sensors = sensors(home, dir);
        assertThat(sensors.all()).extracting(MoreSensors.Entry::number).containsExactly(1, 2, 3);
        assertThat(sensors.all()).extracting(MoreSensors.Entry::followed).containsExactly(false, false, true);
        assertThat(sensors.series(3, History.Air.CO2, History.Span.HOUR)).isNotNull();
        LivingSensorTest.say(first, "status", "online");
        home.listener.accept(1);
        sensors.stop();
        assertThat(dir.resolve("sensor-1")).isDirectory();
        assertThat(dir.resolve("sensor-3")).doesNotExist();
    }

    @Test
    void eachFurtherSensorIsRecordedInAFolderOfItsOwn(@TempDir Path dir) throws Exception {
        Home home = new Home();
        MoreSensors sensors = sensors(home, dir);
        home.hear("status", "online");
        home.hear("sensor/co2/state", "612");
        sensors.stop();
        try (Stream<Path> files = Files.walk(dir)) {
            List<Path> kept = files.filter(Files::isRegularFile).toList();
            assertThat(kept).hasSize(1);
            assertThat(dir.relativize(kept.getFirst()).toString()).startsWith("sensor-2/").endsWith(".rec.gz");
            assertThat(SensorLog.read(kept.getFirst()).changes()).extracting(SensorLog.Change::field).contains(SensorLog.CO2);
        }
    }
}
