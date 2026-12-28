package work.osmosis.homecontrol.sensor;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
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
}
