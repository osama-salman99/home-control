package work.osmosis.homecontrol;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** The real gateway with no address for the Pi: what the live app does until the tunnel is up. */
@SpringBootTest(properties = {
        "SSO_SIGNING_KEY=test-signing-key",
        "management.server.port=0",
        "home.mqtt.url=",
        // Totals in memory only, so a test run leaves no file behind.
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.left-on.file="
})
@AutoConfigureMockMvc
class NotSetUpTest {

    @Autowired
    MockMvc mvc;

    private static final Cookie SIGNED_IN = new Cookie(SsoCookie.NAME,
            SsoCookie.mint("test-signing-key", "owner", System.currentTimeMillis() / 1000 + 3600));

    @Test
    void saysSoAndSendsNothing() throws Exception {
        mvc.perform(get("/api/house").cookie(SIGNED_IN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.link").value("NOT_SET_UP"))
                .andExpect(jsonPath("$.lights.length()").value(0));
        mvc.perform(post("/api/set").cookie(SIGNED_IN).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"Kitchen\",\"kind\":\"room\",\"on\":false}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("The house is not connected right now"));
    }
}
