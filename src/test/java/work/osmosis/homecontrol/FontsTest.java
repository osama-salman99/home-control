package work.osmosis.homecontrol;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import work.osmosis.homecontrol.web.FakeLogin;

/** The page loads its font from here, never from Google, and the font file may be kept for a year. */
@SpringBootTest(properties = {
        "management.server.port=0",
        "home.gateway=demo",
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.left-on.file="
})
@AutoConfigureMockMvc
class FontsTest {

    private static final Cookie SIGNED_IN = FakeLogin.owner();

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void login(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", FakeLogin.shared()::url);
    }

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
