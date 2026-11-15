package work.osmosis.homecontrol.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The page may be kept in the browser's back/forward cache (private, no-cache: still checked with the server,
 * and kept by the phone only), and the sign-in's redirect is never kept, so coming back to the app shows the page where it was left. Its stylesheets, script and the API keep no-store.
 */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + PageCacheTest.KEY,
        "management.server.port=0",
        // The pretend house and sensor: nothing leaves the machine.
        "home.gateway=demo",
        "home.alerts.ntfy-url=",
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.left-on.file=",
        "home.reflex.file=",
        "home.lights.history-file=build/page-cache-test-history.jsonl",
        "home.sensor.feedback-file=build/page-cache-test-feedback.jsonl",
        // The owner needs no lookup, so the login service is never reached.
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me"
})
@AutoConfigureMockMvc
class PageCacheTest {

    static final String KEY = "cache-test-key";

    @Autowired private MockMvc mvc;

    @Test
    void thePageMayBeRestoredButItsFilesAndTheApiAreNeverStored() throws Exception {
        Cookie owner = new Cookie(SsoCookie.NAME, SsoCookie.mint(KEY, "owner", System.currentTimeMillis() / 1000 + 3600));
        for (String page : new String[] {"/", "/index.html"}) {
            mvc.perform(get(page).cookie(owner).accept(MediaType.TEXT_HTML, MediaType.ALL))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "private, no-cache"));
        }
        for (String kept : new String[] {"/app.css", "/brand.css", "/app.js", "/api/house"}) {
            mvc.perform(get(kept).cookie(owner).accept(MediaType.ALL))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")));
        }
    }

    /** The sign-in's redirect is for a signed-out visitor: never kept by anyone, or a phone could open it again. */
    @Test
    void theSignInRedirectIsNeverStored() throws Exception {
        for (String page : new String[] {"/", "/index.html"}) {
            mvc.perform(get(page).accept(MediaType.TEXT_HTML, MediaType.ALL))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")));
        }
    }
}
