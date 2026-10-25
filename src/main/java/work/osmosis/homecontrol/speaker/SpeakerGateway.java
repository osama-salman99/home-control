package work.osmosis.homecontrol.speaker;

/** The way to the speaker: the real one goes through the Pi's message hub, the demo one pretends. */
public interface SpeakerGateway {

    /** The speaker as last heard, or null if the Pi has never reported one. */
    Speaker speaker();

    /** Sends a command the Pi's speaker bridge understands. {@link Speakers} has already checked it. */
    void command(String json);

    /** Called after {@link #speaker()} changes, from whichever thread heard it. */
    void listen(Runnable onChange);
}
