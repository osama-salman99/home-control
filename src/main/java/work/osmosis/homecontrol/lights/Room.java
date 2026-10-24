package work.osmosis.homecontrol.lights;

import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A room is a Zigbee2MQTT group: one command switches all its bulbs together. Its bulbs are kept in the
 * order of the numbers in their names (name them in the order they hang in, say "Kitchen 1" to "Kitchen 3"
 * left to right), so a scene's colours land the same way every time.
 */
public record Room(String name, List<String> lights) {

    private static final Pattern NUMBER = Pattern.compile("^(.*?)(\\d+)$");

    public Room {
        lights = lights.stream().sorted(Comparator.comparing(Room::stem).thenComparingInt(Room::number)).toList();
    }

    private static String stem(String light) {
        Matcher m = NUMBER.matcher(light);
        return m.matches() ? m.group(1) : light;
    }

    private static int number(String light) {
        Matcher m = NUMBER.matcher(light);
        return m.matches() ? Integer.parseInt(m.group(2)) : 0;
    }
}
