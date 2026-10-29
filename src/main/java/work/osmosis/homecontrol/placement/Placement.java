package work.osmosis.homecontrol.placement;

/**
 * Where the living room's sensor stands and which way it faces, in floor metres as in the floor plan and the sensor
 * view: x and z from the plan's corner, the facing in degrees turned from the x axis towards the z axis. The
 * tracker gives a person's position seen from the sensor ({@code x} to its right, {@code y} ahead, from its own
 * height); this turns that into a spot on the home's floor.
 *
 * @param height the sensor's height above the floor, in metres; the tracker's targets are taken to be a metre up
 */
public record Placement(double x, double z, double height, double facing) {

    /**
     * Where a sensor stands that nobody has placed: in the plan's top-left corner, two metres up, facing diagonally
     * across the floor. The home file can say where it first stood ({@link work.osmosis.homecontrol.home.Home#sensor});
     * once it has been placed, the sensor's own placement file says.
     */
    public static final Placement FIRST = new Placement(0.3, 0.3, 2.0, 45);

    /** Where the sensor first stood: the home file's spot, else {@link #FIRST}. */
    public static Placement first() {
        Placement p = work.osmosis.homecontrol.home.Home.get().sensor();
        return p == null ? FIRST : p;
    }

    /** How far below the sensor the tracker's targets are taken to be (a person's middle, a metre up). */
    public double drop() {
        return Math.max(0, height - 1);
    }

    /** Floor metres between a tracker position and the spot under the sensor. */
    public double across(double tx, double ty) {
        double r = Math.hypot(tx, ty), d = drop();
        return Math.sqrt(Math.max(0, r * r - d * d));
    }

    /** A tracker position on the home's floor, as {x, z}. */
    public double[] floor(double tx, double ty) {
        double r = Math.hypot(tx, ty);
        double k = r > 0 ? across(tx, ty) / r : 0;
        return onFloor(ty * k, tx * k);
    }

    /** A point {@code ahead} metres in front of the sensor along the floor and {@code right} to its right, as {x, z}. */
    public double[] onFloor(double ahead, double right) {
        double f = Math.toRadians(facing), ax = Math.cos(f), az = Math.sin(f);
        return new double[] {x + ahead * ax - right * az, z + ahead * az + right * ax};
    }

    /** How far apart two placements put the same people, roughly: the move plus the turn at three metres. */
    public double distance(Placement o) {
        double turn = Math.abs(Math.IEEEremainder(facing - o.facing, 360));
        return Math.hypot(x - o.x, z - o.z) + Math.toRadians(turn) * 3;
    }
}
