package work.osmosis.homecontrol.reflex;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;

/**
 * Whoever was resting when the app stopped is still there when it starts: no tracker sees them, so {@link People} would not know.
 * It goes through the last while of the recordings ({@link PastPeople}) as soon as this copy has the house, and goes on from there.
 */
@Component
public class StillThere implements Handover {

    private static final Logger log = LoggerFactory.getLogger(StillThere.class);

    private final People people;
    private final PastPeople past;
    private final Standby standby;

    public StillThere(People people, PastPeople past, Standby standby) {
        this.people = people;
        this.past = past;
        this.standby = standby;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void started() {
        if (standby.active()) {
            take();
        }
    }

    /** On a thread of its own: it takes a moment, and nothing else about taking the house over may wait for it. */
    @Override
    public void take() {
        Thread.ofVirtual().name("still-there").start(this::look);
    }

    void look() {
        try {
            people.goOnFrom(past.until(System.currentTimeMillis()));
        } catch (RuntimeException e) {
            log.warn("Could not tell from the recordings who was there", e);
        }
    }
}
