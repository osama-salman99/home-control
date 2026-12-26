package work.osmosis.homecontrol.lights;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import work.osmosis.homecontrol.backup.BackupGateway;
import work.osmosis.homecontrol.backup.BackupWifi;
import work.osmosis.homecontrol.laundry.LaundryGateway;
import work.osmosis.homecontrol.laundry.Machine;
import work.osmosis.homecontrol.speaker.Speaker;
import work.osmosis.homecontrol.speaker.SpeakerGateway;

/**
 * A made-up house of three rooms, for working on the page without a hub ({@code home.gateway=demo}).
 * Changes land at once, the way real bulbs report back.
 */
@Component
@ConditionalOnProperty(name = "home.gateway", havingValue = "demo")
public class DemoGateway implements LightGateway, SpeakerGateway, LaundryGateway, BackupGateway {

    private static final class Bulb {
        final String name;
        final boolean colour;
        boolean on;
        int brightness;
        int warmth;
        String hex;

        Bulb(String name, boolean colour, boolean on, int brightness, int warmth, String hex) {
            this.name = name;
            this.colour = colour;
            this.on = on;
            this.brightness = brightness;
            this.warmth = warmth;
            this.hex = hex;
        }
    }

    private final Map<String, Bulb> bulbs = new LinkedHashMap<>();
    private final Map<String, List<String>> rooms = new LinkedHashMap<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final Instant since = Instant.now();
    private Speaker speaker = new Speaker(true, "Speaker", true, 64, null);
    private volatile BackupWifi.State backup = new BackupWifi.State(false, null, null, null);
    private final Map<String, Machine> laundry = new LinkedHashMap<>();
    private final List<Runnable> laundryListeners = new CopyOnWriteArrayList<>();

    public DemoGateway() {
        List<String> kitchen = new ArrayList<>(), living = new ArrayList<>(), bedroom = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            bulbs.put("Kitchen " + i, new Bulb("Kitchen " + i, true, true, 200, 370, null));
            kitchen.add("Kitchen " + i);
        }
        for (int i = 1; i <= 4; i++) {
            bulbs.put("Living room " + i, new Bulb("Living room " + i, true, false, 120, 454, null));
            living.add("Living room " + i);
        }
        for (int i = 1; i <= 2; i++) {
            bulbs.put("Bedroom " + i, new Bulb("Bedroom " + i, false, false, 80, 454, null));
            bedroom.add("Bedroom " + i);
        }
        rooms.put("Kitchen", kitchen);
        rooms.put("Living room", living);
        rooms.put("Bedroom", bedroom);
        long now = System.currentTimeMillis();
        laundry.put("washer", new Machine("washer", true, "running", "rinse", null, 42, false, null, now + 42 * 60_000L)
                .with(new Machine.Detail("1C", 62, false, 14_300, 512, 28, List.of(
                        new Machine.Setting("temperature", "40", List.of("Cold", "20", "30", "40", "60", "90")),
                        new Machine.Setting("spin", "1400", List.of("RinseHold", "NoSpin", "400", "800", "1000", "1200", "1400")),
                        new Machine.Setting("rinses", "2", List.of("0", "1", "2", "3", "4", "5"))))));
        laundry.put("dryer", new Machine("dryer", true, "ready", null, null, 200, true, null, null)
                .with(new Machine.Detail("51", 1, false, 9_100, null, null, List.of(
                        new Machine.Setting("dryLevel", "Normal", List.of("Less", "Normal", "More")),
                        new Machine.Setting("dryTime", "00:00:00", List.of("00:00:00", "00:30:00", "01:00:00", "01:30:00",
                                "02:00:00", "02:30:00", "03:00:00")),
                        new Machine.Setting("wrinklePrevent", "On", List.of("Off", "On"))),
                        List.of(new Machine.Setting("stayConnect", "On", List.of("Off", "On")),
                                new Machine.Setting("takeOut", "30", List.of("0", "30", "60", "90")),
                                new Machine.Setting("sound", "Low", List.of("Off", "Low", "Med", "High")),
                                new Machine.Setting("melody", "1", List.of("1", "2", "3")),
                                new Machine.Setting("dampAlert", "Off", List.of("Off", "On")),
                                new Machine.Setting("drumLight", "On", List.of("Off", "On")),
                                new Machine.Setting("welcome", "Dynamic", List.of("Off", "Dynamic"))))));
    }

    @Override
    public synchronized House house() {
        List<Light> lights = new ArrayList<>();
        for (Bulb b : bulbs.values()) {
            String vendor = b.name.startsWith("Kitchen") ? "Innr" : "Philips";
            double[] xy = b.hex != null ? Colours.toBulb(b.hex, Colours.gamut(vendor)) : null;
            String shade = xy != null ? Colours.fromBulb(xy[0], xy[1], Colours.gamut(vendor)) : Colours.fromMired(b.warmth);
            lights.add(new Light(b.name, vendor,
                    b.colour ? "Colour bulb" : "White bulb", true, true, b.colour,
                    b.name.startsWith("Kitchen") ? 153 : 154, b.name.startsWith("Kitchen") ? 556 : 455,
                    b.on, b.brightness, b.warmth, b.hex != null ? "xy" : "color_temp", shade,
                    xy != null ? xy[0] : null, xy != null ? xy[1] : null, true,
                    // A signal strength for each, and one bulb that reaches the hub through its neighbour,
                    // so the page's network view has something to show.
                    b.name.startsWith("Kitchen") ? 3 : 4, b.name.equals("Kitchen 2") ? "Kitchen 1" : null));
        }
        List<Room> list = new ArrayList<>();
        rooms.forEach((n, m) -> list.add(new Room(n, List.copyOf(m))));
        return new House(Link.CONNECTED, since, List.copyOf(list), List.copyOf(lights));
    }

    @Override
    public void send(String name, Change change) {
        synchronized (this) {
            List<String> targets = rooms.containsKey(name) ? rooms.get(name) : List.of(name);
            for (String t : targets) {
                Bulb b = bulbs.get(t);
                if (b == null) {
                    continue;
                }
                if (change.on() != null) {
                    b.on = change.on();
                }
                if (change.brightness() != null) {
                    b.brightness = change.brightness();
                    // Zigbee2MQTT switches a bulb on when it is given a brightness.
                    b.on = true;
                }
                if (change.warmth() != null) {
                    b.warmth = Math.max(153, Math.min(t.startsWith("Kitchen") ? 556 : 455, change.warmth()));
                    b.hex = null;
                }
                if (change.colour() != null) {
                    b.hex = change.colour();
                }
            }
        }
        listeners.forEach(Runnable::run);
    }

    @Override
    public BackupWifi.State backupWifi() {
        return backup;
    }

    @Override
    public void tryBackupWifi(boolean on) {
        backup = new BackupWifi.State(on, on ? "try" : null, on ? Instant.now().getEpochSecond() + 600 : null, backup.joined());
    }

    @Override
    public synchronized Speaker speaker() {
        return speaker;
    }

    @Override
    public void command(String json) {
        synchronized (this) {
            Speaker s = speaker;
            speaker = new Speaker(true, s.name(), json.contains("\"on\""), s.battery(), null);
        }
        listeners.forEach(Runnable::run);
    }

    @Override
    public void listen(Runnable onChange) {
        listeners.add(onChange);
    }

    @Override
    public synchronized List<Machine> machines() {
        return List.copyOf(laundry.values());
    }

    @Override
    public void tellMachine(String id, String json) {
        synchronized (this) {
            Machine m = laundry.get(id);
            if (json.contains("power/vs/0")) {
                // Switched on it stands ready; switched off it keeps what it was set to.
                boolean on = json.contains("\"On\"");
                laundry.put(id, new Machine(id, true, on ? "ready" : "off", null, null, on ? m.minutesLeft() : null,
                        on && m.remoteStart(), null, null).with(m.detail()));
            } else if (json.contains("\"set\"")) {
                laundry.put(id, m.with(pretend(m.detail(), json)));
            } else {
                String state = json.contains("\"start\"") ? "running" : json.contains("\"pause\"") ? "paused" : "ready";
                Integer left = state.equals("ready") ? null : m.minutesLeft() == null ? 90 : m.minutesLeft();
                Long at = state.equals("ready") ? null : System.currentTimeMillis() + left * 60_000L;
                laundry.put(id, new Machine(id, true, state, state.equals("ready") ? null : id.equals("dryer") ? "dry" : "wash",
                        null, left, m.remoteStart(), null, at).with(m.detail()));
            }
        }
        laundryListeners.forEach(Runnable::run);
    }

    /** What a real machine would report after being given a program or a setting. */
    private static Machine.Detail pretend(Machine.Detail d, String json) {
        java.util.regex.Matcher course = java.util.regex.Pattern.compile("Course_(\\w+)").matcher(json);
        if (course.find()) {
            return new Machine.Detail(course.group(1), d.progress(), d.kidsLock(), d.energyWh(), d.waterLitres(), d.washes(),
                    d.settings(), d.options());
        }
        if (json.contains("buzzersound/vs/0") || json.contains("course/vs/0")) {
            return d.with(d.settings(), work.osmosis.homecontrol.laundry.Options.after(d.options(), json));
        }
        Map<String, String> names = Map.of("waterTemperature", "temperature", "spinLevel", "spin", "rinseCycles", "rinses",
                "dryLevel", "dryLevel", "dryTime", "dryTime", "wrinklePrevent", "wrinklePrevent");
        java.util.regex.Matcher set = java.util.regex.Pattern.compile("da\\.(\\w+)\":\"([^\"]*)\"").matcher(json);
        if (!set.find() || !names.containsKey(set.group(1))) {
            return d;
        }
        String key = names.get(set.group(1)), value = set.group(2);
        return d.with(d.settings().stream()
                .map(s -> s.key().equals(key) ? new Machine.Setting(key, value, s.choices()) : s).toList(), d.options());
    }

    @Override
    public void listenLaundry(Runnable onChange) {
        laundryListeners.add(onChange);
    }
}
