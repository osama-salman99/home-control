package work.osmosis.homecontrol.lights;

/**
 * The way to the house. The app does not care how it gets there: the real one talks MQTT through the
 * tunnel to the Pi, the demo one keeps a pretend house in memory.
 */
public interface LightGateway {

    /** The house as last heard. */
    House house();

    /** Sends a change to the bulb or room with this name. {@link Lights} has already checked both. */
    void send(String name, Change change);

    /**
     * Whether {@code name} is a bulb a message could not reach lately (it is sent nothing more until it answers, and
     * its newest order then, see {@link MqttGateway#HOLD_MS}), or one whose order the gateway still holds back for
     * its turn or its first steps: either way, sending it again now would only add to the queue.
     */
    default boolean busy(String name) {
        return false;
    }

    /**
     * Leaves {@code room}'s bulbs, all of them dark, holding the level and warmth they are to come on in, so the
     * switch-on that follows is a single message. Nothing lights. False when nothing was sent: the bulbs hold it
     * already, one of them is lit or was sent something a moment ago, or the house cannot be reached.
     */
    default boolean ready(String room, int brightness, int warmth) {
        return false;
    }

    /** Called after anything in {@link #house()} changes, from whichever thread heard it. */
    void listen(Runnable onChange);
}
