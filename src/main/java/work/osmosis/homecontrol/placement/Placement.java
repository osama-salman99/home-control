package work.osmosis.homecontrol.placement;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Where a sensor hangs and which way it faces, in floor metres as in the floor plan and the sensor view: x and z
 * from the plan's corner, the facing in degrees turned from the x axis towards the z axis. The tracker gives a
 * person's position seen from the sensor ({@code x} to its right, {@code y} ahead, from its own height); this turns
 * that into a spot on the home's floor.
 *
 * @param height the sensor's height above the floor, in metres; the tracker's targets are taken to be a metre up
 * @param lean   how far it leans sideways, in degrees: 0 hangs level, positive has its right side dipped
 * @param offset how much further away someone is than the tracker says, in metres: 0 for one that reads right
 * @param bearing how far to the side someone is for each degree the tracker says: 1 for one that reads right, less
 *               for one that puts people too far to the side
 */
public record Placement(double x, double z, double height, double facing, double lean, double offset, double bearing) {

    /**
     * Where a sensor stands that nobody has placed: in the plan's top-left corner, two metres up, facing diagonally
     * across the floor. The home file can say where it first stood ({@link work.osmosis.homecontrol.home.Home#sensor});
     * once the calibration walk has placed it, the placement file says.
     */
    public static final Placement FIRST = new Placement(0.3, 0.3, 2.0, 45);

    /** A sensor that hangs level. */
    public Placement(double x, double z, double height, double facing) {
        this(x, z, height, facing, 0);
    }

    /** A sensor whose tracker reads distances and directions right. */
    public Placement(double x, double z, double height, double facing, double lean) {
        this(x, z, height, facing, lean, 0, 1);
    }

    /** As kept in a file, where one from before the lean, or how the tracker reads, was measured has none. */
    @JsonCreator
    static Placement of(@JsonProperty("x") double x, @JsonProperty("z") double z, @JsonProperty("height") double height,
                        @JsonProperty("facing") double facing, @JsonProperty("lean") Double lean,
                        @JsonProperty("offset") Double offset, @JsonProperty("bearing") Double bearing) {
        return new Placement(x, z, height, facing, lean == null ? 0 : lean, offset == null ? 0 : offset,
                bearing == null || bearing <= 0 ? 1 : bearing);
    }

    /** The same sensor, aimed and read the same way, hanging there. */
    Placement at(double x, double z, double height) {
        return new Placement(x, z, height, facing, lean, offset, bearing);
    }

    /** Where the living room's sensor first stood: the home file's spot, else {@link #FIRST}. */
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

    /**
     * A tracker position on the home's floor, as {x, z}; {@code toFloor} in sensor-view.js does the same. First what the
     * tracker reads wrong is put right: its distance by the offset, its direction by the bearing. The tracker's x is measured along its own side to side line,
     * so a sensor that leans also puts part of a person's depth below it into x; what is left of the distance after
     * that and the depth is how far ahead they are.
     */
    public double[] floor(double tx, double ty) {
        if (offset != 0 || bearing != 1) {
            double r = Math.hypot(tx, ty) + offset, a = Math.atan2(tx, ty) * bearing;
            tx = r * Math.sin(a);
            ty = r * Math.cos(a);
        }
        double d = drop(), roll = Math.toRadians(lean);
        double right = (tx - d * Math.sin(roll)) / Math.cos(roll);
        return onFloor(Math.sqrt(Math.max(0, tx * tx + ty * ty - right * right - d * d)), right);
    }

    /** What the tracker would say of someone at a spot on the floor, as {x, y}: {@link #floor} the other way round. */
    public double[] sees(double fx, double fz) {
        double f = Math.toRadians(facing), ax = Math.cos(f), az = Math.sin(f), d = drop(), roll = Math.toRadians(lean);
        double dx = fx - x, dz = fz - z, ahead = dx * ax + dz * az, right = -dx * az + dz * ax;
        double tx = right * Math.cos(roll) + d * Math.sin(roll);
        double y = Math.sqrt(Math.max(0, ahead * ahead + right * right + d * d - tx * tx));
        double ty = ahead < 0 ? -y : y;
        if (offset == 0 && bearing == 1) {
            return new double[] {tx, ty};
        }
        // Someone behind it stays behind it.
        double r = Math.max(0, Math.hypot(tx, ty) - offset), a = Math.clamp(Math.atan2(tx, ty) / bearing, -Math.PI, Math.PI);
        return new double[] {r * Math.sin(a), r * Math.cos(a)};
    }

    /** A point {@code ahead} metres in front of the sensor along the floor and {@code right} to its right, as {x, z}. */
    public double[] onFloor(double ahead, double right) {
        double f = Math.toRadians(facing), ax = Math.cos(f), az = Math.sin(f);
        return new double[] {x + ahead * ax - right * az, z + ahead * az + right * ax};
    }
}
