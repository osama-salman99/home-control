package work.osmosis.homecontrol.web;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * A sheet on a phone is used with one thumb: its tabs are a bar at its lower edge, the bar stays on the screen's edge
 * while a finger slides the sheet, and a tall sheet can stand half open, its head where the thumb is.
 */
class PageSheetTest {

    /** The phone held upright, as the stylesheet names it everywhere. */
    private static final String PHONE = "@media (max-width: 559.98px), (max-width: 719.98px) and (min-height: 480.02px), (max-width: 719.98px) and (orientation: portrait) {";

    @Test
    void onAPhoneASheetsTabsAreABarAtItsLowerEdge() throws IOException {
        String css = read("app.css");
        Matcher bar = Pattern.compile(Pattern.quote(PHONE) + "\\s*:is\\(#panel, \\.peek\\) > \\.segs \\{([^}]*)\\}").matcher(css);
        assertTrue(bar.find(), "app.css no longer places a phone sheet's tabs");
        assertTrue(bar.group(1).contains("position: absolute") && bar.group(1).contains("bottom: var(--bar-low)"), "the tabs are back over the page, out of the thumb's reach");
        // The page under them ends above the bar, so its last row is never behind it.
        assertTrue(css.contains(":is(#panel, .peek):has(> .segs:not([hidden])) > .panel-body > .seg-page { padding-bottom: var(--bar-room); }"),
                "a page's last row would lie behind the bar");
    }

    @Test
    void theBarStaysOnTheScreensEdgeWhileTheSheetSlides() throws IOException {
        String js = read("app.js");
        Matcher drag = Pattern.compile("function swipeToClose\\(panel\\) \\{.*?\\n  \\}\\n", Pattern.DOTALL).matcher(js);
        assertTrue(drag.find(), "app.js drags no sheet");
        // Held when the drag begins, on every move, and on the way to the height it settles at.
        int held = drag.group().split("tabsStay\\(panel, ", -1).length - 1;
        assertTrue(held >= 3, "a sheet under a finger keeps its full height and slides: its tabs would leave the screen");
        // It goes with the sheet on the sheet's own curve, and is let go without a slide of its own once the sheet stands.
        String css = read("app.css");
        assertTrue(css.contains("#sheet.up #panel > .segs { transition: transform var(--t-panel) var(--ease); }"), "the bar would jump where the sheet slides");
        assertTrue(css.contains("#sheet #panel.dragging > .segs { transition: none; }"), "the bar would lag behind the finger");
        assertFalse(Pattern.compile("#panel > \\.segs[^{]*\\{[^}]*order:").matcher(css).find(), "a bar in the sheet's flow cannot stay while the sheet slides");
    }

    @Test
    void aTallSheetCanStandHalfOpenAndOpensAsItWasLeft() throws IOException {
        String js = read("app.js");
        Matcher sizes = Pattern.compile("function sheetSizes\\(panel\\) \\{.*?\\n  \\}\\n", Pattern.DOTALL).matcher(js);
        assertTrue(sizes.find(), "app.js measures no sheet");
        // Half open is a height of its own under the one a sheet first opens at: a sheet whose first page is tall (a room's)
        // had only its full height, its head out of a thumb's reach.
        assertTrue(sizes.group().contains("if (heights[heights.length - 1] > half + 60) { heights.push(half); }"), "a tall sheet can no longer be pulled down to half");
        assertTrue(js.contains("var stops = s.heights.map(function (h) { return s.room - h; });"), "a sheet let go settles on fewer heights than it has");
        // The height a kind of sheet was left at is kept on the phone, and is the one it opens at.
        assertTrue(js.contains("keepHeight(panel, to, stops.length);") && js.contains("localStorage.setItem(SHEET_AT_KEY, JSON.stringify(sheetAt));"), "the height a sheet was left at is forgotten");
        assertTrue(js.contains("at = s ? opensAt(panel, s) : 0;"), "a sheet no longer opens at the height it was left at");
    }

    private static String read(String name) throws IOException {
        try (InputStream in = PageSheetTest.class.getResourceAsStream("/static/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
