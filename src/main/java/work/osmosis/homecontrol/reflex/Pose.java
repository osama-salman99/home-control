package work.osmosis.homecontrol.reflex;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.List;
import work.osmosis.homecontrol.home.Home;

/**
 * How one person holds themselves, as far as can be told: a radar cannot tell sitting from lying, nor how high someone is, so it
 * goes by where they are and for how long they have been calm. Calm on a bed is lying, calm on a sofa or chair is sitting, anything
 * else is standing. The sensors are a few decimetres out, so someone calm for longer may be further off the furniture and still
 * be taken to be on it, and they have to be well off it, for a moment, to have got up.
 *
 * <p>Sitting on the edge of the bed or standing beside it is being up as well, if two sensors have them there, the closest one
 * among them ({@link #up}): people linger there for up to nine seconds before their first step, and nobody asleep was ever seen so.
 */
final class Pose {

    /** How far (m) someone calm shifts: a person at rest moves about 0.2 m in ten seconds, one busy at a counter 0.8 m. */
    static final double CALM = 0.35;
    /** For how long (ms) someone must be calm to have sat or lain down. */
    static final long SETTLED = 3000;
    /** How far (m) off the furniture that may be, and how much further for every second more, up to the most. */
    static final double BESIDE = 0.15, BESIDE_A_SECOND = 0.01, BESIDE_AT_MOST = 0.6;
    /**
     * A chair stands where people also stand, so it takes longer: this many seconds of calm even right on it, then this much
     * further off (m) for every second more, up to the most.
     */
    static final double CHAIR_AFTER = 15, CHAIR_A_SECOND = 0.02, CHAIR_AT_MOST = 0.5;
    /** How far (m) off it, and for how long (ms), someone has got up. */
    static final double OFF = 0.8;
    static final long UP = 1000;
    /**
     * How far (m) off it, and from where they rested, someone has got up at once when they walk away from it, at this pace (m/s)
     * over the last moment (ms). Turning over in bed, a position jumps by half a metre and back.
     */
    static final double STEP = 0.5, AWAY = 0.7, WALKS = 0.7;
    static final long MOMENT = 600;
    /** How far (m) off every bed, and for how long (ms) on end, someone seen clearly is up, walking or not. */
    static final double BY_THE_BED = 0.4;
    static final long LINGERS = 1500;
    /** Over how long (ms) the spot where they rest is averaged. */
    static final double RESTS = 5000;
    /** How far (m) inside a bed or sofa someone on it is, at least: the sensors put someone lying down up to a metre beside it. */
    static final double INSIDE = 0.3;

    private double x = Double.NaN, z;
    private long calm, off = -1;
    /** Since when they have been seen clearly off every bed, or -1. */
    private long clear = -1;
    private boolean up;
    private Home.Furniture on;
    private final ArrayDeque<double[]> lately = new ArrayDeque<>();
    /** Where they rest, and when that was last averaged. */
    private double restX, restZ;
    private long rested;

    /**
     * Takes in where they are now, and says how they are there. Null with no furniture to go by, and outside the home.
     *
     * @param clearly whether the sensor closest to them and another one both see them this moment
     */
    People.Posture at(long t, double x, double z, boolean moving, boolean clearly) {
        List<Home.Furniture> all = Home.get().rests();
        if (all.isEmpty()) {
            on = null;
            return null;
        }
        if (!clearly || all.stream().anyMatch(f -> f.bed() && f.off(x, z) <= BY_THE_BED)) {
            clear = -1;
        } else if (clear < 0) {
            clear = t;
        }
        up = clear >= 0 && t - clear >= LINGERS;
        if (up && on != null && on.bed()) {
            on = null;
            calm = t;
            off = -1;
        }
        if (!(Math.hypot(x - this.x, z - this.z) <= CALM)) {
            this.x = x;
            this.z = z;
            calm = t;
        }
        while (!lately.isEmpty() && t - lately.getFirst()[0] > MOMENT) {
            lately.removeFirst();
        }
        lately.addLast(new double[] {t, x, z});
        if (on != null) {
            double d = on.off(x, z), part = 1 - Math.exp(-(t - rested) / RESTS);
            restX += part * (x - restX);
            restZ += part * (z - restZ);
            rested = t;
            if (moving && d > STEP && walkingOff(t, x, z, d)) {
                on = null;
                calm = t;
                off = -1;
            } else if (d <= OFF && !(moving && d > BESIDE && t - calm < SETTLED)) {
                off = -1;
            } else if (off < 0) {
                off = t;
            } else if (t - off >= UP) {
                on = null;
                calm = t;
            }
        }
        if (on == null && !moving && t - calm >= SETTLED) {
            double seconds = (t - calm) / 1000.0;
            restX = this.x;
            restZ = this.z;
            rested = t;
            on = all.stream().filter(f -> !(up && f.bed()) && f.off(x, z) <= (f.chair() ? Math.min(CHAIR_AT_MOST, CHAIR_A_SECOND * (seconds - CHAIR_AFTER))
                    : Math.min(BESIDE_AT_MOST, BESIDE + BESIDE_A_SECOND * seconds))).min(Comparator.comparingDouble(f -> f.off(x, z))).orElse(null);
            off = -1;
        }
        return on != null ? on.bed() ? People.Posture.LYING : People.Posture.SITTING
                : FloorPlan.outside(x, z) ? null : People.Posture.STANDING;
    }

    /** Whether they are out of bed for certain, walking or not. */
    boolean up() {
        return up;
    }

    /** Where they are, seen at a spot: on the bed or sofa they rest on, however far beside it the sensors have them. */
    double[] spot(double x, double z) {
        return on == null || on.chair() ? new double[] {x, z} : on.inside(x, z, INSIDE);
    }

    /** Whether they have been going away from what they were on for the last moment, at a walk. */
    private boolean walkingOff(long t, double x, double z, double d) {
        double[] then = lately.getFirst();
        return t - then[0] >= MOMENT / 2 && Math.hypot(x - restX, z - restZ) >= AWAY && on.off(then[1], then[2]) < d && Math.hypot(x - then[1], z - then[2]) >= WALKS * (t - then[0]) / 1000;
    }
}
