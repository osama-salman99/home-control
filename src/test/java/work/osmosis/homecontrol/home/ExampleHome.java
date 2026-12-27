package work.osmosis.homecontrol.home;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import tools.jackson.core.type.TypeReference;
import work.osmosis.homecontrol.laundry.Presets;
import work.osmosis.homecontrol.placement.Placement;

/**
 * Every test runs in a made-up home ({@code example/home.json} and {@code example/laundry-presets.json} in the test
 * resources), put in force before each test so one that changes it cannot leak into the next. Registered for every
 * test through JUnit's extension discovery.
 */
public class ExampleHome implements BeforeAllCallback, BeforeEachCallback {

    public static final Home HOME = HomeFile.parse(read("example/home.json"));
    public static final Map<String, List<Presets.Preset>> PRESETS = HomeFile.JSON.readValue(
            read("example/laundry-presets.json"), new TypeReference<Map<String, List<Presets.Preset>>>() { });

    @Override
    public void beforeAll(ExtensionContext context) {
        useIt();
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        useIt();
    }

    /** Puts the example home and its presets in force. */
    public static void useIt() {
        Home.use(HOME);
        Presets.use(PRESETS);
    }

    /** Puts the example home in force with these sensors hanging where they do, as its home file would say. */
    public static void hanging(Map<Integer, Placement> sensors) {
        Map<Integer, Home.Spot> spots = new TreeMap<>();
        sensors.forEach((n, p) -> spots.put(n, new Home.Spot(p.x(), p.z(), p.height())));
        Home.use(new Home(HOME.zone(), HOME.location(), HOME.plan(), HOME.sensor(), HOME.otherSensors(), HOME.stand(), HOME.rest(), spots, HOME.furniture()));
    }

    /** Puts the example home in force with doors that lead out of every sensor's sight, each as {x1, z1, x2, z2} on the plan. */
    public static void waysOut(double[]... doors) {
        Home.Plan p = HOME.plan();
        plan(new Home.Plan(p.width(), p.depth(), p.inner(), p.bedroomWall(), p.bedroomEnd(), p.bathroomWall(), p.door(), p.seenThroughWall(),
                p.sharedFrom(), List.of(doors), p.walls(), p.glazing(), p.areas(), p.machines(), p.otherRooms()));
    }

    /** Puts the example home in force with the bedroom's door elsewhere along its wall. */
    public static void doorAt(double from, double to) {
        Home.Plan p = HOME.plan();
        plan(new Home.Plan(p.width(), p.depth(), p.inner(), p.bedroomWall(), p.bedroomEnd(), p.bathroomWall(), new double[] {from, to},
                p.seenThroughWall(), p.sharedFrom(), p.waysOut(), p.walls(), p.glazing(), p.areas(), p.machines(), p.otherRooms()));
    }

    private static void plan(Home.Plan plan) {
        Home.use(new Home(HOME.zone(), HOME.location(), plan, HOME.sensor(), HOME.otherSensors(), HOME.stand(), HOME.rest(), HOME.sensorSpots(),
                HOME.furniture()));
    }

    private static String read(String resource) {
        try (InputStream in = ExampleHome.class.getClassLoader().getResourceAsStream(resource)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(resource, e);
        }
    }
}
