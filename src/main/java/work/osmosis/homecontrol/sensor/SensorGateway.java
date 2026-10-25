package work.osmosis.homecontrol.sensor;

/** The way to the radar sensor: the real one comes through the message hub, the demo one pretends. */
public interface SensorGateway {

    /** The sensor as last heard, or null if it has never said anything. */
    Reading sensor();

    /**
     * Called after {@link #sensor()} changes, from whichever thread heard it. Kept apart from the house's own
     * listeners: the sensor says something many times a second, and the house page must not redraw for each.
     */
    void watch(Runnable onReading);
}
