package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.PrivilegeLookup;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The name to show for a guest's account id. The lights history keeps the id, which never changes and is never given
 * to anyone else; a sign-in name is free again once its account is removed, so a name kept in the history would one
 * day read as someone else's. The login service is asked for the name of today each time the history is shown (an
 * answer is good for a minute). An account that is gone, or holds nothing here any more, shows as a former guest.
 */
@Component
class GuestNames {

    static final String FORMER = "a former guest";
    /** The login service did not answer, or the guest's sign-in came without an id. */
    static final String UNKNOWN = "a guest";
    static final long FRESH_MILLIS = 60_000;
    static final long RETRY_MILLIS = 10_000;
    static final int MAX_ENTRIES = 200;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Entry(String name, long until) {
    }

    private final URI rights;
    private final LongSupplier clock;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build();
    private final Map<String, Entry> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    @Autowired
    GuestNames(@Value("${osmosis.auth.lookup-url:" + PrivilegeLookup.DEFAULT_URL + "}") String lookupUrl) {
        this(lookupUrl, System::currentTimeMillis);
    }

    GuestNames(String lookupUrl, LongSupplier clock) {
        // The login service answers who an id is on the same door as it answers a cookie, never on a site.
        this.rights = URI.create(lookupUrl).resolve("/internal/rights");
        this.clock = clock;
    }

    /** The name to show for the account {@code id}: its sign-in name of today, or that it is a former guest. */
    String name(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            return UNKNOWN;
        }
        long now = clock.getAsLong();
        synchronized (cache) {
            Entry e = cache.get(id);
            if (e != null && now < e.until()) {
                return e.name();
            }
        }
        String asked = ask(id);
        synchronized (cache) {
            cache.put(id, new Entry(asked == null ? UNKNOWN : asked, now + (asked == null ? RETRY_MILLIS : FRESH_MILLIS)));
        }
        return asked == null ? UNKNOWN : asked;
    }

    /** The login service's word on {@code id}; null when it gave none. */
    private String ask(String id) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(rights + "?id=" + id))
                    .timeout(Duration.ofMillis(1500)).GET().build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return null;
            }
            JsonNode user = JSON.readTree(response.body()).path("user");
            return user.isString() && !user.stringValue().isBlank() ? user.stringValue() : FORMER;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }
}
