package work.osmosis.homecontrol;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/** The page loads its font from here, never from Google, and the font file may be kept for a year. */
@SpringBootTest(properties = {
        "SSO_SIGNING_KEY=test-signing-key",
        "management.server.port=0",
        "home.gateway=demo",
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.left-on.file="
})
@AutoConfigureMockMvc
class FontsTest {

    private static final Cookie SIGNED_IN = new Cookie(SsoCookie.NAME,
            SsoCookie.mint("test-signing-key", "owner", System.currentTimeMillis() / 1000 + 3600));

    @Autowired
    MockMvc mvc;

    @Test
    void thePageAsksNoOneElseForItsFont() throws Exception {
        mvc.perform(get("/index.html").cookie(SIGNED_IN)).andExpect(status().isOk())
                .andExpect(content().string(not(containsString("fonts.googleapis.com"))))
                .andExpect(content().string(containsString("/fonts/manrope-v23-latin.woff2")));
    }

    @Test
    void theFontIsKeptForAYear() throws Exception {
        mvc.perform(get("/fonts/manrope-v23-latin.woff2").cookie(SIGNED_IN))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("immutable")));
    }
}
