package work.osmosis.homecontrol.sensor;

import java.util.List;
import java.util.function.IntConsumer;

/** The way to the radar sensor: the real one comes through the message hub, the demo one pretends. */
public interface SensorGateway {

    /** The sensor as last heard, or null if it has never said anything. */
    Reading sensor();

    /**
     * Called after {@link #sensor()} changes, from whichever thread heard it. Kept apart from the house's own
     * listeners: the sensor says something many times a second, and the house page must not redraw for each.
     */
    void watch(Runnable onReading);

    /**
     * The number of the sensor above, the one the living room goes by: number 1 until another one hangs there.
     */
    default int number() {
        return 1;
    }

    /**
     * The numbers of the home's other sensors, lowest first ({@link MoreSensors}): each switches the lights of the room
     * it hangs in, once it has a place on the plan.
     */
    default List<Integer> more() {
        return List.of();
    }

    /** Another sensor as last heard, or null if it has never said anything. */
    default Reading more(int number) {
        return null;
    }

    /** Called after another sensor's reading changes, with its number. */
    default void watchMore(IntConsumer onReading) {
    }

    /** The feed {@link #sensor()} and {@link #more(int)} are taken by: the one the app goes by. */
    default Feed drives() {
        return Feed.READINGS;
    }

    /** Whether every sensor is also heard by the other feed ({@link #beside}); the pretend one is not. */
    default boolean twoFeeds() {
        return false;
    }

    /**
     * Any sensor, the first one too, as last heard by the feed the app does not go by; null if it has never said
     * anything, or with one feed only. Nothing that switches a light may read this.
     */
    default Reading beside(int number) {
        return null;
    }

    /** Called after a sensor's reading by that other feed changes, with its number. Kept apart from every other listener. */
    default void watchBeside(IntConsumer onReading) {
    }
}
