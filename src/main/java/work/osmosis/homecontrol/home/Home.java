package work.osmosis.homecontrol.home;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import work.osmosis.homecontrol.placement.Placement;

/**
 * What this home is like, read from the home file ({@link HomeFile}, {@code data/home.json}): where it is, its time
 * zone, its floor plan for the lights rule and for drawing, and where the sensor first stood. Nothing about a home is
 * written into the code: with no file, the time zone is the server's, there is no plan (the page lists the rooms and
 * the sensor rule follows nobody), and day and night follow the clock instead of the sun.
 *
 * @param zone the home's time zone, or null for the server's
 * @param location where the home is, to the nearest kilometre, or null
 * @param plan the floor plan, or null
 * @param sensor where the living room's sensor stood before it was ever placed again, or null
 * @param otherSensors where the home's other sensors first hung, by number, or null
 * @param stand the spots to stand on in a calibration walk, {x, z} each, in walking order, or null for the areas' names
 * @param sensorSpots where each sensor hangs, by number, measured by hand: the only place that says so. Nothing the app
 *     works out ever changes it, and it wins over every other place kept ({@link #spot}). Null when not given
 * @param furniture where someone may sit or lie, to tell how they are ({@link #rests}), or null
 * @param rest where someone sits and lies down, visited at the end of a walk, or null
 */
public record Home(String zone, Location location, Plan plan, Placement sensor, Map<Integer, Placement> otherSensors,
                   List<double[]> stand, List<Rest> rest, Map<Integer, Spot> sensorSpots, List<Furniture> furniture) {

    /** Where a sensor hangs: floor metres, and how high (m). */
    public record Spot(Double x, Double z, Double height) {
        private boolean whole() {
            return x != null && z != null && height != null && Double.isFinite(x) && Double.isFinite(z) && Double.isFinite(height);
        }
    }

    /** Where a sensor hangs as the home file says; null when it does not, or says it only in part. */
    public Spot spot(int sensor) {
        Spot s = sensorSpots == null ? null : sensorSpots.get(sensor);
        return s != null && s.whole() ? s : null;
    }

    /** Somewhere to sit or lie down: {@code pose} SIT or LIE, the spot as {x, z}, and what it is called ("the couch"). */
    public record Rest(String pose, double[] at, String name) {
    }

    /**
     * A piece of furniture on the floor plan: {@code kind} BED, SOFA or CHAIR (any other is left alone), its middle as {x, z}, its
     * size as {along x, along z} before it is turned {@code turn} degrees, all in metres of the plan.
     */
    public record Furniture(String kind, String name, double[] at, double[] size, double turn) {
        private boolean whole() {
            return kind != null && List.of("BED", "SOFA", "CHAIR").contains(kind) && pair(at) && pair(size) && size[0] > 0 && size[1] > 0
                    && Double.isFinite(turn);
        }

        private static boolean pair(double[] p) {
            return p != null && p.length == 2 && Double.isFinite(p[0]) && Double.isFinite(p[1]);
        }

        public boolean bed() {
            return "BED".equals(kind);
        }

        public boolean chair() {
            return "CHAIR".equals(kind);
        }

        /** How far (m) a spot is from it: 0 on it. */
        public double off(double x, double z) {
            double a = Math.toRadians(turn), dx = x - at[0], dz = z - at[1];
            double u = Math.abs(dx * Math.cos(a) + dz * Math.sin(a)), v = Math.abs(dz * Math.cos(a) - dx * Math.sin(a));
            return Math.hypot(Math.max(0, u - size[0] / 2), Math.max(0, v - size[1] / 2));
        }

        /** The spot on it closest to this one, at least so far (m) from its edges. */
        public double[] inside(double x, double z, double edge) {
            double a = Math.toRadians(turn), c = Math.cos(a), s = Math.sin(a), dx = x - at[0], dz = z - at[1];
            double w = Math.max(0, size[0] / 2 - edge), d = Math.max(0, size[1] / 2 - edge);
            double u = Math.clamp(dx * c + dz * s, -w, w), v = Math.clamp(dz * c - dx * s, -d, d);
            return new double[] {at[0] + u * c - v * s, at[1] + u * s + v * c};
        }
    }

    /** What there is to sit and lie on; a piece that makes no sense is left out. */
    public List<Furniture> rests() {
        return furniture == null ? List.of() : furniture.stream().filter(f -> f != null && f.whole()).toList();
    }

    /** Where the home is: enough to tell day from night by the sun. */
    public record Location(double latitude, double longitude) {
    }

    /**
     * The floor plan, in metres from the plan's top-left corner (+x to the right, +z down, the window wall at z = 0).
     *
     * <p>The lights rule knows three areas laid out this way: the living room and the bedroom side by side along the
     * window wall up to the bedroom's end, the bedroom to the right of {@code bedroomWall}; beyond {@code bedroomEnd} the
     * kitchen (and hall), up to {@code bathroomWall}, with the bathroom to the right of it. {@code door} is the gap in the
     * bedroom wall ({@code [from, to]} along z). {@code seenThroughWall}, when given, moves the bedroom's edge to
     * {@code at} (x) from the window wall up to {@code upTo} (z): a radar reads someone lying in a bed against the wall
     * on the wall's far side. {@code sharedFrom}, when given, is where the living room's end begins that also lights
     * the kitchen. {@code waysOut}, when given, are the doors that lead out of every sensor's sight (the front door, a
     * bathroom's), each {@code [x1, z1, x2, z2]}: someone lost anywhere else in a room cannot have left it unseen.
     *
     * <p>The drawing ({@code width} by {@code depth} with the outer walls; {@code walls} as centre lines
     * {@code [x1, z1, x2, z2, thickness]} with the door gaps left out; {@code glazing} the same without thickness;
     * each area's name spot and icon spot; the washer's spot; other rooms {@code [name, x, z, letter size]}) is only
     * for the page.
     */
    public record Plan(double width, double depth, double[] inner, double bedroomWall, double bedroomEnd,
                       double bathroomWall, double[] door, Seen seenThroughWall, Double sharedFrom,
                       List<double[]> waysOut, List<double[]> walls, List<double[]> glazing, List<Area> areas, double[] machines,
                       List<List<Object>> otherRooms) {
    }

    /** Where a bed against the bedroom wall is read on the wall's other side. */
    public record Seen(double at, double upTo) {
    }

    /** An area as the page draws it: which of the rule's three, its name, where its name and its icon stand. */
    public record Area(String id, String name, double[] at, double[] icon) {
    }

    private static final Home NONE = new Home(null, null, null, null, null, null, null, null, null);
    private static volatile Home current = NONE;

    /** The home in force. */
    public static Home get() {
        return current;
    }

    /** Puts a home in force (the home file at start-up; tests). Null for none. */
    public static void use(Home home) {
        current = home == null ? NONE : home;
    }

    /** The home's time zone: the file's, else the server's. */
    public static ZoneId zoneId() {
        String z = current.zone();
        return z == null || z.isBlank() ? ZoneId.systemDefault() : ZoneId.of(z);
    }
}
