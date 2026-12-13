package work.osmosis.homecontrol;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import work.osmosis.homecontrol.web.FakeLogin;

/** The real gateway with no address for the Pi: what the live app does until the tunnel is up. */
@SpringBootTest(properties = {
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

    @DynamicPropertySource
    static void login(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", FakeLogin.shared()::url);
    }

    private static final Cookie SIGNED_IN = FakeLogin.owner();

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
