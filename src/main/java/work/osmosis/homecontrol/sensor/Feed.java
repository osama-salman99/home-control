package work.osmosis.homecontrol.sensor;

/**
 * The two ways a sensor's radars are taken in. Both come over the hub at the same time, from the same radar frames,
 * so the app can go by one and work the other out beside it ({@code home.sensor.drives}).
 */
public enum Feed {
    /**
     * Each value in a message of its own (a person's x, their y, each gate), taken as it comes and timed by when it
     * came: a decision after every value. How every sensor was taken in before the whole readings.
     */
    VALUES,
    /**
     * Each radar frame in one message with the sensor's own clock, timed by when the sensor measured it: a decision
     * after every frame.
     */
    READINGS;

    public Feed other() {
        return this == VALUES ? READINGS : VALUES;
    }

    /** By its name in the settings, any case; anything else is {@link #READINGS}, the one the app goes by unless set. */
    public static Feed named(String name) {
        return name != null && name.trim().equalsIgnoreCase("values") ? VALUES : READINGS;
    }

    /** As the settings, the folders and the log name it. */
    public String word() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
