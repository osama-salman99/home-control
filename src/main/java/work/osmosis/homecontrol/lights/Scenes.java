package work.osmosis.homecontrol.lights;

import java.util.Comparator;
import java.util.List;

/**
 * The scenes every room can take, after the ones the Hue app ships with: whites for doing things, and
 * colour scenes that spread a palette across a room's bulbs. Every room gets every scene; a room's bulbs
 * are lights like any other, they are only in a different place.
 */
public final class Scenes {

    /**
     * One scene. A white scene sets every bulb to {@code warmth} (mireds); a colour scene runs its
     * {@code colours}, kept in hue order, along a room's bulbs as a gradient. Its {@code mood} is what it is for,
     * one of {@link #MOODS}: the page groups the scenes by it.
     */
    public record Scene(String id, String name, String kind, String mood, int brightness, Integer warmth, List<String> colours) {

        /**
         * The colour bulb {@code i} of a room of {@code count} gets, or null for a white scene. A room with
         * as many bulbs as colours or more runs through them in turn (five in a row: one end of the
         * palette at the first bulb, the other at the last). A smaller room takes them evenly spread, both
         * ends and the middle for three, so it shows the whole palette rather than the first few.
         */
        public String colourFor(int i, int count) {
            int n = colours.size();
            if (n == 0) {
                return null;
            }
            if (count >= n) {
                return colours.get(i % n);
            }
            return colours.get(count == 1 ? n / 2 : (int) Math.round(i * (n - 1) / (double) (count - 1)));
        }
    }

    private Scenes() {
    }

    /** What a scene is for, in the order the page shows the groups. */
    public static final List<String> MOODS = List.of("focus", "cozy", "night", "lively", "fresh");

    private static Scene white(String id, String name, String mood, int brightness, int warmth) {
        return new Scene(id, name, "white", mood, brightness, warmth, List.of());
    }

    private static Scene colour(String id, String name, String mood, int brightness, String... colours) {
        return new Scene(id, name, "colour", mood, brightness, null, byHue(List.of(colours)));
    }

    /**
     * The colours in hue order, starting just after the widest gap round the colour wheel, so a palette
     * of reds and yellows runs red to yellow and never jumps back across the wheel in the middle.
     */
    static List<String> byHue(List<String> colours) {
        List<String> sorted = colours.stream().sorted(Comparator.comparingDouble(Scenes::hue)).toList();
        int n = sorted.size();
        int start = 0;
        double widest = -1;
        for (int i = 0; i < n; i++) {
            double gap = (hue(sorted.get((i + 1) % n)) - hue(sorted.get(i)) + 360) % 360;
            if (gap > widest) {
                widest = gap;
                start = (i + 1) % n;
            }
        }
        final int from = start;
        return java.util.stream.IntStream.range(0, n).mapToObj(i -> sorted.get((from + i) % n)).toList();
    }

    static double hue(String hex) {
        int v = Integer.parseInt(hex.substring(1), 16);
        double r = (v >> 16 & 255) / 255.0, g = (v >> 8 & 255) / 255.0, b = (v & 255) / 255.0;
        double max = Math.max(r, Math.max(g, b)), d = max - Math.min(r, Math.min(g, b));
        if (d == 0) {
            return 0;
        }
        double h = max == r ? (g - b) / d % 6 : max == g ? (b - r) / d + 2 : (r - g) / d + 4;
        return (h * 60 + 360) % 360;
    }

    /** In the order the page shows them. */
    public static final List<Scene> ALL = List.of(
            white("energize", "Energize", "focus", 254, 156),
            white("concentrate", "Concentrate", "focus", 254, 233),
            white("read", "Read", "focus", 254, 346),
            white("bright", "Bright", "focus", 254, 366),
            white("relax", "Relax", "cozy", 144, 447),
            white("dimmed", "Dimmed", "cozy", 77, 366),
            white("rest", "Rest", "night", 50, 500),
            // Hue's Nightlight is a deep orange at the lowest brightness, not a white.
            new Scene("nightlight", "Nightlight", "white", "night", 3, null, List.of("#ff6a1a")),
            colour("savanna", "Savanna sunset", "cozy", 200, "#ff6a2b", "#ffb347", "#ff3d3d", "#ff8f3a", "#ffd166"),
            colour("tropical", "Tropical twilight", "lively", 180, "#6c4dff", "#ff5fa2", "#ff8a5c", "#a24bff", "#4a6bff"),
            colour("arctic", "Arctic aurora", "fresh", 190, "#2ee8c9", "#3fa7ff", "#6a5cff", "#4dffa1", "#1fd0ff"),
            colour("blossom", "Spring blossom", "fresh", 210, "#ff8fbf", "#ffd1e3", "#ff6fa8", "#ffe2a8", "#ffb3d1"),
            colour("honolulu", "Honolulu", "lively", 210, "#ff6b3d", "#ffb02e", "#ff3f7a", "#ffd24a", "#ff8f5a"),
            colour("fairfax", "Fairfax", "cozy", 170, "#ffc68a", "#ff9e6b", "#ffd8a8", "#ff8a5c", "#ffb37a"),
            colour("tokyo", "Tokyo", "lively", 200, "#ff2e88", "#5a2bff", "#2ec4ff", "#ff5fd1", "#7a3cff"),
            colour("miami", "Miami", "lively", 210, "#ff4fa8", "#2ee6ff", "#ff8a3d", "#a35bff", "#47ffd1"),
            colour("chinatown", "Chinatown", "lively", 200, "#ff2b2b", "#ff7a1a", "#ffb21a", "#ff3d5a", "#ffd23a"),
            colour("golden", "Golden pond", "cozy", 180, "#ffb84a", "#ff9a2e", "#ffd27a", "#e8a23a", "#ffc861"),
            colour("ruby", "Ruby glow", "night", 170, "#ff2045", "#ff6b5a", "#d4143a", "#ff4a6a", "#ff3a7a"),
            colour("midsummer", "Midsummer sun", "fresh", 254, "#fff1b3", "#ffd36b", "#ffe48a", "#ffbf4a", "#fff6cc"),
            colour("autumn", "Autumn gold", "cozy", 190, "#ff9b2e", "#d9701a", "#ffb84a", "#b8561a", "#ffcc66"),
            colour("frosty", "Frosty dawn", "fresh", 210, "#bfe3ff", "#9ccfff", "#ffd9e8", "#e6f3ff", "#b3c8ff"),
            colour("nebula", "Nebula", "night", 160, "#6a2bff", "#c13cff", "#2b4bff", "#ff4fd8", "#3c1fbf"));

    /**
     * The bulbs of a room a colour scene spreads over: those still answering, so a bulb taken out of its
     * lamp leaves the palette spread over the ones that are left. All of them when none is answering.
     */
    public static List<String> present(House house, List<String> members) {
        List<String> here = members.stream().filter(n -> {
            Light l = house.light(n);
            return l == null || !Boolean.FALSE.equals(l.online());
        }).toList();
        return here.isEmpty() ? members : here;
    }

    public static Scene find(String id) {
        return ALL.stream().filter(s -> s.id().equals(id)).findFirst().orElse(null);
    }

    /**
     * The scene a room is showing, or null. Brightness is left out for colour scenes, so dimming one keeps
     * its name; a white scene is its warmth and brightness together, since several share a warmth.
     */
    public static String showing(House house, List<String> members) {
        List<Light> lights = present(house, members).stream().map(house::light).filter(l -> l != null).toList();
        if (lights.isEmpty() || lights.stream().anyMatch(l -> !Boolean.TRUE.equals(l.on()))) {
            return null;
        }
        for (Scene s : ALL) {
            if (matches(s, lights)) {
                return s.id();
            }
        }
        return null;
    }

    private static boolean matches(Scene s, List<Light> lights) {
        for (int i = 0; i < lights.size(); i++) {
            Light l = lights.get(i);
            String hex = s.colourFor(i, lights.size());
            if (hex == null) {
                int want = Math.max(l.warmthMin(), Math.min(l.warmthMax(), s.warmth()));
                if (l.warmth() == null || Math.abs(l.warmth() - want) > 4 || !"color_temp".equals(l.mode())
                        || l.brightness() == null || Math.abs(l.brightness() - s.brightness()) > 3) {
                    return false;
                }
            } else if (l.x() == null || l.y() == null || "color_temp".equals(l.mode())) {
                return false;
            } else {
                double[] xy = Colours.toBulb(hex, Colours.gamut(l.vendor()));
                if (Math.hypot(l.x() - xy[0], l.y() - xy[1]) > 0.02) {
                    return false;
                }
            }
        }
        return true;
    }
}
