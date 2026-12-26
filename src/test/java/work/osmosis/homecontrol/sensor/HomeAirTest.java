package work.osmosis.homecontrol.sensor;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The whole home's air: the stuffiest room at each moment; its light: the average of the rooms heard. */
class HomeAirTest {

    private static History.Series series(long from, Float... mean) {
        Float[] low = new Float[mean.length], high = new Float[mean.length];
        for (int i = 0; i < mean.length; i++) {
            low[i] = mean[i] == null ? null : mean[i] - 10;
            high[i] = mean[i] == null ? null : mean[i] + 10;
        }
        return new History.Series(from, 100, mean, low, high);
    }

    private static Map<Integer, History.Series> rooms(History.Series one, History.Series three) {
        Map<Integer, History.Series> each = new LinkedHashMap<>();
        each.put(1, one);
        each.put(3, three);
        return each;
    }

    @Test
    void theAirIsTheStuffiestRooms() {
        HomeAir.Series s = HomeAir.merge(History.Air.CO2, rooms(series(0, 900f, 500f, null, null), series(0, 600f, 700f, 650f, null)));
        assertThat(s.mean()).containsExactly(900f, 700f, 650f, null);
        assertThat(s.high()).containsExactly(910f, 710f, 660f, null);
        assertThat(s.sensor()).containsExactly(1, 3, 3, null);
    }

    @Test
    void theLightIsTheAverageOfTheRoomsHeard() {
        HomeAir.Series s = HomeAir.merge(History.Air.LIGHT, rooms(series(0, 100f, null, null), series(0, 300f, 40f, null)));
        assertThat(s.mean()).containsExactly(200f, 40f, null);
        assertThat(s.low()).containsExactly(190f, 30f, null);
        assertThat(s.sensor()).containsOnlyNulls();
    }

    @Test
    void roomsReadEitherSideOfAStepAreLinedUpByTime() {
        HomeAir.Series s = HomeAir.merge(History.Air.CO2, rooms(series(0, 500f, 900f, 500f), series(100, 600f, 600f, 600f)));
        assertThat(s.from()).isEqualTo(100);
        assertThat(s.mean()).containsExactly(900f, 600f, 600f);
    }
}
