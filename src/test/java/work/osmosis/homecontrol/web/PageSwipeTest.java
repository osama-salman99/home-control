package work.osmosis.homecontrol.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * A finger drawn sideways over an open sheet turns to its next tab. The sheet has to leave sideways moves to the page
 * (the iPhone would scroll with them), whatever is itself dragged has to keep its own drag, and a sheet with a tab for
 * each room has to say how the tab beside the one shown is drawn.
 */
class PageSwipeTest {

    @Test
    void sidewaysTheSheetsContentIsThePagesToMove() throws IOException {
        Matcher rule = Pattern.compile("^([^{}\\n]*) \\{ touch-action: pan-y pinch-zoom; \\}", Pattern.MULTILINE).matcher(read("app.css"));
        assertTrue(rule.find(), "app.css leaves no sideways move to the page");
        List<String> parts = List.of(rule.group(1).split(", "));
        // Each of them scrolls or holds content, and a scrolling part does not take the rule from the one around it.
        for (String part : List.of(".panel-body", ".left-col", ".seg-page", ".pinned")) {
            assertTrue(parts.contains(part), part + " would scroll or wait instead of turning the tab");
        }
    }

    @Test
    void whatIsDraggedByItselfKeepsItsDrag() throws IOException {
        String js = read("app.js");
        Matcher own = Pattern.compile("var NOT_PAGED = '([^']+)';").matcher(js);
        assertTrue(own.find(), "app.js names nothing that keeps its own drag");
        String kept = own.group(1);
        for (String part : List.of(".slider", "[role=\"slider\"]", ".sn-home", ".grab", ".head", ".m-ask", ".walk-view")) {
            assertTrue(kept.contains(part), part + " would turn the tab under a finger that drags it");
        }
        // The charts and the day's strip are sliders by their role, the 3D view stands in .sn-home.
        for (String chart : List.of("class=\"plot\"", "class=\"ebars\"", "class=\"sv-strip\"")) {
            assertTrue(js.contains(chart + " role=\"slider\""), chart + " is read with a finger but is not marked as a slider");
        }
        assertTrue(js.contains("<div class=\"sn-home\"><div class=\"sv-host\">"), "the 3D view no longer stands in .sn-home");
    }

    @Test
    void everySheetWithARoomsRowDrawsTheTabBeside() throws IOException {
        String js = read("app.js");
        assertEquals(2, count(js, "<div class=\"stabs\""), "the sheets with a tab for each room");
        assertEquals(2, count(js, "drawTab: "), "each of them draws the tab beside the one shown");
        assertEquals(2, count(js, " showTab: "), "and goes to it once the finger lets go");
    }

    private static int count(String text, String part) {
        return text.split(Pattern.quote(part), -1).length - 1;
    }

    private static String read(String name) throws IOException {
        try (InputStream in = PageSwipeTest.class.getResourceAsStream("/static/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
