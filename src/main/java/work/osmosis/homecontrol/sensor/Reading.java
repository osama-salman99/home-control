package work.osmosis.homecontrol.sensor;

import com.fasterxml.jackson.annotation.JsonIgnore;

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
 * @param late    milliseconds the tracker's last whole reading took longer to get here than the quickest of the last
 *                minute, by the sensor's own clock: 0 when it was on time, null when the sensor sends no whole readings
 * @param measuredAt when the tracker measured the people it holds, on our clock: its last whole reading's moment by
 *                the sensor's own clock, so a reading held up on the way still counts for the moment it was taken,
 *                and readings that get here in a bunch are as far apart as they were measured. Never after
 *                {@code heardAt}; the same as it from a sensor with no clock of its own
 */
public record Reading(boolean online, Instant heardAt, Tracker tracker, Range range, Air air, Double late,
                      @JsonIgnore Instant measuredAt) {

    public Reading {
        measuredAt = measuredAt == null || heardAt != null && measuredAt.isAfter(heardAt) ? heardAt : measuredAt;
    }

    /** From a sensor that sends its values one by one, with no time of its own. */
    public Reading(boolean online, Instant heardAt, Tracker tracker, Range range, Air air) {
        this(online, heardAt, tracker, range, air, null, heardAt);
    }

    /** As a recording keeps it: measured that much ({@code late}) before it was heard. */
    public Reading(boolean online, Instant heardAt, Tracker tracker, Range range, Air air, Double late) {
        this(online, heardAt, tracker, range, air, late,
                heardAt == null || late == null ? heardAt : heardAt.minusMillis(Math.round(late)));
    }

    /** One person the tracker follows: which of its three slots, where, how fast, how sure (the cell size). */
    public record Target(int n, double x, double y, double speed, Double resolution) {
    }

    public record Tracker(boolean presence, boolean moving, boolean still, List<Target> targets) {

        /**
         * Nearer than this (m) to the sensor a target is no person. The sensors hang 2.25 m up or higher, so even the
         * head of someone standing right under one is further off; what shows this close is something at the sensor
         * itself, a curtain moving in front of it for one. Measured on the first night: one such target sat 0.16-0.24 m
         * from the living room's sensor for four minutes in an empty home, and of 39,000 other positions the nearest
         * was 0.6 m off.
         */
        public static final double NEAREST = 0.4;

        /**
         * What a tracker said, without the targets that are no person ({@link #NEAREST}). With only such targets it
         * saw nobody, whatever its own flags say: it raises them for any target.
         */
        public static Tracker heard(boolean presence, boolean moving, boolean still, List<Target> targets) {
            List<Target> people = targets.stream().filter(t -> Math.hypot(t.x(), t.y()) >= NEAREST).toList();
            boolean nobody = people.isEmpty() && !targets.isEmpty();
            return new Tracker(presence && !nobody, moving && !nobody, still && !nobody, people);
        }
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
