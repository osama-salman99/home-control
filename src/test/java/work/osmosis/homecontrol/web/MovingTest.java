package work.osmosis.homecontrol.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import work.osmosis.homecontrol.handover.Standby;

/** A change that reaches the copy that has just handed the house over is asked for again, not taken and lost. */
@SpringBootTest(properties = {
        "management.server.port=0",
        "home.gateway=demo",
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.sensor.walks-dir=",
        "home.left-on.file=",
        "home.alerts.file=build/moving-test-air.json"
})
@AutoConfigureMockMvc
@DirtiesContext
class MovingTest {

    @Autowired
    MockMvc mvc;
    @Autowired
    Standby standby;

    @DynamicPropertySource
    static void login(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", FakeLogin.shared()::url);
    }

    static MockHttpServletRequestBuilder levels(int ppm) {
        return post("/api/air/levels").cookie(FakeLogin.owner()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"notifyAt\":" + ppm + "}");
    }

    @Test
    void aSettingChangedWhileTheHouseMovesIsAskedForAgain() throws Exception {
        Path file = Path.of("build/moving-test-air.json");
        mvc.perform(levels(900)).andExpect(status().isOk());
        String kept = Files.readString(file);
        standby.handover("release");
        mvc.perform(levels(1200)).andExpect(status().isServiceUnavailable()).andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.error").value("One moment, the app is updating"));
        assertThat(Files.readString(file)).isEqualTo(kept);
        mvc.perform(get("/api/air/levels").cookie(FakeLogin.owner())).andExpect(status().isOk())
                .andExpect(jsonPath("$.notifyAt").value(900));
        standby.handover("take");
        mvc.perform(levels(1200)).andExpect(status().isOk());
    }
}
