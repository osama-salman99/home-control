package work.osmosis.homecontrol.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import work.osmosis.homecontrol.lights.Scenes;

/**
 * A sheet shows the scenes by mood: a bar for each mood, its scenes under the one that is open. Opening one has to stay
 * smooth on a phone, so nothing in it may be resized on the way: the parts move by transform and opacity alone.
 */
class PageMoodsTest {

    @Test
    void everyMoodTheAppNamesHasABarInTheSameOrder() throws IOException {
        Matcher list = Pattern.compile("var MOODS = \\[(.*?)\\n  \\];", Pattern.DOTALL).matcher(read("app.js"));
        assertTrue(list.find(), "app.js has no list of moods");
        List<String> bars = new ArrayList<>();
        Matcher bar = Pattern.compile("\\['([a-z]+)', '[A-Z][a-z]+', '<svg").matcher(list.group(1));
        while (bar.find()) {
            bars.add(bar.group(1));
        }
        assertEquals(Scenes.MOODS, bars, "a scene of a mood without a bar would be filed under another mood");
    }

    @Test
    void aMoodOpensByTransformAndOpacityAlone() throws IOException {
        Matcher body = Pattern.compile("function turnMood\\(.*?\\n  \\}\\n", Pattern.DOTALL).matcher(read("app.js"));
        assertTrue(body.find(), "app.js opens no mood");
        Set<String> moved = new TreeSet<>();
        Matcher frames = Pattern.compile("\\.animate\\(\\[(.*?)\\]", Pattern.DOTALL).matcher(body.group());
        while (frames.find()) {
            Matcher key = Pattern.compile("[{,] ([a-zA-Z]+): ").matcher(frames.group(1));
            while (key.find()) {
                moved.add(key.group(1));
            }
        }
        assertEquals(Set.of("opacity", "transform"), moved, "anything else is drawn by the page on every frame, and stutters on a phone");
        // The page takes its new layout in one go: nothing eases a size, a place or a gap.
        Matcher rule = Pattern.compile("^\\.(?:moods?|mood-clip|mood-tiles)\\b[^{\\n]*\\{[^}]*\\}", Pattern.MULTILINE).matcher(read("app.css"));
        int rules = 0;
        while (rule.find()) {
            rules++;
            assertFalse(Pattern.compile("transition:[^;]*(height|margin|top|grid|padding)").matcher(rule.group()).find(), rule.group());
        }
        assertTrue(rules >= 5, "app.css no longer styles the moods where this looks");
    }

    @Test
    void whatMovesStandsOnItsOwnLayerFromTheStart() throws IOException {
        // A part put on a layer only when it starts to move flickers on the iPhone.
        String css = read("app.css");
        for (String part : List.of(".mood", ".mood-clip", ".mood-tiles")) {
            Matcher rule = Pattern.compile("^" + Pattern.quote(part) + " \\{[^}]*\\}", Pattern.MULTILINE).matcher(css);
            assertTrue(rule.find() && rule.group().contains("will-change: transform"), part + " has no layer of its own");
        }
    }

    @Test
    void theSheetKeepsRoomForTheLongestMood() throws IOException {
        Matcher rule = Pattern.compile("^\\.moods \\{[^}]*\\}", Pattern.MULTILINE).matcher(read("app.css"));
        assertTrue(rule.find() && rule.group().contains("min-height: calc(var(--moods) *") && rule.group().contains("var(--rows) *"),
                "the sheet would change height with the mood that is open");
    }

    @Test
    void onAPhoneTheSheetKeepsThatRoomAndThePageScrollsNoFurtherThanItsScenes() throws IOException {
        // Kept inside a page that scrolls, the room is scrolled to and shows nothing: all of it while no mood is open.
        String css = read("app.css");
        Matcher phone = Pattern.compile("\\.lights-body::before \\{([^}]*)\\}\\s*\\.moods \\{ min-height: 0; \\}").matcher(css);
        assertTrue(phone.find(), "on a phone the page of moods scrolls into empty room again");
        assertTrue(phone.group(1).contains("var(--moods) *") && phone.group(1).contains("var(--rows) *") && phone.group(1).contains("visibility: hidden"),
                "the sheet would change height with the mood that is open");
        // The sheet's body knows how many moods and rows there are, as the page of moods does.
        String js = read("app.js");
        assertTrue(js.contains("'<div class=\"panel-body lights-body\" style=\"' + moodRoom() + '\">'") && js.contains("'<div class=\"moods\" style=\"' + moodRoom() + '\">'"),
                "the room kept is no longer that of the moods drawn");
    }

    @Test
    void noMoodIsOpenedThatShowsNoScene() throws IOException {
        Matcher start = Pattern.compile("function startMoods\\(panel\\) \\{.*?\\n  \\}\\n", Pattern.DOTALL).matcher(read("app.js"));
        assertTrue(start.find(), "app.js starts no moods");
        assertTrue(start.group().contains("turnMood(root, on ? on.closest('.mood').getAttribute('data-mood') : null, true);"),
                "a room showing no scene opens a mood nobody chose");
    }

    private static String read(String name) throws IOException {
        try (InputStream in = PageMoodsTest.class.getResourceAsStream("/static/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
