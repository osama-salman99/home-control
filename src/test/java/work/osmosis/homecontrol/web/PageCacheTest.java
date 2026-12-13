package work.osmosis.homecontrol.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The page may be kept in the browser's back/forward cache (private, no-cache: still checked with the server,
 * and kept by the phone only), and the sign-in's redirect is never kept, so coming back to the app shows the page where it was left. Its stylesheets, script and the API keep no-store.
 */
@SpringBootTest(properties = {"management.server.port=0",
        // The pretend house and sensor: nothing leaves the machine.
        "home.gateway=demo",
        "home.alerts.ntfy-url=",
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.left-on.file=",
        "home.reflex.file=",
        "home.lights.history-file=build/page-cache-test-history.jsonl",
        "home.sensor.feedback-file=build/page-cache-test-feedback.jsonl"
})
@AutoConfigureMockMvc
class PageCacheTest {

    @Autowired private MockMvc mvc;

    @DynamicPropertySource
    static void login(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", FakeLogin.shared()::url);
    }

    @Test
    void thePageMayBeRestoredButItsFilesAndTheApiAreNeverStored() throws Exception {
        Cookie owner = FakeLogin.owner();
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
