package work.osmosis.homecontrol.reflex;

import work.osmosis.homecontrol.home.Home;

/**
 * The home's floor plan, for the rules: which area a spot on the floor is in. Floor metres as in the home file
 * ({@link Home.Plan}): x from the left wall rightwards, z from the window wall. Nothing here knows where any sensor stands:
 * the sensor's placement turns what it sees into a spot on this floor
 * ({@link work.osmosis.homecontrol.placement.Placement#floor}), and the rules ask this which area the spot is in.
 * So the rules read the same whichever wall the sensor is on, and moving it changes nothing here.
 *
 * <p>Three areas only, to keep it easy: the living room and the bedroom, side by side up
 * to the bedroom's end, and the kitchen beyond that line, the hall included. The bathroom is no area, like the
 * bedroom doorway: a spot there says nothing about which area someone is in. Where the plan says so, the bedroom is
 * taken to begin short of its wall near the window ({@link Home.Seen}), where a radar reads someone lying in a bed
 * against the wall. With no plan every spot is in no area, so the rule follows nobody.
 */
public final class FloorPlan {
    /**
     * An area the rules can follow, or none: a doorway, within the margin of a line between areas, or outside. A
     * person's own word on where they are ({@link Reflex#told}) uses the same four: none there means none of the
     * three, or out of the house.
     */
    public enum Room { LIVING_ROOM, KITCHEN, BEDROOM, NONE }

    /**
     * How far beyond an outer wall a reading still counts as someone against that wall. The tracker's positions
     * wander a few decimetres, and someone sitting against an outer wall can have a good share of their readings
     * fall inside the wall. Further out than this is the neighbours' or nothing.
     */
    static final double SLACK = 0.5;

    /**
     * How far either side of the bedroom wall a reading in the door's gap counts as in the doorway rather than in
     * either room. Only the gap: someone sitting just past the door, beside the wall's far piece, is in the room.
     */
    static final double DOOR_NEAR = 0.6;

    /**
     * How far inside every wall, door and line between areas someone must be seen before they count as having
     * come into an area. The tracker's positions wander a few decimetres, and the radar sees through inner walls:
     * a single reading a few centimetres on the wrong side of one would otherwise light the room. Someone already in
     * an area stays in it right up to the line, so the margin only ever delays an arrival by a step, never an exit.
     * The outer walls are no way out, so they get no margin: someone may sit right against one.
     */
    static final double MARGIN = 0.3;

    /**
     * How near (m) a way out of the sensors' sight someone last seen may have gone through it: where a tracker last had
     * the people who went through one was within half a metre of the door, measured over a day.
     */
    static final double WAY_OUT = 1.0;

    /**
     * How far (m) behind the bathroom's wall someone standing in front of it is read: the radars look at that wall aslant
     * and put them up to this far into it. Measured at its door: 0.04 to 0.2 m.
     */
    static final double BATHROOM_FRONT = 0.2;

    private FloorPlan() {
    }

    private static Home.Plan plan() {
        return Home.get().plan();
    }

    /** Whether there is a plan at all. */
    public static boolean planned() {
        return plan() != null;
    }

    /**
     * Where the living room's end begins that the kitchen's rule counts as its own too, or past the bedroom's end
     * (nowhere) when the plan names none.
     */
    static double sharedFrom() {
        Home.Plan p = plan();
        if (p == null) {
            return Double.MAX_VALUE;
        }
        return p.sharedFrom() == null ? p.bedroomEnd() + 1 : p.sharedFrom();
    }

    /** Whether a spot is further outside the outer walls than someone against one can be read. */
    static boolean outside(double x, double z) {
        Home.Plan p = plan();
        return p != null && (x < p.inner()[0] - SLACK || x > p.inner()[2] + SLACK || z < p.inner()[1] - SLACK || z > p.inner()[3] + SLACK);
    }

    /** The area a spot is in. */
    public static Room room(double[] spot) {
        return room(spot[0], spot[1], 0);
    }

    /** The area a spot is clearly in: {@link #MARGIN} inside every wall, door and line it shares with another. */
    static Room clearlyIn(double[] spot) {
        return room(spot[0], spot[1], MARGIN);
    }

    /**
     * Whether a spot counts for an area, for someone already taken to be in it: in the area, or, for the kitchen, in
     * the end of the living room it shares ({@link #sharedFrom}).
     */
    static boolean counts(Room area, double[] spot) {
        return counts(area, spot, 0);
    }

    /** Whether someone at a spot counts as coming into an area: {@link #MARGIN} inside it, the shared end included. */
    static boolean clearlyCounts(Room area, double[] spot) {
        return counts(area, spot, MARGIN);
    }

    private static boolean counts(Room area, double[] spot, double margin) {
        Room r = room(spot[0], spot[1], margin);
        return r == area || area == Room.KITCHEN && r == Room.LIVING_ROOM && spot[1] >= sharedFrom() + margin;
    }

    /**
     * Whether someone taken to be in the living room is at its end the kitchen shares: anywhere short of a step back
     * from its line, as leaving it for the kitchen's rule needs ({@link #clearlyAway}).
     */
    static boolean atSharedEnd(double[] spot) {
        return room(spot) == Room.LIVING_ROOM && spot[1] > sharedFrom() - MARGIN;
    }

    /**
     * Whether a spot is clearly in an area that does not count for this one: a step inside it, as an arrival there
     * needs. For the kitchen the living room only counts once a step short of its shared end.
     */
    static boolean clearlyAway(Room area, double[] spot) {
        Room r = clearlyIn(spot);
        if (r == Room.NONE || r == area) {
            return false;
        }
        return !(area == Room.KITCHEN && r == Room.LIVING_ROOM && spot[1] > sharedFrom() - MARGIN);
    }

    /**
     * Whether someone walking in at a spot has entered an area: past its line at all, with no margin, as a walker does
     * not wander back. The shared end is no way into the kitchen, so there the margin stays.
     */
    static boolean enters(Room area, double[] spot) {
        return room(spot) == area || area == Room.KITCHEN && counts(area, new double[] {spot[0], spot[1] - MARGIN});
    }

    /**
     * Whether a spot is on an area's floor or so close to it that someone taken to be in the area still is: a step
     * past its line, in the bedroom's doorway, or read inside the bathroom's wall from standing against it.
     */
    static boolean near(Room area, double[] spot) {
        if (counts(area, spot)) {
            return true;
        }
        Home.Plan p = plan();
        if (p == null) {
            return false;
        }
        if (inDoorway(p, spot) && (area != Room.KITCHEN || spot[1] >= sharedFrom())) {
            // The doorway opens on the end the kitchen shares: whoever stops in it coming from there is still under its lights.
            return true;
        }
        double x = spot[0], z = spot[1];
        return counts(area, new double[] {x, z - MARGIN}) || counts(area, new double[] {x, z + MARGIN})
                || counts(area, new double[] {x - (area == Room.KITCHEN ? SLACK - BATHROOM_FRONT : MARGIN), z}) || counts(area, new double[] {x + MARGIN, z});
    }

    /** Whether a spot is where someone right in front of the bathroom's wall or door is read: less than {@link #MARGIN} into the kitchen. */
    static boolean atBathroom(double[] spot) {
        Home.Plan p = plan();
        return p != null && spot[0] > p.bathroomWall() - MARGIN && room(spot) == Room.KITCHEN;
    }

    /** Whether someone seen at a spot has left an area: they are in the home, and not {@link #near} it. */
    static boolean gone(Room area, double[] spot) {
        return planned() && !outside(spot[0], spot[1]) && !near(area, spot);
    }

    private static boolean inDoorway(Home.Plan p, double[] spot) {
        double[] door = p.door();
        return door != null && Math.abs(spot[0] - p.bedroomWall()) < DOOR_NEAR && spot[1] > door[0] && spot[1] < door[1];
    }

    /** Whether a spot is in the part of the bedroom with the bed: as far along the wall as someone lying in it is read. */
    static boolean atBed(double[] spot) {
        Home.Plan p = plan();
        return p != null && p.seenThroughWall() != null && spot[1] < p.seenThroughWall().upTo() && room(spot) == Room.BEDROOM;
    }

    /**
     * Whether someone last seen at a spot cannot have gone out of the sensors' sight from there: the plan names the ways
     * out ({@link Home.Plan#waysOut}), and the spot is more than {@link #WAY_OUT} from each. With none named nobody can tell.
     */
    static boolean keptIn(double[] spot) {
        Home.Plan p = plan();
        if (p == null || p.waysOut() == null) {
            return false;
        }
        for (double[] w : p.waysOut()) {
            if (w != null && w.length >= 4 && toSegment(spot[0], spot[1], w) < WAY_OUT) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a spot is just inside the front door: near a way out ({@link #WAY_OUT}) that lies in the home's outer wall, so not
     * one that leads to another room. Whoever comes home is first seen here, and nothing a tracker makes up ever was (measured
     * over three days: all eleven first sightings here were someone coming home, of 274 anywhere).
     */
    static boolean atFrontDoor(double[] spot) {
        Home.Plan p = plan();
        if (p == null || p.waysOut() == null) {
            return false;
        }
        for (double[] w : p.waysOut()) {
            if (w != null && w.length >= 4 && inOuterWall(p, (w[0] + w[2]) / 2, (w[1] + w[3]) / 2)
                    && toSegment(spot[0], spot[1], w) < WAY_OUT) {
                return true;
            }
        }
        return false;
    }

    private static boolean inOuterWall(Home.Plan p, double x, double z) {
        return x <= p.inner()[0] || z <= p.inner()[1] || x >= p.inner()[2] || z >= p.inner()[3];
    }

    private static double toSegment(double x, double z, double[] s) {
        double dx = s[2] - s[0], dz = s[3] - s[1], l = dx * dx + dz * dz;
        double t = l == 0 ? 0 : Math.clamp(((x - s[0]) * dx + (z - s[1]) * dz) / l, 0, 1);
        return Math.hypot(x - s[0] - t * dx, z - s[1] - t * dz);
    }

    /** How far (m) a spot is from the middle of the bedroom's door; without a door, endlessly far. */
    static double toDoor(double[] spot) {
        Home.Plan p = plan();
        double[] door = p == null ? null : p.door();
        return door == null ? Double.MAX_VALUE : Math.hypot(spot[0] - p.bedroomWall(), spot[1] - (door[0] + door[1]) / 2);
    }

    /** How far the furthest corner of an area is from a spot on the floor, in metres; 0 with no plan or no area. */
    static double reach(Room area, double x, double z) {
        Home.Plan p = plan();
        if (p == null || area == null || area == Room.NONE) {
            return 0;
        }
        double x0 = area == Room.BEDROOM ? p.bedroomWall() : p.inner()[0], z0 = area == Room.KITCHEN ? p.bedroomEnd() : p.inner()[1];
        double x1 = area == Room.BEDROOM ? p.inner()[2] : area == Room.KITCHEN ? p.bathroomWall() : p.bedroomWall();
        double z1 = area == Room.KITCHEN ? p.inner()[3] : p.bedroomEnd();
        return Math.hypot(Math.max(Math.abs(x - x0), Math.abs(x - x1)), Math.max(Math.abs(z - z0), Math.abs(z - z1)));
    }

    static Room room(double x, double z, double margin) {
        Home.Plan p = plan();
        if (p == null) {
            return Room.NONE;
        }
        double x0 = p.inner()[0], z0 = p.inner()[1], x1 = p.inner()[2], z1 = p.inner()[3];
        if (x < x0 - SLACK || x > x1 + SLACK || z < z0 - SLACK || z > z1 + SLACK) {
            return Room.NONE;
        }
        x = Math.clamp(x, x0, x1);
        z = Math.clamp(z, z0, z1);
        double[] door = p.door();
        if (door != null && Math.abs(x - p.bedroomWall()) < DOOR_NEAR + margin && z > door[0] - margin
                && z < door[1] + margin) {
            return Room.NONE;
        }
        if (Math.abs(z - p.bedroomEnd()) < margin) {
            return Room.NONE;
        }
        if (z < p.bedroomEnd()) {
            Home.Seen seen = p.seenThroughWall();
            double wall = seen != null && z < seen.upTo() ? seen.at() : p.bedroomWall();
            if (Math.abs(x - wall) < margin) {
                return Room.NONE;
            }
            return x > wall ? Room.BEDROOM : Room.LIVING_ROOM;
        }
        return x > p.bathroomWall() + (margin > 0 ? -margin : BATHROOM_FRONT) ? Room.NONE : Room.KITCHEN;
    }
}
