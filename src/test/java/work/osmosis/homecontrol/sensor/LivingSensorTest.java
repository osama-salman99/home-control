package work.osmosis.homecontrol.sensor;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class LivingSensorTest {

    static boolean say(LivingSensor s, String topic, String value) {
        return s.accept(topic, value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void saysNothingUntilHeard() {
        assertThat(new LivingSensor().reading()).isNull();
    }

    @Test
    void readsATargetInMetres() {
        LivingSensor s = new LivingSensor(() -> Instant.EPOCH);
        say(s, "sensor/ld2450_target-1_x/state", "-788");
        say(s, "sensor/ld2450_target-1_y/state", "1620");
        say(s, "sensor/ld2450_target-1_speed/state", "-150");
        say(s, "sensor/ld2450_target-1_resolution/state", "360");
        say(s, "binary_sensor/ld2450_presence/state", "ON");
        Reading r = s.reading();
        assertThat(r.online()).isTrue();
        assertThat(r.heardAt()).isEqualTo(Instant.EPOCH);
        assertThat(r.tracker().presence()).isTrue();
        assertThat(r.tracker().targets()).containsExactly(new Reading.Target(1, 0.788, 1.62, -0.15, 0.36));
    }

    /** A curtain moving in front of a sensor shows as a target a hand's width off: nobody is that near one on the ceiling. */
    @Test
    void aTargetRightAtTheSensorIsNoPerson() {
        LivingSensor s = new LivingSensor(() -> Instant.EPOCH);
        say(s, "sensor/ld2450_target-1_x/state", "-10");
        say(s, "sensor/ld2450_target-1_y/state", "200");
        say(s, "binary_sensor/ld2450_presence/state", "ON");
        say(s, "binary_sensor/ld2450_still_target/state", "ON");
        Reading r = s.reading();
        assertThat(r.tracker().targets()).isEmpty();
        assertThat(r.tracker().presence()).as("the tracker raises its flag for any target").isFalse();
        assertThat(r.tracker().still()).isFalse();

        // Someone walking in under it is still seen, beside whatever sits at the sensor.
        say(s, "sensor/ld2450_target-2_x/state", "-300");
        say(s, "sensor/ld2450_target-2_y/state", "500");
        r = s.reading();
        assertThat(r.tracker().targets()).extracting(Reading.Target::n).containsExactly(2);
        assertThat(r.tracker().presence()).isTrue();
    }

    /** The recordings made before this was known hold such targets: they play back without them. */
    @Test
    void aTargetRightAtTheSensorIsNotPlayedBackEither() {
        Reading kept = new Reading(true, Instant.EPOCH,
                new Reading.Tracker(true, false, true, java.util.List.of(new Reading.Target(1, 0.01, 0.19, 0, 0.36))),
                new Reading.Range(false, false, false, null, null, null, null, 0.75,
                        java.util.Collections.nCopies(LivingSensor.GATES, null), java.util.Collections.nCopies(LivingSensor.GATES, null)),
                new Reading.Air(null, null, null, null));
        Reading back = SensorLog.unflatten(SensorLog.flatten(kept), Instant.EPOCH);
        assertThat(back.tracker().targets()).isEmpty();
        assertThat(back.tracker().presence()).isFalse();
    }

    /** On connecting, the hub replays the stored "offline" notice and then the last values: still offline. */
    @Test
    void valuesTheHubKeptAreNoSignTheSensorIsThere() {
        LivingSensor s = new LivingSensor(() -> Instant.EPOCH);
        s.accept("status", "offline".getBytes(StandardCharsets.UTF_8), true);
        s.accept("sensor/ld2450_target-1_x/state", "-788".getBytes(StandardCharsets.UTF_8), true);
        s.accept("binary_sensor/ld2450_presence/state", "ON".getBytes(StandardCharsets.UTF_8), true);
        assertThat(s.reading().online()).isFalse();

        assertThat(s.accept("binary_sensor/ld2450_presence/state", "ON".getBytes(StandardCharsets.UTF_8), false))
                .as("coming back is news even when the value is the same").isTrue();
        assertThat(s.reading().online()).isTrue();
    }

    @Test
    void anEmptySlotIsNoTarget() {
        LivingSensor s = new LivingSensor();
        // The tracker reports an empty slot as nothing ("nan") or as 0, 0.
        say(s, "sensor/ld2450_target-2_x/state", "nan");
        say(s, "sensor/ld2450_target-2_y/state", "nan");
        say(s, "sensor/ld2450_target-3_x/state", "0");
        say(s, "sensor/ld2450_target-3_y/state", "0");
        assertThat(s.reading().tracker().targets()).isEmpty();
        // A misreading far past the radar's reach counts as nothing too.
        say(s, "sensor/ld2450_target-1_x/state", "100");
        say(s, "sensor/ld2450_target-1_y/state", "65000");
        assertThat(s.reading().tracker().targets()).isEmpty();
    }

    @Test
    void readsTheRangeRadarAndItsGates() {
        LivingSensor s = new LivingSensor();
        say(s, "sensor/ld2412_still_distance/state", "169");
        say(s, "sensor/ld2412_moving_distance/state", "0");
        say(s, "sensor/ld2412_still_energy/state", "100");
        say(s, "sensor/ld2412_g02_still_energy/state", "87");
        say(s, "sensor/ld2412_g13_move_energy/state", "140");
        say(s, "select/ld2412_distance_resolution/state", "0.2m");
        Reading.Range r = s.reading().range();
        assertThat(r.stillDistance()).isEqualTo(1.69);
        // 0 cm is how it says it has nothing.
        assertThat(r.movingDistance()).isNull();
        assertThat(r.stillEnergy()).isEqualTo(100);
        assertThat(r.stillGates()).hasSize(LivingSensor.GATES);
        assertThat(r.stillGates().get(2)).isEqualTo(87);
        assertThat(r.moveGates().get(13)).isEqualTo(100);
        assertThat(r.moveGates().get(0)).isNull();
        assertThat(r.gate()).isEqualTo(0.2);
    }

    @Test
    void keepsOnlyTheReadingsItKnows() {
        LivingSensor s = new LivingSensor();
        // Its addresses and its settings are published too; none of it is kept, so none can reach the page.
        assertThat(say(s, "sensor/ip_address/state", "192.0.2.24")).isFalse();
        assertThat(say(s, "sensor/ld2450_bt_mac/state", "02:00:00:AA:BB:CC")).isFalse();
        assertThat(say(s, "text_sensor/ssid/state", "home")).isFalse();
        assertThat(say(s, "number/ld2412_timeout/state", "10")).isFalse();
        assertThat(say(s, "sensor/ld2412_g99_move_energy/state", "5")).isFalse();
        assertThat(say(s, "sensor/co2/state", "612")).isTrue();
        assertThat(say(s, "sensor/co2/state", "612")).isFalse();
        assertThat(s.reading().air()).isEqualTo(new Reading.Air(612.0, null, null, null));
    }

    @Test
    void goingAwayClearsWhatIsCurrentButKeepsTheAir() {
        LivingSensor s = new LivingSensor();
        say(s, "status", "online");
        say(s, "sensor/scd40_temperature/state", "20.4");
        say(s, "binary_sensor/ld2412_presence/state", "ON");
        say(s, "sensor/ld2412_g02_still_energy/state", "87");
        say(s, "sensor/ld2450_target-1_x/state", "500");
        say(s, "sensor/ld2450_target-1_y/state", "1500");
        assertThat(say(s, "status", "offline")).isTrue();
        Reading r = s.reading();
        assertThat(r.online()).isFalse();
        assertThat(r.range().presence()).isFalse();
        assertThat(r.range().stillGates().get(2)).isNull();
        assertThat(r.tracker().targets()).isEmpty();
        assertThat(r.air().temperature()).isEqualTo(20.4);
        // The next reading means it is back.
        say(s, "sensor/co2/state", "500");
        assertThat(s.reading().online()).isTrue();
        s.offline();
        assertThat(s.reading().online()).isFalse();
    }

    /** After a restart the sensor itself only knows since the app started; the recordings know the real moment. */
    @Test
    void aQuietSensorSaysSinceWhenFromTheRecordingsNotTheRestart() {
        Instant restart = Instant.parse("2026-11-21T00:38:59Z"), live = Instant.parse("2026-11-20T17:52:18Z");
        LivingSensor s = new LivingSensor(() -> restart);
        s.accept("status", "offline".getBytes(StandardCharsets.UTF_8), true);
        Sensors sensors = new Sensors(new SensorGateway() {
            @Override
            public Reading sensor() {
                return s.reading();
            }

            @Override
            public void watch(Runnable listener) {
            }
        }, () -> live);
        assertThat(sensors.summary().online()).isFalse();
        assertThat(sensors.summary().quietSince()).isEqualTo(live);
        say(s, "status", "online");
        say(s, "binary_sensor/ld2412_presence/state", "OFF");
        assertThat(sensors.summary().quietSince()).as("answering again").isNull();
    }

    @Test
    void theSummarySaysWhoIsThere() {
        LivingSensor s = new LivingSensor();
        say(s, "binary_sensor/ld2412_presence/state", "ON");
        say(s, "binary_sensor/ld2412_still_target/state", "ON");
        say(s, "sensor/scd40_temperature/state", "20.44");
        Sensors.Summary sum = Sensors.summary(s.reading(), null);
        assertThat(sum.present()).isTrue();
        assertThat(sum.still()).isTrue();
        assertThat(sum.people()).isZero();
        assertThat(sum.temperature()).isEqualTo(20.4);
        say(s, "binary_sensor/ld2412_moving_target/state", "ON");
        assertThat(Sensors.summary(s.reading(), null).still()).isFalse();
        assertThat(Sensors.summary(null, null)).isNull();
    }

    @Test
    void footprintsCountSecondsPerSquare() {
        LivingSensor s = new LivingSensor();
        say(s, "sensor/ld2450_target-1_x/state", "-310");
        say(s, "sensor/ld2450_target-1_y/state", "1650");
        Footprints f = new Footprints();
        f.add(s.reading());
        f.add(s.reading());
        assertThat(f.cells()).hasSize(1);
        Footprints.Cell c = f.cells().get(0);
        assertThat(c.seconds()).isEqualTo(2);
        assertThat(c.x()).isCloseTo(0.3, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(c.y()).isCloseTo(1.7, org.assertj.core.data.Offset.offset(1e-9));
    }

    private static final String GATES_M = "[0,1,2,3,4,5,6,7,8,9,10,11,12,140]", GATES_S = "[20,19,87,17,16,15,14,13,12,11,10,9,8,null]";

    /** One message holds the tracker's whole reading: nobody ever sees a person at a new x and their old y. */
    @Test
    void theTrackersWholeReadingIsTakenInOneStep() {
        LivingSensor s = new LivingSensor(() -> Instant.EPOCH);
        say(s, "status", "online");
        assertThat(say(s, "sensor/ld2450_frame/state", "{\"ms\":5000,\"p\":3,\"t\":[[-788,1620,-150,360],null,[300,2000,0,null]]}")).isTrue();
        Reading r = s.reading();
        assertThat(r.tracker().targets()).containsExactly(new Reading.Target(1, 0.788, 1.62, -0.15, 0.36),
                new Reading.Target(3, -0.3, 2.0, 0, null));
        assertThat(r.tracker().presence()).isTrue();
        assertThat(r.tracker().moving()).isTrue();
        assertThat(r.tracker().still()).isFalse();
        assertThat(r.late()).isZero();

        // The same again changes nothing; someone gone leaves the list in the same step as the flags.
        assertThat(say(s, "sensor/ld2450_frame/state", "{\"ms\":5100,\"p\":3,\"t\":[[-788,1620,-150,360],null,[300,2000,0,null]]}")).isFalse();
        assertThat(say(s, "sensor/ld2450_frame/state", "{\"ms\":5200,\"p\":0,\"t\":[null,null,null]}")).isTrue();
        assertThat(s.reading().tracker().targets()).isEmpty();
        assertThat(s.reading().tracker().presence()).isFalse();
    }

    /** A number no int, long or double can hold is skipped like any other line that is not a reading: nothing is thrown. */
    @Test
    void aNumberTooLargeToHoldIsSkipped() {
        LivingSensor s = new LivingSensor(() -> Instant.EPOCH);
        say(s, "status", "online");
        String huge = "9".repeat(330);
        // The flags must fit: without them the reading says nothing, so none of it is taken.
        assertThat(say(s, "sensor/ld2450_frame/state", "{\"ms\":1000,\"p\":99999999999,\"t\":[[-788,1620,-150,360],null,null]}")).isFalse();
        assertThat(s.reading().tracker().targets()).isEmpty();
        assertThat(say(s, "sensor/ld2412_frame/state",
                "{\"ms\":1000,\"p\":99999999999,\"d\":[0,169],\"e\":[40,100],\"m\":" + GATES_M + ",\"s\":" + GATES_S + "}")).isFalse();
        assertThat(s.reading().range().stillDistance()).isNull();

        // A clock that cannot be read: the reading is taken, and simply tells no time.
        assertThat(say(s, "sensor/ld2450_frame/state", "{\"ms\":99999999999999999999,\"p\":3,\"t\":[[-788,1620,-150,360],null,null]}")).isTrue();
        assertThat(s.reading().tracker().targets()).containsExactly(new Reading.Target(1, 0.788, 1.62, -0.15, 0.36));
        assertThat(s.reading().late()).isNull();

        // A position that far away is no position, as with any other beyond the radar's reach.
        assertThat(say(s, "sensor/ld2450_frame/state", "{\"ms\":1200,\"p\":3,\"t\":[[" + huge + ",1620,-150,360],null,null]}")).isTrue();
        assertThat(s.reading().tracker().targets()).isEmpty();
        // The range radar's reading may be 400 bytes at most, so no number in it can outgrow a double; its clock can still be unreadable.
        assertThat(say(s, "sensor/ld2412_frame/state",
                "{\"ms\":99999999999999999999,\"p\":1,\"d\":[0,99999999999999999999],\"e\":[40,100],\"m\":" + GATES_M + ",\"s\":" + GATES_S + "}")).isTrue();
        assertThat(s.reading().range().stillDistance()).as("further than the radar reaches").isNull();
        assertThat(s.reading().range().stillEnergy()).isEqualTo(100);
    }

    @Test
    void theRangeRadarsWholeReadingIsTakenInOneStep() {
        LivingSensor s = new LivingSensor(() -> Instant.EPOCH);
        say(s, "status", "online");
        assertThat(say(s, "sensor/ld2412_frame/state",
                "{\"ms\":5000,\"p\":5,\"d\":[0,169],\"e\":[40,100],\"m\":" + GATES_M + ",\"s\":" + GATES_S + "}")).isTrue();
        Reading.Range r = s.reading().range();
        assertThat(r.presence()).isTrue();
        assertThat(r.moving()).isFalse();
        assertThat(r.still()).isTrue();
        // 0 cm is how it says it has nothing.
        assertThat(r.movingDistance()).isNull();
        assertThat(r.stillDistance()).isEqualTo(1.69);
        assertThat(r.moveEnergy()).isEqualTo(40);
        assertThat(r.stillEnergy()).isEqualTo(100);
        assertThat(r.moveGates()).containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 100);
        assertThat(r.stillGates()).containsExactly(20, 19, 87, 17, 16, 15, 14, 13, 12, 11, 10, 9, 8, null);
        // How late is said of the tracker's readings, and it has sent none.
        assertThat(s.reading().late()).isNull();
    }

    /** The firmware goes on sending each value by itself as well: those would put half an older reading back. */
    @Test
    void whileWholeReadingsComeTheValuesOneByOneArePassedOver() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
        LivingSensor s = new LivingSensor(now::get);
        say(s, "status", "online");
        say(s, "sensor/ld2450_frame/state", "{\"ms\":5000,\"p\":3,\"t\":[[-788,1620,-150,360],null,null]}");
        assertThat(say(s, "sensor/ld2450_target-1_x/state", "-2000")).isFalse();
        assertThat(say(s, "binary_sensor/ld2450_presence/state", "OFF")).isFalse();
        assertThat(s.reading().tracker().targets()).containsExactly(new Reading.Target(1, 0.788, 1.62, -0.15, 0.36));
        assertThat(s.reading().tracker().presence()).isTrue();
        // The range radar still sends its values one by one, and they still count.
        assertThat(say(s, "sensor/ld2412_g02_still_energy/state", "87")).isTrue();
        assertThat(say(s, "binary_sensor/ld2412_presence/state", "ON")).isTrue();

        say(s, "sensor/ld2412_frame/state", "{\"ms\":5050,\"p\":1,\"d\":[0,169],\"e\":[40,100],\"m\":" + GATES_M + ",\"s\":" + GATES_S + "}");
        assertThat(say(s, "sensor/ld2412_g02_still_energy/state", "3")).isFalse();
        assertThat(say(s, "sensor/ld2412_still_distance/state", "400")).isFalse();
        assertThat(say(s, "binary_sensor/ld2412_presence/state", "OFF")).isFalse();
        assertThat(s.reading().range().stillGates().get(2)).isEqualTo(87);
        // Neither holds the air back.
        assertThat(say(s, "sensor/co2/state", "612")).isTrue();

        // Stock firmware put back sends no whole readings: a few seconds on, the values one by one count again.
        now.set(Instant.EPOCH.plusMillis(LivingSensor.WHOLE_MS));
        assertThat(say(s, "sensor/ld2450_target-1_x/state", "-2000")).isTrue();
        assertThat(say(s, "sensor/ld2412_g02_still_energy/state", "3")).isTrue();
        assertThat(s.reading().tracker().targets()).extracting(Reading.Target::x).containsExactly(2.0);
        assertThat(s.reading().late()).isNull();
    }

    /**
     * The same sensor heard both ways: the values feed takes each value as it comes and no whole reading, the readings
     * feed the whole readings and none of the values, from the very same messages.
     */
    @Test
    void theSameMessagesGiveTwoFeeds() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-31T09:00:00Z"));
        LivingSensor values = new LivingSensor(Feed.VALUES, now::get), readings = new LivingSensor(Feed.READINGS, now::get);
        for (LivingSensor s : new LivingSensor[] {values, readings}) {
            say(s, "status", "online");
        }
        String whole = "{\"ms\":5000,\"p\":3,\"t\":[[-788,1620,-150,360],null,null]}";
        assertThat(say(readings, "sensor/ld2450_frame/state", whole)).isTrue();
        assertThat(say(values, "sensor/ld2450_frame/state", whole)).as("no part of the values feed").isFalse();
        assertThat(values.reading().tracker().targets()).isEmpty();
        assertThat(values.reading().tracker().presence()).isFalse();

        // The same radar frame value by value, a moment later, while whole readings keep coming.
        now.set(now.get().plusMillis(12));
        for (LivingSensor s : new LivingSensor[] {values, readings}) {
            say(s, "sensor/ld2450_target-1_x/state", "-1500");
            say(s, "sensor/ld2450_target-1_y/state", "2500");
            say(s, "binary_sensor/ld2450_presence/state", "ON");
            say(s, "sensor/ld2412_g02_still_energy/state", "87");
        }
        assertThat(values.reading().tracker().targets()).containsExactly(new Reading.Target(1, 1.5, 2.5, 0, null));
        assertThat(values.reading().tracker().presence()).isTrue();
        assertThat(values.reading().measuredAt()).as("timed by when it came").isEqualTo(now.get());
        assertThat(values.reading().late()).isNull();
        assertThat(readings.reading().tracker().targets()).containsExactly(new Reading.Target(1, 0.788, 1.62, -0.15, 0.36));
        assertThat(readings.reading().measuredAt()).as("timed by the whole reading").isEqualTo(now.get().minusMillis(12));

        // However long whole readings have been coming, the values feed never starts passing its values over.
        say(values, "sensor/ld2412_frame/state", "{\"ms\":5050,\"p\":1,\"d\":[0,169],\"e\":[40,100],\"m\":" + GATES_M + ",\"s\":" + GATES_S + "}");
        assertThat(say(values, "sensor/ld2412_g02_still_energy/state", "3")).isTrue();
        assertThat(values.reading().range().stillGates().get(2)).isEqualTo(3);
        assertThat(values.reading().range().presence()).isFalse();
    }

    /** A whole reading must not even count as the sensor being heard by the values feed: nothing of it is taken. */
    @Test
    void aWholeReadingAloneLeavesTheValuesFeedUnheard() {
        LivingSensor values = new LivingSensor(Feed.VALUES, () -> Instant.EPOCH);
        say(values, "sensor/ld2450_frame/state", "{\"ms\":5000,\"p\":3,\"t\":[[-788,1620,-150,360],null,null]}");
        assertThat(values.reading()).isNull();
    }

    /** All of a whole reading or none of it: a line cut short or misshapen must not leave half a reading behind. */
    @Test
    void aLineThatIsNoWholeReadingChangesNothing() {
        LivingSensor s = new LivingSensor(() -> Instant.EPOCH);
        say(s, "status", "online");
        say(s, "sensor/ld2450_target-1_x/state", "-788");
        say(s, "sensor/ld2450_target-1_y/state", "1620");
        Reading before = s.reading();
        for (String line : new String[] {"", "nan", "[]", "{\"ms\":1,\"p\":1,\"t\":[[1,2,3,4],null]}", "{\"ms\":1,\"p\":1,\"t\":[[100,2000,3],null,null]}",
                "{\"ms\":1,\"p\":1,\"t\":[[100,2000,0,360],null,\"x\"]}", "{\"ms\":1,\"p\":\"1\",\"t\":[[100,2000,0,360],null,null]}",
                "{\"ms\":1,\"p\":1,\"t\":[[100,2000,0,360],null,null]", "{\"ms\":1,\"p\":1,\"t\":[[100,2000,0,360],null,null],\"x\":\"" + "y".repeat(400) + "\"}"}) {
            assertThat(say(s, "sensor/ld2450_frame/state", line)).as(line).isFalse();
        }
        for (String line : new String[] {"{\"ms\":1,\"p\":1,\"d\":[0,169],\"e\":[40,100],\"m\":[1,2,3],\"s\":" + GATES_S + "}",
                "{\"ms\":1,\"p\":1,\"d\":[0],\"e\":[40,100],\"m\":" + GATES_M + ",\"s\":" + GATES_S + "}",
                "{\"ms\":1,\"p\":1,\"d\":[0,169],\"m\":" + GATES_M + ",\"s\":" + GATES_S + "}"}) {
            assertThat(say(s, "sensor/ld2412_frame/state", line)).as(line).isFalse();
        }
        assertThat(s.reading().tracker()).isEqualTo(before.tracker());
        assertThat(s.reading().range()).isEqualTo(before.range());
        // And the values one by one still count: no whole reading was taken.
        assertThat(say(s, "sensor/ld2450_target-1_x/state", "-900")).isTrue();
    }

    /**
     * Each whole reading carries the sensor's own clock, so one that was held up on the way says by how much: the
     * sensor measured them 100 ms apart, whenever they got here.
     */
    @Test
    void aReadingThatWasHeldUpSaysByHowMuch() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-31T09:00:00Z"));
        LivingSensor s = new LivingSensor(now::get);
        say(s, "status", "online");
        long ms = 77_000;
        for (int i = 0; i < 20; i++) {
            say(s, "sensor/ld2450_frame/state", "{\"ms\":" + ms + ",\"p\":1,\"t\":[[" + i + ",1620,0,360],null,null]}");
            assertThat(s.reading().late()).isZero();
            ms += 100;
            // Wi-Fi alone makes them a few milliseconds early or late: that is on time.
            now.set(now.get().plusMillis(100 + (i % 2 == 0 ? 7 : -7)));
        }
        // Three held up together for 300 ms: the first is the oldest.
        now.set(now.get().plusMillis(300));
        say(s, "sensor/ld2450_frame/state", "{\"ms\":" + ms + ",\"p\":1,\"t\":[[100,1620,0,360],null,null]}");
        assertThat(s.reading().late()).isEqualTo(300);
        say(s, "sensor/ld2450_frame/state", "{\"ms\":" + (ms + 100) + ",\"p\":1,\"t\":[[110,1620,0,360],null,null]}");
        assertThat(s.reading().late()).isEqualTo(200);
        // The range radar's readings are held against the same clock, but how late is said of the tracker's.
        say(s, "sensor/ld2412_frame/state", "{\"ms\":" + (ms + 200) + ",\"p\":1,\"d\":[0,169],\"e\":[40,100],\"m\":" + GATES_M + ",\"s\":" + GATES_S + "}");
        assertThat(s.reading().late()).isEqualTo(200);
        say(s, "sensor/ld2450_frame/state", "{\"ms\":" + (ms + 300) + ",\"p\":1,\"t\":[[120,1620,0,360],null,null]}");
        assertThat(s.reading().late()).isZero();

        // The sensor restarts and counts from nothing again: no reading is hours late for that.
        now.set(now.get().plusSeconds(40));
        say(s, "sensor/ld2450_frame/state", "{\"ms\":9000,\"p\":1,\"t\":[[130,1620,0,360],null,null]}");
        assertThat(s.reading().late()).isZero();
        now.set(now.get().plusMillis(250));
        say(s, "sensor/ld2450_frame/state", "{\"ms\":9100,\"p\":1,\"t\":[[140,1620,0,360],null,null]}");
        assertThat(s.reading().late()).isEqualTo(150);
    }

    /**
     * A reading counts for the moment the tracker measured it. Wi-Fi brings them a few milliseconds early or late,
     * and now and then holds some up and hands them over in a bunch: they were still measured a tenth of a second
     * apart, and that is how far apart they stay.
     */
    @Test
    void aReadingCountsForTheMomentItWasMeasured() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-31T09:00:00Z"));
        LivingSensor s = new LivingSensor(now::get);
        say(s, "status", "online");
        long ms = 77_000;
        say(s, "sensor/ld2450_frame/state", "{\"ms\":" + ms + ",\"p\":1,\"t\":[[0,1620,0,360],null,null]}");
        Instant first = s.reading().measuredAt();
        assertThat(first).isEqualTo(now.get());
        for (int i = 1; i < 20; i++) {
            ms += 100;
            now.set(now.get().plusMillis(100 + (i % 2 == 1 ? 7 : -7)));
            say(s, "sensor/ld2450_frame/state", "{\"ms\":" + ms + ",\"p\":1,\"t\":[[" + i + ",1620,0,360],null,null]}");
            assertThat(s.reading().measuredAt()).as("reading %d", i).isEqualTo(first.plusMillis(100L * i));
            assertThat(s.reading().measuredAt()).isBeforeOrEqualTo(s.reading().heardAt());
        }
        // Three held up for 300 ms, then here within 4 ms.
        now.set(now.get().plusMillis(400));
        for (int i = 20; i < 23; i++) {
            ms += 100;
            now.set(now.get().plusMillis(2));
            say(s, "sensor/ld2450_frame/state", "{\"ms\":" + ms + ",\"p\":1,\"t\":[[" + i + ",1620,0,360],null,null]}");
            assertThat(s.reading().measuredAt()).as("reading %d", i).isEqualTo(first.plusMillis(100L * i));
        }
        // Something else the sensor says (its range radar, its air) is heard now, and the people are as old as they were.
        now.set(now.get().plusMillis(50));
        say(s, "sensor/ld2412_frame/state", "{\"ms\":" + (ms + 60) + ",\"p\":1,\"d\":[0,169],\"e\":[40,100],\"m\":" + GATES_M + ",\"s\":" + GATES_S + "}");
        say(s, "sensor/co2/state", "612");
        assertThat(s.reading().heardAt()).isEqualTo(now.get());
        assertThat(s.reading().measuredAt()).isEqualTo(first.plusMillis(2200));
    }

    /** A sensor that sends its values one by one tells no time of its own: each counts for when it was heard. */
    @Test
    void withNoClockOfItsOwnAReadingCountsForWhenItWasHeard() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-31T09:00:00Z"));
        LivingSensor s = new LivingSensor(now::get);
        say(s, "status", "online");
        say(s, "sensor/ld2450_target-1_x/state", "-788");
        now.set(now.get().plusMillis(15));
        say(s, "sensor/ld2450_target-1_y/state", "1620");
        assertThat(s.reading().measuredAt()).isEqualTo(now.get());
        // And one that stops sending whole readings (stock firmware put back) goes by when it is heard again.
        say(s, "sensor/ld2450_frame/state", "{\"ms\":5000,\"p\":1,\"t\":[[100,1620,0,360],null,null]}");
        now.set(now.get().plusMillis(LivingSensor.WHOLE_MS + 1));
        say(s, "sensor/ld2450_target-1_x/state", "-900");
        assertThat(s.reading().measuredAt()).isEqualTo(now.get());
    }

    /** The sensor's clock runs a little slow or fast against ours: over an hour that must not look like being late. */
    @Test
    void aSensorClockThatDriftsIsNotLate() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-31T09:00:00Z"));
        LivingSensor s = new LivingSensor(now::get);
        say(s, "status", "online");
        long ms = 1_000;
        for (int i = 0; i < 36_000; i++) {
            say(s, "sensor/ld2450_frame/state", "{\"ms\":" + ms + ",\"p\":1,\"t\":[[" + i % 500 + ",1620,0,360],null,null]}");
            assertThat(s.reading().late()).as("reading %d", i).isZero();
            ms += 100;
            // 100 parts in a million slow, far worse than any crystal: 360 ms behind after the hour.
            now.set(now.get().plusNanos(100_010_000));
        }
    }
}
