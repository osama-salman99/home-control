package work.osmosis.homecontrol.home;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

/** A part that looks at the home while it is made finds the home file's, however early it stands among the parts. */
class HomeFirstTest {

    /** Looks at the home while it is made, as the sensors' places do. */
    static class Early {
        final String zone = Home.get().zone();
    }

    @AfterEach
    void example() {
        ExampleHome.useIt();
    }

    @Test
    void aPartFoundBeforeTheHomeFileIsStillMadeAfterIt(@TempDir Path dir) throws Exception {
        Home.use(null);
        Path file = dir.resolve("home.json");
        Files.writeString(file, "{\"zone\": \"America/Chicago\"}");
        try (var app = new AnnotationConfigApplicationContext()) {
            app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                    java.util.Map.of("home.file", file.toString(), "home.laundry.presets-file", "")));
            // Found in this order: the part that looks first, the home file after it.
            app.register(Early.class, HomeFile.class, HomeFirst.class);
            app.refresh();
            assertThat(app.getBean(Early.class).zone).isEqualTo("America/Chicago");
        }
    }
}
