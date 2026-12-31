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
     * Whether {@code name} is a bulb a message could not reach lately (it is sent nothing more until it answers, see
     * {@link MqttGateway#HOLD_MS}), or one whose order the gateway still holds back for its turn or its first steps:
     * either way, sending it again now would only add to the queue.
     */
    default boolean busy(String name) {
        return false;
    }

    /**
     * Whether {@code bulb} is one a message could not reach lately: an order sent to it now, alone or with its room,
     * is taken to be lost, and whoever keeps what the bulbs should be is told once it can be reached again.
     */
    default boolean unreachable(String bulb) {
        return false;
    }

    /**
     * What the gateway tells whoever keeps what the bulbs should be ({@link LightWatcher}) about reaching them. The
     * gateway itself remembers no order: it only says when a bulb could have missed one, and when it can take it.
     */
    interface Reach {

        /** A message could not reach {@code bulb}; nothing more goes to it until it answers or has been silent a while. */
        void unreachable(String bulb);

        /** {@code bulb} said how it is, itself and just now: neither a room's order repeated as its state nor something kept from before. */
        void heard(String bulb);

        /** {@code bulb} still has not answered, and orders go to it again from now on. */
        void stillSilent(String bulb);

        /** The hub calls {@code bulb} offline. */
        void away(String bulb);

        /** The connection to the house dropped, or was let go of. */
        void lost();
    }

    /** Tells {@code reach} from now on. */
    default void reach(Reach reach) {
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
