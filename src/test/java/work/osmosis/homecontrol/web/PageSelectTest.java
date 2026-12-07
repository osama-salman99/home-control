package work.osmosis.homecontrol.web;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The page is a control panel: none of its text can be selected. While the title and the plan's note could be, a
 * finger held on a room's icon (which cannot) made the iPhone select them instead: the title and the whole plan lit
 * up blue with selection handles (v273). Only what is typed into stays selectable.
 */
class PageSelectTest {

    @Test
    void noTextOnThePageCanBeSelected() throws IOException {
        String css;
        try (InputStream in = PageSelectTest.class.getResourceAsStream("/static/app.css")) {
            css = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Matcher body = Pattern.compile("^body \\{(.*?)^\\}", Pattern.MULTILINE | Pattern.DOTALL).matcher(css);
        assertTrue(body.find(), "app.css has no rule for the body");
        String rule = body.group(1);
        assertTrue(rule.contains("-webkit-user-select: none;"), "the body must be -webkit-user-select: none (iPhone)");
        assertTrue(rule.contains("\n    user-select: none;"), "the body must be user-select: none");
        assertTrue(rule.contains("-webkit-touch-callout: none;"), "a held finger must bring up no callout");
        assertTrue(Pattern.compile("input, textarea, select, \\[contenteditable\\] \\{[^}]*user-select: text;").matcher(css).find(),
                "what is typed into must stay selectable");
    }
}
