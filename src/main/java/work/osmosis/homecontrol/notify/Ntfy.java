package work.osmosis.homecontrol.notify;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Sends a push to the phone through the fleet's ntfy topic. Same two rules as the fleet's other senders:
 * the body goes as UTF-8 (or ntfy files it away as attachment.txt), and the title is folded to ASCII
 * (a non-ASCII title makes ntfy drop the whole push without a word).
 */
@Component
public class Ntfy {

    private static final Logger log = LoggerFactory.getLogger(Ntfy.class);

    private final String url;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public Ntfy(@Value("${home.alerts.ntfy-url:}") String url) {
        this.url = url;
    }

    /** True when ntfy took it. Never throws: a lost notification must not stop the next one. */
    public boolean send(String title, String message, String click) {
        if (url.isBlank()) {
            return false;
        }
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Title", ascii(title))
                    .header("Tags", "dash")
                    .header("Content-Type", "text/plain; charset=utf-8");
            if (click != null && !click.isBlank()) {
                b.header("Click", click);
            }
            HttpRequest req = b
                    .POST(HttpRequest.BodyPublishers.ofString(message, StandardCharsets.UTF_8))
                    .build();
            int status = http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status / 100 != 2) {
                log.warn("ntfy answered {} for '{}'", status, title);
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("ntfy send failed for '{}': {}", title, e.toString());
            return false;
        }
    }

    static String ascii(String s) {
        String folded = s.replace('–', '-').replace('—', '-').replace('’', '\'').replace("·", "-").replace("…", "...");
        folded = Normalizer.normalize(folded, Normalizer.Form.NFKD).replaceAll("\\p{M}", "");
        return folded.replaceAll("[^\\x20-\\x7E]", "").replaceAll("\\s+", " ").trim();
    }
}
