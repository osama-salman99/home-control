package work.osmosis.homecontrol.sensor;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.handover.Standby;

class OtherFeedTest {

    static final String WHOLE = "{\"ms\":5000,\"p\":3,\"t\":[[-788,1620,-150,360],null,null]}";

    /** A home whose app goes by the values, with two sensors heard by the readings feed as well. */
    private static class Home implements SensorGateway {
        final LivingSensor first = new LivingSensor(Feed.READINGS), second = new LivingSensor(Feed.READINGS);
        final List<IntConsumer> listeners = new ArrayList<>();
        boolean two = true;

        void hear(int number, String topic, String value) {
            if (LivingSensorTest.say(number == 1 ? first : second, topic, value)) {
                listeners.forEach(l -> l.accept(number));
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
            return List.of(2);
        }

        @Override
        public Feed drives() {
            return Feed.VALUES;
        }

        @Override
        public boolean twoFeeds() {
            return two;
        }

        @Override
        public Reading beside(int number) {
            return number == 1 ? first.reading() : number == 2 ? second.reading() : null;
        }

        @Override
        public void watchBeside(IntConsumer onReading) {
            listeners.add(onReading);
        }
    }

    /** The feed the app does not go by is kept in full, apart from the one it does, and plays back as it was heard. */
    @Test
    void theOtherFeedIsRecordedInFoldersOfItsOwn(@TempDir Path dir) {
        Home home = new Home();
        OtherFeed other = new OtherFeed(home, dir.resolve("data/sensor").toString(), Standby.alone());
        assertThat(other.there()).isTrue();
        assertThat(other.feed()).isEqualTo(Feed.READINGS);
        assertThat(other.numbers()).containsExactly(1, 2);
        long before = System.currentTimeMillis();
        home.hear(1, "status", "online");
        home.hear(1, "sensor/ld2450_frame/state", WHOLE);
        home.hear(2, "status", "online");
        other.flush();

        assertThat(dir.resolve("data/side-readings/sensor")).isDirectory();
        assertThat(dir.resolve("data/side-readings/sensor-2")).isDirectory();
        assertThat(dir.resolve("data/sensor")).as("the folder of the feed the app goes by is not this one's").doesNotExist();
        assertThat(other.reading(1).tracker().targets()).hasSize(1);
        long now = System.currentTimeMillis();
        assertThat(other.sampled(1, now, 1, History.FRAME_MS).getFirst().reading().tracker().targets())
                .containsExactly(new Reading.Target(1, 0.788, 1.62, -0.15, 0.36));
        assertThat(other.sampled(2, now, 1, History.FRAME_MS).getFirst().reading().tracker().targets()).isEmpty();
        assertThat(other.sampled(1, before - 60_000, 1, History.FRAME_MS).getFirst().reading()).as("nothing was recorded then").isNull();
        other.stop();
    }

    /** The pretend sensor of a local run is heard one way only: nothing is recorded beside it. */
    @Test
    void withOneFeedThereIsNothingBesideIt(@TempDir Path dir) {
        Home home = new Home();
        home.two = false;
        OtherFeed other = new OtherFeed(home, dir.resolve("data/sensor").toString(), Standby.alone());
        home.hear(1, "status", "online");
        other.flush();
        assertThat(other.there()).isFalse();
        assertThat(dir.resolve("data")).doesNotExist();
        assertThat(other.sampled(1, System.currentTimeMillis(), 1, History.FRAME_MS)).isEmpty();
        other.stop();
    }

    @Test
    void theFolderSitsBesideTheRecordFolder() {
        assertThat(OtherFeed.folder(Path.of("data/sensor"), Feed.READINGS)).isEqualTo(Path.of("data/side-readings/sensor"));
        assertThat(OtherFeed.folder(Path.of("sensor"), Feed.VALUES)).isEqualTo(Path.of("side-values/sensor"));
    }
}
