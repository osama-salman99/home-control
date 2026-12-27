package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Sensors, then where people are ({@link Presence}), then the lights ({@link Reflex}): the lights never look past the middle. */
class LightsKnowNoSensorTest {

    private static final Pattern SENSORS = Pattern.compile("\\b(Reading|Sensors|MoreSensors|SensorGateway|LivingSensor|Placements?|Eyes?"
            + "|People|homecontrol\\.sensor|homecontrol\\.placement|followed|tracker|radar|slots?)\\b|\\.sensor\\(\\)");

    @Test
    void theLightsRuleNamesNoSensor() throws Exception {
        String rule = Files.readString(Path.of("src/main/java/work/osmosis/homecontrol/reflex/Reflex.java"));
        List<String> found = new ArrayList<>();
        for (Matcher m = SENSORS.matcher(rule); m.find(); ) {
            found.add(m.group() + " at line " + rule.substring(0, m.start()).lines().count());
        }
        assertThat(found).isEmpty();
    }

    /** What the lights are given holds no sensor either, at any depth. */
    @Test
    void whereEveryoneIsNamesNoSensor() {
        Set<Class<?>> seen = new HashSet<>();
        visit(Presence.Snapshot.class, seen);
        assertThat(seen).contains(Presence.InRoom.class, Presence.Someone.class, Presence.Coming.class);
        for (Class<?> c : seen) {
            assertThat(c.getName()).doesNotContain("homecontrol.sensor", "homecontrol.placement");
            for (RecordComponent r : c.isRecord() ? c.getRecordComponents() : new RecordComponent[0]) {
                assertThat(r.getName().toLowerCase()).as(c.getSimpleName()).doesNotContain("sensor", "slot", "placement");
            }
        }
    }

    private static void visit(Type t, Set<Class<?>> seen) {
        if (t instanceof ParameterizedType p) {
            visit(p.getRawType(), seen);
            for (Type a : p.getActualTypeArguments()) {
                visit(a, seen);
            }
        } else if (t instanceof Class<?> c && seen.add(c) && c.isRecord()) {
            for (RecordComponent r : c.getRecordComponents()) {
                visit(r.getGenericType(), seen);
            }
        }
    }
}
