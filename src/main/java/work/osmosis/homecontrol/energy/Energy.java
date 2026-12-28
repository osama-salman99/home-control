package work.osmosis.homecontrol.energy;

import work.osmosis.homecontrol.home.Home;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Handover;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.lights.House;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.LightGateway;
import work.osmosis.homecontrol.lights.Link;
import work.osmosis.homecontrol.lights.Room;

/**
 * How much the lights use, added up as they go: each bulb's estimated draw ({@link Wattage}) times how
 * long it stayed that way, kept per bulb per day and saved to a file, so a restart keeps the history.
 * While the house can't be heard the bulbs are taken to carry on as they were last heard, and so they are while the
 * app itself is down for a moment (a deploy, a restart); a longer gap is not counted.
 */
@Service
public class Energy implements Handover {

    private static final Logger log = LoggerFactory.getLogger(Energy.class);
    /** Days shown on the page, and days kept in the file. */
    static final int SHOWN_DAYS = 30;
    static final int KEPT_DAYS = 400;
    /** A longer gap between two samples means the app was not running, so nothing is known about it. */
    static final Duration MAX_GAP = Duration.ofMinutes(5);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** A bulb Zigbee2MQTT was never told a name for goes by its radio address. */
    private static final java.util.regex.Pattern ADDRESS = java.util.regex.Pattern.compile("0x[0-9a-fA-F]{16}");

    /** One day's total, in watt-hours. */
    public record Day(String date, double wh) {
    }

    /** A room (or a bulb in no room): its use over the days shown, and its draw now. */
    public record Share(String name, double wh, double watts) {
    }

    /** What the page shows: the draw now, the last days, each room's share, and the price it costs at. */
    public record Report(double watts, double pricePerKwh, List<Day> days, List<Share> rooms, String since) {
    }

    private final LightGateway gateway;
    private final Path file;
    private final double price;
    private final Supplier<Instant> clock;
    /** Each bulb's draw as last heard. */
    private final Map<String, Double> watts = new HashMap<>();
    /** Watt-hours per bulb, per day. */
    private final TreeMap<LocalDate, Map<String, Double>> days = new TreeMap<>();
    private Instant last;
    private boolean unsaved;
    private Standby standby = Standby.alone();

    @Autowired
    public Energy(LightGateway gateway, @Value("${home.energy.file:}") String file,
                  @Value("${home.energy.price-per-kwh:0.30}") double price, Standby standby) {
        this(gateway, file.isBlank() ? null : Path.of(file), price, Instant::now);
        this.standby = standby;
        gateway.listen(this::sample);
    }

    /** With no file the totals live only in memory. */
    Energy(LightGateway gateway, Path file, double price, Supplier<Instant> clock) {
        this.gateway = gateway;
        this.file = file;
        this.price = price;
        this.clock = clock;
        load();
        // What was drawn when the totals were saved goes for the moment nobody counted.
        sample();
    }

    /** Adds up the time since the last sample at the draw then, and takes the draw now. */
    synchronized void sample() {
        Instant now = clock.get();
        long ms = Duration.between(last, now).toMillis();
        if (ms > 0 && ms <= MAX_GAP.toMillis() && !watts.isEmpty()) {
            Map<String, Double> day = days.computeIfAbsent(LocalDate.ofInstant(now, Home.zoneId()), d -> new LinkedHashMap<>());
            watts.forEach((name, w) -> day.merge(name, w * ms / 3_600_000.0, Double::sum));
            unsaved = true;
        }
        if (ms > 0) {
            last = now;
        }
        hear(gateway.house());
    }

    private void hear(House house) {
        if (house.link() != Link.CONNECTED) {
            return;
        }
        watts.clear();
        for (Light l : house.lights()) {
            watts.put(l.name(), Wattage.of(l));
        }
    }

    public synchronized Report report() {
        sample();
        House house = gateway.house();
        LocalDate today = LocalDate.ofInstant(clock.get(), Home.zoneId());
        LocalDate first = days.isEmpty() ? today : days.firstKey();
        LocalDate from = first.isAfter(today.minusDays(SHOWN_DAYS - 1)) ? first : today.minusDays(SHOWN_DAYS - 1);

        // Which room each bulb is in now; a bulb in no room stands for itself.
        Map<String, String> roomOf = new HashMap<>();
        Map<String, double[]> shares = new LinkedHashMap<>();
        for (Room r : house.rooms()) {
            shares.put(r.name(), new double[2]);
            r.lights().forEach(n -> roomOf.putIfAbsent(n, r.name()));
        }
        List<Day> shown = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(today); d = d.plusDays(1)) {
            Map<String, Double> bulbs = days.getOrDefault(d, Map.of());
            shown.add(new Day(d.toString(), round(bulbs.values().stream().mapToDouble(Double::doubleValue).sum())));
            bulbs.forEach((n, wh) -> shares.computeIfAbsent(roomOf.getOrDefault(n, n), k -> new double[2])[0] += wh);
        }
        watts.forEach((n, w) -> shares.computeIfAbsent(roomOf.getOrDefault(n, n), k -> new double[2])[1] += w);
        // A bulb in no room shows only while it uses something (under 5 Wh reads as 0.00 kWh), and a bulb never given a
        // name shows as "Unnamed bulb", not its radio address (0x0000…).
        List<Share> rooms = new ArrayList<>();
        Map<String, double[]> loose = new LinkedHashMap<>();
        shares.forEach((n, v) -> {
            if (house.rooms().stream().anyMatch(r -> r.name().equals(n))) {
                rooms.add(new Share(n, round(v[0]), round(v[1])));
            } else if (v[0] >= 5 || v[1] > 0) {
                double[] t = loose.computeIfAbsent(ADDRESS.matcher(n).matches() ? "Unnamed bulb" : n, k -> new double[2]);
                t[0] += v[0];
                t[1] += v[1];
            }
        });
        loose.forEach((n, v) -> rooms.add(new Share(n, round(v[0]), round(v[1]))));
        double now = watts.values().stream().mapToDouble(Double::doubleValue).sum();
        return new Report(round(now), price, shown, rooms, days.isEmpty() ? null : first.toString());
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    @Scheduled(fixedRate = 60_000, initialDelay = 60_000)
    void tick() {
        if (standby.active()) {
            sample();
            save();
        }
    }

    @PreDestroy
    void stop() {
        tick();
    }

    /** Adds up the draw until now and saves it, then counts nothing more until the house comes back. */
    @Override
    public synchronized void release() {
        sample();
        save();
        watts.clear();
    }

    /** Starts from the totals the other copy saved, and counts on from that moment. */
    @Override
    public synchronized void take() {
        days.clear();
        load();
        unsaved = false;
        sample();
    }

    synchronized void save() {
        if (file == null || !unsaved) {
            return;
        }
        days.headMap(LocalDate.ofInstant(clock.get(), Home.zoneId()).minusDays(KEPT_DAYS)).clear();
        Map<String, Map<String, Double>> out = new LinkedHashMap<>();
        days.forEach((d, bulbs) -> out.put(d.toString(), bulbs));
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            // Until when it is counted and what each bulb drew then. In the days' own shape, so an older release still
            // reads the file.
            JSON.writeValue(tmp.toFile(), Map.of("days", out, "until", Map.of(last.toString(), watts)));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            unsaved = false;
        } catch (IOException | JacksonException e) {
            log.warn("Could not save the energy totals to {}: {}", file, e.getMessage());
        }
    }

    private void load() {
        last = clock.get();
        watts.clear();
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            Map<String, Map<String, Map<String, Double>>> in = JSON.readValue(file.toFile(), new TypeReference<>() { });
            in.getOrDefault("days", Map.of()).forEach((d, bulbs) -> days.put(LocalDate.parse(d), new LinkedHashMap<>(bulbs)));
            in.getOrDefault("until", Map.of()).forEach((at, drew) -> {
                Instant until = Instant.parse(at);
                if (until.isBefore(last) && Duration.between(until, last).compareTo(MAX_GAP) <= 0) {
                    last = until;
                    watts.putAll(drew);
                }
            });
        } catch (RuntimeException e) {
            // Kept aside rather than written over, so nothing is lost to a bad read.
            Path aside = file.resolveSibling(file.getFileName() + ".bad-" + System.currentTimeMillis());
            log.warn("Could not read the energy totals in {} ({}); moved it to {}", file, e.getMessage(), aside);
            try {
                Files.move(file, aside);
            } catch (IOException ignored) {
                // Then the next save writes over it.
            }
            days.clear();
        }
    }
}
