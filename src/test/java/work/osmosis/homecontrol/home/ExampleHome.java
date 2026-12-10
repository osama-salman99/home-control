package work.osmosis.homecontrol.home;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import tools.jackson.core.type.TypeReference;
import work.osmosis.homecontrol.laundry.Presets;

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

    private static String read(String resource) {
        try (InputStream in = ExampleHome.class.getClassLoader().getResourceAsStream(resource)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(resource, e);
        }
    }
}
