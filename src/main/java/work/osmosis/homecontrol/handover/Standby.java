package work.osmosis.homecontrol.handover;

import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Whether this copy has the house. The deployer runs two copies for a few seconds while it switches traffic (see
 * the deployer repo's deployer/slots.go); a copy that starts while the other one has the house waits, and the deployer
 * then asks the old copy to let go and this one to take over, on the management port: {@code POST
 * /actuator/handover {"action": "release"|"take"}}. A copy that starts alone (a reboot, a restart) has the house at
 * once.
 * <p>
 * A waiting copy also keeps an eye on the other one, so the house is never left with nobody: if the other copy
 * stops answering, or lets go without anyone taking over, this one takes the house after a few seconds.
 * <p>
 * A copy that is stopped (a restart, a reboot) lets go in the same way before anything of it is taken down, so what
 * was only in memory is on the disk for whichever copy starts next.
 */
@Component
@Endpoint(id = "handover")
public class Standby {

    private static final Logger log = LoggerFactory.getLogger(Standby.class);
    /** How often a waiting copy looks at the other one. */
    static final long LOOK_SECONDS = 2;
    /** Looks in a row that find nobody with the house before this copy takes it. */
    static final int GIVE_UP = 3;

    private final Supplier<List<Handover>> parts;
    private final URI other;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "standby");
        t.setDaemon(true);
        return t;
    });
    private static final Standby ALONE = new Standby(List::of, "");
    private volatile boolean active;
    /** This copy is stopping: it never takes the house again, also when nobody else has it. */
    private boolean closing;
    private int missed;

    /** For parts made without Spring, as in the tests: the only copy, so it always has the house. */
    public static Standby alone() {
        return ALONE;
    }

    @Autowired
    public Standby(ObjectProvider<Handover> parts, @Value("${home.standby.other:}") String other) {
        this(() -> parts.stream().toList(), other);
        if (this.other != null) {
            timer.scheduleWithFixedDelay(this::look, LOOK_SECONDS, LOOK_SECONDS, TimeUnit.SECONDS);
        }
    }

    Standby(Supplier<List<Handover>> parts, String other) {
        this.parts = parts;
        this.other = other.isBlank() ? null : URI.create(other.trim());
        active = this.other == null || !Boolean.TRUE.equals(otherActive());
        if (!active) {
            log.info("The other copy has the house; this one waits until it is handed over");
        }
    }

    /** The app is being stopped: the first thing said of it, while every part still works. */
    @EventListener(ContextClosedEvent.class)
    synchronized void closing() {
        closing = true;
        timer.shutdownNow();
        release();
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    /** Whether this copy talks to the house, runs its timers and writes its files. */
    public boolean active() {
        return active;
    }

    @ReadOperation
    public Map<String, Object> state() {
        return Map.of("active", active);
    }

    @WriteOperation
    public Map<String, Object> handover(String action) {
        switch (action) {
            case "take" -> take("the deployer handed it over");
            case "release" -> release();
            default -> throw new IllegalArgumentException("Unknown action " + action + "; expected take or release");
        }
        return state();
    }

    synchronized void take(String why) {
        if (active || closing) {
            return;
        }
        log.info("Taking the house over: {}", why);
        active = true;
        missed = 0;
        each(Comparator.comparing(Handover::link), Handover::take);
    }

    synchronized void release() {
        if (!active) {
            return;
        }
        log.info("Handing the house over to the other copy");
        // Not acting first: letting go of the link makes the sensor look gone, and a part still acting on that would
        // put it on the disk for the other copy (the left-on alert forgot the empty spell on every deploy).
        active = false;
        missed = 0;
        each(Comparator.comparing(Handover::link).reversed(), Handover::release);
    }

    /** One part that fails must not keep the others from letting go or taking over. */
    private void each(Comparator<Handover> order, Consumer<Handover> step) {
        parts.get().stream().sorted(order).forEach(p -> {
            try {
                step.accept(p);
            } catch (RuntimeException e) {
                log.warn("A part failed while the house changed hands: {}", e.toString(), e);
            }
        });
    }

    /** While waiting: take the house if the other copy has gone, or let go of it and nobody took over. */
    synchronized void look() {
        if (active) {
            return;
        }
        Boolean has = otherActive();
        missed = Boolean.TRUE.equals(has) ? 0 : missed + 1;
        if (missed >= GIVE_UP) {
            take(has == null ? "the other copy stopped answering" : "the other copy let go and nobody took over");
        }
    }

    /** Whether the other copy says it has the house; null when it does not answer. */
    private Boolean otherActive() {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(other).timeout(Duration.ofSeconds(1)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                return null;
            }
            String body = r.body().replace(" ", "");
            return body.contains("\"active\":true") ? Boolean.TRUE : body.contains("\"active\":false") ? Boolean.FALSE : null;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }
}
