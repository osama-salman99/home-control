package work.osmosis.homecontrol.sensor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
            listener = onReading;
        }
    }

    private static MoreSensors sensors(Home home, Path dir) {
        return new MoreSensors(home, new Sensors(home), dir.resolve("rooms.json").toString(),
                dir.resolve("sensor").toString(), 365, Standby.alone());
    }

    @Test
    void aRoomIsKeptAcrossARestartAndCanBeTakenOff(@TempDir Path dir) {
        Home home = new Home();
        sensors(home, dir).setRoom(3, Room.BEDROOM);
        MoreSensors again = sensors(home, dir);
        assertThat(again.all()).extracting(MoreSensors.Entry::number).containsExactly(1, 2, 3);
        assertThat(again.all()).extracting(MoreSensors.Entry::room).containsExactly(null, null, Room.BEDROOM);
        again.setRoom(3, null);
        assertThat(sensors(home, dir).all()).extracting(MoreSensors.Entry::room).containsOnlyNulls();
        assertThatThrownBy(() -> again.setRoom(4, Room.KITCHEN)).isInstanceOf(IllegalArgumentException.class);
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
