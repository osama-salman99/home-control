package work.osmosis.homecontrol.lights;

/** How the app is connected to the house, as the page shows it. */
public enum Link {
    /** No address for the Pi's message hub is set: the tunnel is not set up yet. */
    NOT_SET_UP,
    /** Trying to reach the Pi. */
    CONNECTING,
    /** The Pi cannot be reached: the internet at home, the tunnel or the Pi is down. */
    UNREACHABLE,
    /** The Pi answers, but Zigbee2MQTT on it is not running. */
    HOME_OFFLINE,
    /** The lights can be switched. */
    CONNECTED
}
