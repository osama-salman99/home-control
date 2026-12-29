package work.osmosis.homecontrol.reflex;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.lights.Change;
import work.osmosis.homecontrol.lights.House;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.LightLog;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.Room;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.Reading;

/** A restart, at any moment, changes nothing about the lights: the same evening goes the same way with one and without. */
class RestartTest {

    static final int LIVING = 3, COOKING = 2, SLEEPING = 1;
    static final double[] SEAT = {1.5, 2.0}, COUNTER = {2.0, 7.6}, BED = {7.6, 2.6};

    @TempDir
    Path dir;
    private final List<Flat> flats = new ArrayList<>();

    @AfterEach
    void stop() {
        flats.forEach(f -> f.timer.shutdownNow());
    }

    /** A home that is recorded while the app runs, and an app that can be started anew in it. */
    final class Flat {
        final Path files;
        final ReflexTest.HandClock clock = new ReflexTest.HandClock();
        final long began = clock.now.toEpochMilli();
        final ReflexTest.FakeLights bulbs = new ReflexTest.FakeLights() {
            @Override
            public House house() {
                House h = super.house();
                List<Room> rooms = new ArrayList<>(h.rooms());
                rooms.add(new Room("Bedroom", List.of("Bedroom 1")));
                List<Light> all = new ArrayList<>(h.lights());
                all.add(light("Bedroom 1"));
                return new House(h.link(), h.linkSince(), rooms, all);
            }

            @Override
            public void send(String name, Change change) {
                super.send(name, change);
                if (change.on() != null) {
                    switches.add(new Switch(Duration.ofMillis(clock.now.toEpochMilli() - began), name, change.on()));
                }
                if (change.brightness() != null) {
                    levels.put(name, change.brightness());
                }
            }
        };
        ReflexTest.HandTimer timer = new ReflexTest.HandTimer(clock);
        final Map<Integer, ReflexTest.FakeSensor> radars = new TreeMap<>();
        final Map<Integer, List<History.Frame>> recorded = new TreeMap<>();
        final List<Switch> switches = new ArrayList<>();
        final Map<String, Integer> levels = new TreeMap<>();
        /** The steps before which the app is started anew, and how many steps it is away for. */
        List<Integer> restarts = List.of();
        int away;
        private int step;
        Lights lights;
        Presence presence;
        Reflex rule;

        Flat(String name) throws Exception {
            files = Files.createDirectories(dir.resolve(name));
            flats.add(this);
            bulbs.tracks = true;
            for (int n : RoomSensorsTest.PLACES.keySet()) {
                radars.put(n, new ReflexTest.FakeSensor());
                recorded.put(n, new ArrayList<>());
            }
            app();
            rule.apply(new Reflex.Request("Bedroom", true, null));
            radars.values().forEach(r -> r.sees(false));
        }

        private Reading reading(int n) {
            Reading r = radars.get(n).sensor();
            return r == null || r.heardAt() == null ? r : new Reading(r.online(), clock.now, r.tracker(), r.range(), r.air());
        }

        private void app() {
            lights = new Lights(bulbs, new LightLog(bulbs, files.resolve("lights.jsonl"), clock::instant), 1000, 10).by(() -> clock.now.toEpochMilli());
            presence = new Presence(new Presence.Eyes() {
                @Override
                public List<Integer> numbers() {
                    return List.copyOf(radars.keySet());
                }

                @Override
                public Reading reading(int number) {
                    return Flat.this.reading(number);
                }

                @Override
                public Placement placement(int number) {
                    return RoomSensorsTest.PLACES.get(number);
                }

                @Override
                public Integer in(FloorPlan.Room room) {
                    return sensorIn(room);
                }

                @Override
                public void watch(IntConsumer onReading) {
                    radars.forEach((n, r) -> r.watch(() -> onReading.accept(n)));
                }
            }, null, clock);
            rule = new Reflex(presence, lights, new ObjectMapper(), files.resolve("reflex.json").toString(), timer, clock);
            rule.levelBy(room -> new Reflex.Level(200, 370, "as it is now"));
        }

        /** The app is stopped without a word, and a new one goes on from the files and the recordings. */
        void restart() {
            radars.values().forEach(r -> r.watchers.clear());
            timer.shutdownNow();
            timer = new ReflexTest.HandTimer(clock);
            for (int i = 0; i < away; i++) {
                clock.now = clock.now.plusMillis(History.FRAME_MS);
            }
            app();
            StillThere still = new StillThere(presence, new PastRooms.Records() {
                @Override
                public List<History.Frame> sampled(int number, long at, int count, long step) {
                    List<History.Frame> out = new ArrayList<>(), all = recorded.get(number);
                    for (int i = 0; i < count; i++) {
                        long t = at + i * step;
                        int k = (int) Math.floorDiv(t - began, History.FRAME_MS);
                        out.add(new History.Frame(t, k < 0 || all.isEmpty() ? null : all.get(Math.min(k, all.size() - 1)).reading()));
                    }
                    return out;
                }

                @Override
                public Placement placement(int number, long at) {
                    return RoomSensorsTest.PLACES.get(number);
                }

                @Override
                public List<Integer> numbers() {
                    return List.copyOf(radars.keySet());
                }

                @Override
                public Integer in(FloorPlan.Room room) {
                    return sensorIn(room);
                }
            }, null, Standby.alone(), () -> clock.now.toEpochMilli());
            still.look(clock.now.toEpochMilli());
        }

        /** A fifth of a second in which the sensors say what they say now. */
        void tick() {
            if (restarts.contains(step++)) {
                restart();
            }
            radars.values().forEach(r -> List.copyOf(r.watchers).forEach(Runnable::run));
            recorded.forEach((n, l) -> l.add(new History.Frame(clock.now.toEpochMilli(), reading(n))));
            clock.now = clock.now.plusMillis(History.FRAME_MS);
            timer.fireDue();
        }

        void idles(double seconds) {
            for (int i = 0; i < seconds * 5; i++) {
                tick();
            }
        }

        void sees(int sensor, double x, double z) {
            double[] t = ReflexTest.tracker(RoomSensorsTest.PLACES.get(sensor), new double[] {x, z});
            ReflexTest.FakeSensor r = radars.get(sensor);
            r.say("sensor/ld2450_target-1_x/state", (int) Math.round(-t[0] * 1000));
            r.say("sensor/ld2450_target-1_y/state", (int) Math.round(t[1] * 1000));
            r.sensor.accept("binary_sensor/ld2450_presence/state", "ON".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        /** Walks at a metre a second, seen by one sensor. */
        void walks(int sensor, double[] from, double[] to) {
            int steps = (int) Math.ceil(Math.hypot(to[0] - from[0], to[1] - from[1]) / 0.2);
            for (int i = 1; i <= steps; i++) {
                sees(sensor, from[0] + (to[0] - from[0]) * i / steps, from[1] + (to[1] - from[1]) * i / steps);
                tick();
            }
        }

        void lost(int sensor) {
            radars.get(sensor).say("sensor/ld2450_target-1_x/state", 0);
            radars.get(sensor).say("sensor/ld2450_target-1_y/state", 0);
            radars.get(sensor).sensor.accept("binary_sensor/ld2450_presence/state", "OFF".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        /** Stays at a spot, shifting a little as anyone does. */
        void stays(int sensor, double[] at, double seconds) {
            for (int i = 0; i < seconds * 5; i++) {
                sees(sensor, at[0] + (i % 2) * 0.03, at[1]);
                tick();
            }
        }

        /** Whether the range radar of a sensor feels someone still. */
        void felt(int sensor, boolean someone) {
            radars.get(sensor).say("sensor/ld2412_g03_still_energy/state", someone ? 60 : 2);
            radars.get(sensor).say("sensor/ld2412_g04_still_energy/state", someone ? 40 : 2);
        }
    }

    private static Integer sensorIn(FloorPlan.Room room) {
        return switch (room) {
            case LIVING_ROOM -> LIVING;
            case KITCHEN -> COOKING;
            case BEDROOM -> SLEEPING;
            default -> null;
        };
    }

    /** One room switched, by when since the start. */
    record Switch(Duration at, String room, boolean on) {
    }

    /** In, a seat for a while, still at the kitchen's counter where only the range radar feels them, to bed, up again and out. */
    private static void evening(Flat f) {
        f.idles(70);
        f.walks(LIVING, new double[] {3.5, 3.4}, SEAT);
        f.stays(LIVING, SEAT, 20);
        f.walks(LIVING, SEAT, new double[] {2.0, 5.6});
        f.lost(LIVING);
        f.walks(COOKING, new double[] {2.0, 5.8}, COUNTER);
        f.felt(COOKING, true);
        f.lost(COOKING);
        f.idles(50);
        f.felt(COOKING, false);
        f.walks(COOKING, COUNTER, new double[] {2.0, 5.6});
        f.lost(COOKING);
        f.walks(LIVING, new double[] {2.0, 5.4}, new double[] {4.4, 2.8});
        f.lost(LIVING);
        f.walks(SLEEPING, new double[] {4.6, 2.8}, new double[] {6.4, 2.9});
        f.walks(SLEEPING, new double[] {6.4, 2.9}, BED);
        f.felt(SLEEPING, true);
        f.stays(SLEEPING, BED, 200);
        f.felt(SLEEPING, false);
        f.walks(SLEEPING, BED, new double[] {6.4, 2.9});
        f.walks(SLEEPING, new double[] {6.4, 2.9}, new double[] {4.6, 2.8});
        f.lost(SLEEPING);
        f.walks(LIVING, new double[] {4.4, 2.8}, new double[] {3.5, 3.4});
        f.lost(LIVING);
        f.idles(100);
    }

    /** The rooms switched, in their order, each at most {@code late} later than without a restart. */
    private static void sameAs(Flat plain, Flat f, Duration late, String when) {
        assertThat(f.switches).as(when).extracting(s -> s.room() + " " + s.on())
                .containsExactlyElementsOf(plain.switches.stream().map(s -> s.room() + " " + s.on()).toList());
        for (int i = 0; i < f.switches.size(); i++) {
            assertThat(f.switches.get(i).at()).as(when + ", switch " + i + " of " + plain.switches)
                    .isBetween(plain.switches.get(i).at().minusMillis(600), plain.switches.get(i).at().plus(late));
        }
    }

    @Test
    void aRestartAtAnyMomentOfAnEveningChangesNoSwitch() throws Exception {
        Flat plain = new Flat("plain");
        evening(plain);
        assertThat(plain.switches).as("the evening itself").hasSizeGreaterThanOrEqualTo(8);
        for (int at = 360; at < plain.step; at += 53) {
            Flat f = new Flat("at" + at);
            f.restarts = List.of(at);
            evening(f);
            sameAs(plain, f, Duration.ofMillis(600), "a restart " + at / 5 + " s in");
        }
    }

    @Test
    void neitherDoesOneAfterAnother() throws Exception {
        Flat plain = new Flat("plain");
        evening(plain);
        Flat f = new Flat("often");
        f.restarts = java.util.stream.IntStream.iterate(400, i -> i < plain.step, i -> i + 97).boxed().toList();
        evening(f);
        sameAs(plain, f, Duration.ofMillis(600), "a restart every 20 s");
    }

    /** The half hour goes on, from the level it had come to. */
    @Test
    void theBedroomGoesOnDimmingWhereItWas() throws Exception {
        Flat f = new Flat("dims");
        f.idles(70);
        f.walks(SLEEPING, new double[] {4.6, 2.8}, new double[] {6.4, 2.9});
        f.walks(SLEEPING, new double[] {6.4, 2.9}, BED);
        f.felt(SLEEPING, true);
        f.stays(SLEEPING, BED, 20 * 60);
        Instant till = f.rule.state().rooms().get("Bedroom").dimsTill();
        assertThat(till).isNotNull();
        f.bulbs.level = f.levels.get("Bedroom");
        f.restart();
        f.stays(SLEEPING, BED, 70);
        assertThat(f.rule.state().rooms().get("Bedroom").dimsTill()).isBetween(till.minusSeconds(3), till.plusSeconds(3));
        f.stays(SLEEPING, BED, 11 * 60);
        assertThat(f.switches.getLast()).extracting(Switch::room, Switch::on).containsExactly("Bedroom", false);
        assertThat(f.switches.getLast().at().minusMillis(till.toEpochMilli() - f.began)).isBetween(Duration.ofSeconds(-3), Duration.ofSeconds(3));
        // Dimmed out by the rule: getting up still lights it, also after another restart.
        f.stays(SLEEPING, BED, 10);
        f.restart();
        f.felt(SLEEPING, false);
        f.walks(SLEEPING, BED, new double[] {8.4, 4.4});
        f.stays(SLEEPING, new double[] {8.4, 4.4}, 2);
        assertThat(f.switches.getLast()).extracting(Switch::room, Switch::on).containsExactly("Bedroom", true);
    }

    /** The version before this one kept nothing of when the light came on: the first start of this one goes on all the same. */
    @Test
    void theBedroomGoesOnDimmingWithNothingKeptOfItsLight() throws Exception {
        Flat f = new Flat("before");
        f.idles(70);
        f.walks(SLEEPING, new double[] {4.6, 2.8}, new double[] {6.4, 2.9});
        f.walks(SLEEPING, new double[] {6.4, 2.9}, BED);
        f.felt(SLEEPING, true);
        f.stays(SLEEPING, BED, 10 * 60);
        Instant till = f.rule.state().rooms().get("Bedroom").dimsTill();
        Path kept = f.files.resolve("reflex.json");
        Files.writeString(kept, Files.readString(kept).replaceAll("\"(litSince|darkSince)\":\"[^\"]*\",?", ""));
        f.restart();
        f.stays(SLEEPING, BED, 70);
        assertThat(f.rule.state().rooms().get("Bedroom").dimsTill()).isBetween(till.minusSeconds(3), till.plusSeconds(3));
    }

    /** Whoever walks into a dark room while the app is away for a few seconds finds it lit once it is back. */
    @Test
    void someoneWhoCameInMeanwhileGetsTheLight() throws Exception {
        Flat f = new Flat("meanwhile");
        f.idles(70);
        f.walks(LIVING, new double[] {3.5, 3.4}, SEAT);
        int sent = f.switches.size();
        f.walks(LIVING, SEAT, new double[] {2.0, 5.6});
        f.lost(LIVING);
        f.away = 10;
        f.restart();
        f.walks(COOKING, new double[] {2.0, 6.6}, COUNTER);
        assertThat(f.switches.subList(sent, f.switches.size())).extracting(Switch::room, Switch::on)
                .contains(org.assertj.core.groups.Tuple.tuple("Kitchen", true));
    }

    /** A field added to a room later must be taken over too. */
    @Test
    void nothingKnownOfARoomIsLeftBehind() throws Exception {
        Flat f = new Flat("fields");
        Presence a = f.presence, b = new Flat("other").presence;
        Field zones = Presence.class.getDeclaredField("zones");
        zones.setAccessible(true);
        Object from = ((List<?>) zones.get(a)).getLast(), to = ((List<?>) zones.get(b)).getLast();
        for (Field x : from.getClass().getDeclaredFields()) {
            x.setAccessible(true);
            if (Modifier.isStatic(x.getModifiers()) || x.isSynthetic() || x.getName().equals("room") || x.getName().equals("name")) {
                continue;
            }
            Object v = x.get(from);
            if (Modifier.isFinal(x.getModifiers())) {
                fill(v);
            } else if (x.getType() == boolean.class) {
                x.set(from, !(Boolean) x.get(to));
            } else if (x.getType() == int.class) {
                x.set(from, 41);
            } else if (x.getType() == Instant.class) {
                x.set(from, Instant.EPOCH);
            } else if (x.getType() == double[].class) {
                x.set(from, new double[] {4, 1});
            } else if (x.getType().isEnum()) {
                x.set(from, x.getType().getEnumConstants()[0]);
            } else {
                x.set(from, java.util.Set.of(41));
            }
        }
        java.lang.reflect.Method m = from.getClass().getDeclaredMethod("goOnFrom", from.getClass());
        m.setAccessible(true);
        m.invoke(to, from);
        for (Field x : from.getClass().getDeclaredFields()) {
            if (!Modifier.isStatic(x.getModifiers()) && !x.isSynthetic()) {
                x.setAccessible(true);
                assertThat(x.get(to)).as(x.getName()).isEqualTo(x.get(from));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void fill(Object kept) {
        if (kept instanceof Map<?, ?> m) {
            ((Map<Object, Object>) m).put(41, Instant.EPOCH);
        } else {
            ((Collection<Object>) kept).add(41);
        }
    }
}
