package work.osmosis.homecontrol.speaker;

import org.springframework.stereotype.Service;

/**
 * Every speaker command passes through here: it must be on or off, the speaker must be there to hear it,
 * and there is a cap on how many go out a second. Switching on joins the speaker to the phone; the phone
 * and the speaker keep their volumes in step themselves.
 */
@Service
public class Speakers {

    /** What the page asks for: a power of "on" or "off". */
    public record Request(String power) {
    }

    /** A command that was refused, with the reason the page shows. */
    public static class Refused extends RuntimeException {
        Refused(String reason) {
            super(reason);
        }
    }

    static final int BURST = 10;
    static final double PER_SECOND = 8;

    private final SpeakerGateway gateway;
    private double tokens = BURST;
    private long last = System.nanoTime();

    public Speakers(SpeakerGateway gateway) {
        this.gateway = gateway;
    }

    public Speaker speaker() {
        return gateway.speaker();
    }

    public void apply(Request r) {
        if (r.power() == null || !r.power().equals("on") && !r.power().equals("off")) {
            throw new Refused("The speaker is either on or off");
        }
        Speaker s = gateway.speaker();
        if (s == null || !s.available()) {
            throw new IllegalStateException("Can't reach the speaker right now");
        }
        take();
        gateway.command("{\"power\":\"" + r.power() + "\"}");
    }

    private synchronized void take() {
        long now = System.nanoTime();
        tokens = Math.min(BURST, tokens + (now - last) / 1e9 * PER_SECOND);
        last = now;
        if (tokens < 1) {
            throw new Refused("Too many changes at once");
        }
        tokens -= 1;
    }
}
