package work.osmosis.homecontrol.lights;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ScenesTest {

    @Test
    void everySceneHasAMoodAndEveryMoodFillsWholeRowsOfTwo() {
        assertThat(Scenes.ALL).allSatisfy(s -> assertThat(Scenes.MOODS).contains(s.mood()));
        assertThat(Scenes.MOODS).allSatisfy(m -> assertThat(Scenes.ALL.stream().filter(s -> s.mood().equals(m)).count())
                .as(m).isBetween(4L, 6L));
    }

    @Test
    void aRoomsBulbsGoInTheOrderTheyHang() {
        Room kitchen = new Room("Kitchen", List.of("Kitchen 3", "Kitchen 10", "Kitchen 1", "Kitchen 2"));
        assertThat(kitchen.lights()).containsExactly("Kitchen 1", "Kitchen 2", "Kitchen 3", "Kitchen 10");
    }

    @Test
    void aPaletteRunsAroundTheWheelWithoutJumpingBack() {
        // Reds and yellows: red first, yellow last, even though red sits either side of 0 degrees.
        assertThat(Scenes.byHue(List.of("#ffd23a", "#ff2b2b", "#ff3d5a", "#ff7a1a")))
                .containsExactly("#ff3d5a", "#ff2b2b", "#ff7a1a", "#ffd23a");
    }

    @Test
    void fiveInARowShowTheGradientAndThreeShowBothEndsAndTheMiddle() {
        Scenes.Scene s = Scenes.find("chinatown");
        List<String> c = s.colours();
        assertThat(IntStream.range(0, 5).mapToObj(i -> s.colourFor(i, 5))).containsExactlyElementsOf(c);
        assertThat(IntStream.range(0, 3).mapToObj(i -> s.colourFor(i, 3))).containsExactly(c.get(0), c.get(2), c.get(4));
        assertThat(s.colourFor(0, 1)).isEqualTo(c.get(2));
        assertThat(s.colourFor(6, 7)).isEqualTo(c.get(1));
        assertThat(Scenes.find("relax").colourFor(0, 3)).isNull();
    }
}
