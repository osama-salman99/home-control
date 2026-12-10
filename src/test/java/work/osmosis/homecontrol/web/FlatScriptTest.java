package work.osmosis.homecontrol.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import work.osmosis.homecontrol.home.ExampleHome;
import work.osmosis.homecontrol.home.Home;

/** The page's floor plan module is made from the home file, and is not there without a plan. */
class FlatScriptTest {

    @AfterEach
    void example() {
        ExampleHome.useIt();
    }

    @Test
    void thePlanModuleCarriesTheHomesWallsAndAreas() {
        var r = new FlatScript().flat();
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        String js = r.getBody();
        assertThat(js).contains("export const WIDTH = 10.0, DEPTH = 9.0;");
        assertThat(js).contains("export const INNER = {\"x0\":0.3,\"z0\":0.3,\"x1\":9.7,\"z1\":8.7};");
        assertThat(js).contains("\"id\":\"BEDROOM\",\"name\":\"Bedroom\",\"rect\":[5.5,0.3,9.7,6.0]");
        assertThat(js).contains("export const SHARED = [0.3,5.0,5.5,6.0];");
        assertThat(js).contains("export function areaAt(x, z)");
        assertThat(r.getHeaders().getCacheControl()).contains("no-cache");
    }

    @Test
    void withNoPlanThereIsNoModule() {
        Home.use(null);
        assertThat(new FlatScript().flat().getStatusCode().value()).isEqualTo(404);
    }
}
