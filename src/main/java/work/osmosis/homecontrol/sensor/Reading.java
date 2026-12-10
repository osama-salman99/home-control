package work.osmosis.homecontrol.sensor;

import java.time.Instant;
import java.util.List;

/**
 * What the radar sensor last said, in metres, metres a second and percent.
 *
 * <p>It carries two radars. The tracker (LD2450) gives up to three people's positions on the floor, seen from
 * the sensor: {@code x} to the right as you face the way it faces, {@code y} straight ahead. It sees no height and filters out anything that
 * never moves. The range radar (LD2412) gives no direction at all, only how strongly something reflects at
 * each distance band ("gate") ahead, split into moving and still; that is what notices someone lying still.
 *
 * @param online  false once the sensor's last will says it went away, or the message hub can't be heard
 * @param heardAt when anything last came from it
 */
public record Reading(boolean online, Instant heardAt, Tracker tracker, Range range, Air air) {

    /** One person the tracker follows: which of its three slots, where, how fast, how sure (the cell size). */
    public record Target(int n, double x, double y, double speed, Double resolution) {
    }

    public record Tracker(boolean presence, boolean moving, boolean still, List<Target> targets) {
    }

    /**
     * The range radar. {@code moveGates} and {@code stillGates} hold one energy (0-100) per gate of {@code gate} metres,
     * nearest first; an entry is null while the radar isn't reporting gates.
     */
    public record Range(boolean presence, boolean moving, boolean still, Double movingDistance, Double stillDistance,
                        Integer moveEnergy, Integer stillEnergy, double gate, List<Integer> moveGates, List<Integer> stillGates) {
    }

    /** CO2 in ppm, temperature in °C, humidity in %, light in lux; null until reported. */
    public record Air(Double co2, Double temperature, Double humidity, Double light) {
    }
}
