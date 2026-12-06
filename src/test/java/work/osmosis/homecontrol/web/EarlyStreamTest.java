package work.osmosis.homecontrol.web;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The page opens its live stream before app.js has loaded and keeps what arrives, but only the kinds of news it listens
 * for there. A kind missing from that early list is lost when the stream opens, and a thing that reports only when it
 * changes (the washer and dryer) then never shows until it changes (v253).
 */
class EarlyStreamTest {

    private static String read(String file) throws IOException {
        try (InputStream in = EarlyStreamTest.class.getResourceAsStream("/static/" + file)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void theEarlyStreamKeepsEveryKindOfNewsThePageHears() throws IOException {
        String js = read("app.js");
        Matcher block = Pattern.compile("var HEARD = \\{(.*?)\\n  \\};", Pattern.DOTALL).matcher(js);
        assertTrue(block.find(), "app.js has no HEARD table");
        Set<String> heard = new LinkedHashSet<>();
        Matcher name = Pattern.compile("^\\s+(\\w+): function", Pattern.MULTILINE).matcher(block.group(1));
        while (name.find()) {
            heard.add(name.group(1));
        }
        assertTrue(heard.size() > 5, "read too few names from HEARD: " + heard);

        Matcher early = Pattern.compile("\\[([^\\]]*)\\]\\.forEach\\(function \\(t\\) \\{\\s*es\\.addEventListener")
                .matcher(read("index.html"));
        assertTrue(early.find(), "index.html has no early stream list");
        Set<String> kept = new LinkedHashSet<>();
        Matcher quoted = Pattern.compile("'(\\w+)'").matcher(early.group(1));
        while (quoted.find()) {
            kept.add(quoted.group(1));
        }
        Set<String> missing = new LinkedHashSet<>(heard);
        missing.removeAll(kept);
        assertTrue(missing.isEmpty(), "index.html's early stream drops: " + missing);
    }
}
