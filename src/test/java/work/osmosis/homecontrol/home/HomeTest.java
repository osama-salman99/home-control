package work.osmosis.homecontrol.home;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.laundry.Presets;
import work.osmosis.homecontrol.placement.Placement;

/** Nothing about a home is in the code: it all comes from the home file, and with none the app knows no home. */
class HomeTest {

    @AfterEach
    void example() {
        ExampleHome.useIt();
    }

    @Test
    void withNoHomeFileThereIsNoPlanNoLocationAndTheServersZone() {
        Home.use(null);
        assertThat(Home.get().plan()).isNull();
        assertThat(Home.get().location()).isNull();
        assertThat(Home.zoneId()).isEqualTo(ZoneId.systemDefault());
        assertThat(Placement.first()).isEqualTo(Placement.FIRST);
    }

    @Test
    void theHomeFileIsReadAtStartUp(@TempDir Path dir) throws Exception {
        Home.use(null);
        Path file = dir.resolve("home.json");
        Files.writeString(file, """
                {"zone": "America/Chicago", "location": {"latitude": 41.9, "longitude": -87.6},
                 "sensor": {"x": 1, "z": 2, "height": 2.2, "facing": 30},
                 "otherSensors": {"2": {"x": 5, "z": 0.3, "height": 2.4, "facing": 140}}}
                """);
        new HomeFile(file.toString(), "");
        assertThat(Home.zoneId()).isEqualTo(ZoneId.of("America/Chicago"));
        assertThat(Home.get().location().latitude()).isEqualTo(41.9);
        assertThat(Placement.first()).isEqualTo(new Placement(1, 2, 2.2, 30));
        assertThat(Home.get().otherSensors()).containsExactly(java.util.Map.entry(2, new Placement(5, 0.3, 2.4, 140)));
        assertThat(Home.get().plan()).isNull();
    }

    @Test
    void whereASensorHangsIsReadWholeOrNotAtAll() {
        Home h = HomeFile.parse("""
                {"sensorSpots": {"1": {"x": 1, "z": 2, "height": 2.2}, "2": {"x": 5, "z": 0.3}, "3": null}}""");
        assertThat(h.spot(1)).isEqualTo(new Home.Spot(1.0, 2.0, 2.2));
        assertThat(h.spot(2)).as("no height").isNull();
        assertThat(h.spot(3)).isNull();
        assertThat(ExampleHome.HOME.spot(1)).as("a file without them").isNull();
    }

    @Test
    void aBrokenOrMissingFileChangesNothing(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("home.json");
        Files.writeString(file, "{\"zone\": \"Not/AZone\"}");
        new HomeFile(file.toString(), dir.resolve("none.json").toString());
        assertThat(Home.get()).isEqualTo(ExampleHome.HOME);
        assertThat(Presets.of("washer")).isNotEmpty();
    }

    @Test
    void thePresetsFileGivesEachMachineItsShortcuts(@TempDir Path dir) throws Exception {
        Path presets = dir.resolve("presets.json");
        Files.writeString(presets, """
                {"washer": [{"id": "linen", "name": "Linen", "icon": "bed", "code": "1B",
                             "uses": [{"key": "temperature", "value": "60"}], "load": "6 kg",
                             "detergent": "60 ml", "softener": "None"}]}
                """);
        new HomeFile("", presets.toString());
        assertThat(Presets.of("washer")).extracting(Presets.Preset::name).containsExactly("Linen");
        assertThat(Presets.of("washer").get(0).program()).isNotNull();
        assertThat(Presets.of("dryer")).isEmpty();
    }
}
