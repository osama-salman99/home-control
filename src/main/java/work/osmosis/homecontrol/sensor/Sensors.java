package work.osmosis.homecontrol.sensor;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** The sensor for the page: the full reading for the 3D view, a short summary for the card, and the footprints. */
@Service
public class Sensors {

    /**
     * What the card says: is anyone there, how many the tracker sees, and the air. {@code quietSince} is when the
     * sensor was last heard, only while it is not answering: the page warns for a short silence and, past half an
     * hour, says calmly that it is off (unplugged, say, while nobody is home).
     */
    public record Summary(boolean online, boolean present, int people, boolean still, Double co2,
                          Double temperature, Double humidity, Double light, Instant quietSince) {
    }

    private final SensorGateway gateway;
    private final Footprints footprints = new Footprints();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sensor-footprints");
        t.setDaemon(true);
        return t;
    });

    private final QuietSince quiet;

    public Sensors(SensorGateway gateway) {
        this(gateway, () -> null);
    }

    @Autowired
    public Sensors(SensorGateway gateway, History history) {
        this(gateway, history::lastLive);
    }

    Sensors(SensorGateway gateway, Supplier<Instant> lastLive) {
        this.gateway = gateway;
        this.quiet = new QuietSince(lastLive);
        timer.scheduleAtFixedRate(() -> footprints.add(gateway.sensor()), 1, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    public Reading reading() {
        return gateway.sensor();
    }

    /** Null while the sensor has never said anything, so the page shows no card. */
    public Summary summary() {
        Reading r = gateway.sensor();
        return summary(r, quiet.of(r));
    }

    static Summary summary(Reading r, Instant quiet) {
        if (r == null) {
            return null;
        }
        Reading.Air a = r.air();
        boolean present = r.tracker().presence() || r.range().presence();
        boolean still = present && !r.tracker().moving() && !r.range().moving();
        return new Summary(r.online(), present, r.tracker().targets().size(), still,
                a.co2() == null ? null : (double) Math.round(a.co2()),
                a.temperature() == null ? null : Math.round(a.temperature() * 10) / 10.0,
                a.humidity() == null ? null : (double) Math.round(a.humidity()),
                a.light() == null ? null : Math.round(a.light() * 10) / 10.0,
                quiet);
    }

    public List<Footprints.Cell> footprints() {
        return footprints.cells();
    }

    Footprints walked() {
        return footprints;
    }

    public void watch(Runnable onReading) {
        gateway.watch(onReading);
    }
}
