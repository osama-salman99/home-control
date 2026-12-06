package work.osmosis.homecontrol.laundry;

import java.util.List;

/** The way to the washer and dryer: the real one goes through the Pi's message hub, the demo one pretends. */
public interface LaundryGateway {

    /** The machines the Pi has reported, washer first; empty until the laundry bridge has said anything. */
    List<Machine> machines();

    /** Sends a command the Pi's laundry bridge understands. {@link Laundry} has already checked it. */
    void tellMachine(String id, String json);

    /** Called after {@link #machines()} changes, from whichever thread heard it. */
    void listenLaundry(Runnable onChange);
}
