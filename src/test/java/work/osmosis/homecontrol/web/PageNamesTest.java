package work.osmosis.homecontrol.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * app.js is one long function, so everything it names at its top level shares one set of names, and a name given
 * twice silently takes the later meaning everywhere. The machine sheet named its small down arrow CHEVRON, the name
 * of the arrow beside every card's and sheet's heading, and all of those turned into small down arrows (v266).
 */
class PageNamesTest {

    @Test
    void nothingAtThePagesTopLevelIsNamedTwice() throws IOException {
        String js;
        try (InputStream in = PageNamesTest.class.getResourceAsStream("/static/app.js")) {
            js = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Matcher name = Pattern.compile("^  (?:var|function) ([A-Za-z_$][\\w$]*)", Pattern.MULTILINE).matcher(js);
        Set<String> seen = new LinkedHashSet<>();
        Set<String> twice = new TreeSet<>();
        while (name.find()) {
            if (!seen.add(name.group(1))) {
                twice.add(name.group(1));
            }
        }
        assertTrue(seen.size() > 100, "read too few names from app.js: " + seen.size());
        assertEquals(Set.of(), twice, "named twice at the top level of app.js");
    }
}
