package work.osmosis.homecontrol.reflex;

import java.util.Comparator;
import java.util.List;
import work.osmosis.homecontrol.home.Home;

/**
 * How one person holds themselves, as far as can be told: a radar cannot tell sitting from lying, nor how high someone is, so it
 * goes by where they are and for how long they have been calm. Calm on a bed is lying, calm on a sofa or chair is sitting, anything
 * else is standing. The sensors are a few decimetres out, so someone calm for longer may be further off the furniture and still
 * be taken to be on it, and they have to be well off it, for a moment, to have got up.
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

    private double x = Double.NaN, z;
    private long calm, off = -1;
    private Home.Furniture on;

    /** Takes in where they are now, and says how they are there. Null with no furniture to go by, and outside the home. */
    People.Posture at(long t, double x, double z, boolean moving) {
        List<Home.Furniture> all = Home.get().rests();
        if (all.isEmpty()) {
            on = null;
            return null;
        }
        if (!(Math.hypot(x - this.x, z - this.z) <= CALM)) {
            this.x = x;
            this.z = z;
            calm = t;
        }
        if (on != null) {
            double d = on.off(x, z);
            if (d <= OFF && !(moving && d > BESIDE && t - calm < SETTLED)) {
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
            on = all.stream().filter(f -> f.off(x, z) <= (f.chair() ? Math.min(CHAIR_AT_MOST, CHAIR_A_SECOND * (seconds - CHAIR_AFTER))
                    : Math.min(BESIDE_AT_MOST, BESIDE + BESIDE_A_SECOND * seconds))).min(Comparator.comparingDouble(f -> f.off(x, z))).orElse(null);
            off = -1;
        }
        return on != null ? on.bed() ? People.Posture.LYING : People.Posture.SITTING
                : FloorPlan.outside(x, z) ? null : People.Posture.STANDING;
    }
}
