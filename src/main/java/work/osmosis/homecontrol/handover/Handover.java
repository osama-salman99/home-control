package work.osmosis.homecontrol.handover;

/**
 * A part that must act in one copy of the app only. During a deploy two copies run side by side for a few seconds;
 * the one that has the house talks to the Pi, runs the timers and writes the files, and the other waits. When the
 * house is handed over, every part of the old copy lets go before any part of the new copy takes it.
 */
public interface Handover {

    /** This copy is handing the house over, or is being stopped: stop acting, and put on the disk whatever is still only in memory. */
    default void release() {
    }

    /** This copy is taking the house: read again what the other copy left on the disk, then act. */
    default void take() {
    }

    /** The link to the house itself: let go of first and taken last, so nothing acts on a half-moved house. */
    default boolean link() {
        return false;
    }
}
