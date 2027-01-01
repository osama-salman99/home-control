package work.osmosis.homecontrol.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Nothing flashes as it moves. For as long as a transform or a fade runs, the browser gives the part a drawing of its own, and
 * whatever lies over it another; on a tablet a drawing made anew is missing for a frame or two. So a part either has its own
 * drawing for good (will-change), or moves by one of the numbers registered at the top of the style sheet, which only paint.
 */
class PageLayersTest {

    /** What may move by transform or opacity: it has a drawing of its own from the moment it is there. */
    private static final List<String> OWN = List.of(".alloff", "#scrim", "#panel", ".segs", ".seg-page", ".m-ask", ".m-ask-card", ".hm-dim", ".hm-ring", ".hm-w");

    /** Endless ones, which would have the page paint for hours: the glow behind it, a step under way, the drum, the faint cards. */
    private static final Set<String> ENDLESS = Set.of("drift", "stepnow", "tumble", "ghost");

    private static final Pattern RULE = Pattern.compile("([^{};]+)\\{([^{}]*)\\}");
    private static final Pattern MOVES = Pattern.compile("(?:^|[\\s;:,])transition\\s*:[^;]*\\b(?:transform|opacity|filter|scale|translate|rotate)\\b");

    private final String css = read().replaceAll("(?s)/\\*.*?\\*/", "");

    @Test
    void onlyWhatHasItsOwnDrawingMovesByTransformOrOpacity() {
        Set<String> wrong = new TreeSet<>();
        for (Matcher m = RULE.matcher(css); m.find();) {
            if (MOVES.matcher(m.group(2)).find()) {
                for (String selector : m.group(1).trim().split(",\\s*(?![^(]*\\))")) {
                    if (OWN.stream().noneMatch(own -> selector.matches("(?s).*" + Pattern.quote(own) + "(?![-\\w])[^\\s]*"))) {
                        wrong.add(selector.trim());
                    }
                }
            }
        }
        assertEquals(Set.of(), wrong, "move these by --show, --press, --slide-x, --slide-y, --turn or --grow");
    }

    @Test
    void whatMovesByTransformOrOpacityHasItsOwnDrawingForGood() {
        for (String own : OWN) {
            boolean kept = false;
            for (Matcher m = RULE.matcher(css); m.find();) {
                kept |= m.group(2).contains("will-change:") && m.group(1).matches("(?s).*" + Pattern.quote(own) + "(?![-\\w]).*");
            }
            assertTrue(kept, own + " needs a will-change");
        }
    }

    @Test
    void anAnimationMovesByANumberUnlessItIsEndless() {
        Set<String> wrong = new TreeSet<>();
        for (Matcher m = Pattern.compile("@keyframes\\s+([-\\w]+)\\s*\\{((?:[^{}]*\\{[^{}]*\\})*)").matcher(css); m.find();) {
            if (!ENDLESS.contains(m.group(1)) && m.group(2).matches("(?s).*[\\s{;](transform|opacity|filter|scale|translate|rotate)\\s*:.*")) {
                wrong.add(m.group(1));
            }
        }
        assertEquals(Set.of(), wrong);
    }

    @Test
    void theNumbersAreRegisteredElseTheyWouldJump() {
        for (String number : List.of("--press", "--show", "--grow", "--turn", "--slide-x", "--slide-y")) {
            assertTrue(Pattern.compile("@property " + number + " \\{ syntax: '[^']+'; inherits: false; initial-value: [^;]+; \\}").matcher(css).find(), number);
        }
    }

    private static String read() {
        try (var in = PageLayersTest.class.getResourceAsStream("/static/app.css")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
