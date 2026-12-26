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
     * The numbers of the home's other sensors, lowest first. Nothing that switches a light listens to these: they are
     * recorded and shown ({@link MoreSensors}) until they have been placed and tried out.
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
}
