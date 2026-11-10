package work.osmosis.homecontrol.web;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** A guest who sends too many changes is slowed down on their own: another guest is not. */
@SpringBootTest(properties = {
        "SSO_SIGNING_KEY=" + FakeLogin.KEY,
        "management.server.port=0",
        "home.gateway=demo",
        "home.rate.burst=3",
        "home.rate.per-second=0.01",
        "home.alerts.ntfy-url=",
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.left-on.file=",
        "home.reflex.file=",
        "home.lights.history-file=",
        "home.sensor.feedback-file=build/guest-rate-test-feedback.jsonl"
})
@AutoConfigureMockMvc
class GuestRateTest {

    static final FakeLogin LOGIN = new FakeLogin();

    @DynamicPropertySource
    static void login(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", LOGIN::url);
    }

    @AfterAll
    static void stopLogin() {
        LOGIN.close();
    }

    @Autowired
    MockMvc mvc;

    private static MockHttpServletRequestBuilder set(Cookie who) {
        return post("/api/set").cookie(who).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"target\":\"Kitchen\",\"kind\":\"room\",\"on\":true}");
    }

    @Test
    void oneGuestsRunawayDoesNotStopAnother() throws Exception {
        LOGIN.give("alice", "home-control:lights");
        LOGIN.give("bob", "home-control:lights");
        Cookie alice = FakeLogin.guest("alice");
        for (int i = 0; i < 3; i++) {
            mvc.perform(set(alice)).andExpect(status().isOk());
        }
        mvc.perform(set(alice)).andExpect(status().isTooManyRequests());
        Cookie bob = FakeLogin.guest("bob");
        for (int i = 0; i < 3; i++) {
            mvc.perform(set(bob)).andExpect(status().isOk());
        }
        mvc.perform(set(bob)).andExpect(status().isTooManyRequests());
    }
}
