package work.osmosis.homecontrol.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import eu.osmosis.auth.core.LookupWithClock;
import eu.osmosis.auth.core.PrivilegeLookup;
import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * A live stream must not outlive the sign-in that opened it. Through the real login wall, with a stand-in for the
 * login service: each stream is opened with the owner's cookie, the login service then refuses that one cookie (it
 * was signed out, or cut off with "sign out other devices"), and the stream ends. The wall remembers an answer for
 * 15 seconds, so the end comes within that plus one recheck; a second sign-in of the owner keeps its stream.
 */
@SpringBootTest(properties = {
        "management.server.port=0",
        // The pretend house and sensor: nothing leaves the machine.
        "home.gateway=demo",
        "home.rate.burst=1000",
        "home.alerts.ntfy-url=",
        // Nothing kept on disk.
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.left-on.file=",
        "home.reflex.file=",
        "home.scenes.used-file=",
        "home.lights.history-file=build/signed-out-streams-test-history.jsonl",
        "home.sensor.feedback-file=build/signed-out-streams-test-feedback.jsonl",
        // Asked about again every second; the wall's own 15 seconds are skipped by moving its clock on.
        "home.events.recheck-seconds=1"
})
@AutoConfigureMockMvc
class SignedOutStreamsTest {

    static final FakeLogin LOGIN = new FakeLogin();
    static final LookupWithClock CLOCK = new LookupWithClock();
    @TestBean(name = "osmosisPrivilegeLookup")
    PrivilegeLookup lookup;

    static PrivilegeLookup lookup() {
        return CLOCK.lookup(LOGIN.url());
    }
    /** One recheck, and room for a slow build machine. */
    private static final long RECHECK_TIME_MS = 25_000;
    private static long nextExpiry = Instant.now().getEpochSecond() + 3600;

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

    /** One more sign-in of the owner: each has its own cookie, as each device has. */
    private static synchronized Cookie ownerSignIn() {
        return new Cookie(SsoCookie.NAME, SsoCookie.mint(FakeLogin.KEY, FakeLogin.OWNER, nextExpiry++));
    }

    private MvcResult open(String path, Cookie cookie) throws Exception {
        return mvc.perform(get(path).cookie(cookie)).andExpect(request().asyncStarted()).andReturn();
    }

    private static boolean ended(MvcResult stream, long waitMs) {
        try {
            stream.getAsyncResult(waitMs);
            return true;
        } catch (IllegalStateException stillOpen) {
            return false;
        }
    }

    @Test
    void everyLiveStreamEndsOnceItsSignInIsSignedOut() throws Exception {
        List<String> paths = List.of("/api/sensor/live", "/api/planner/lights/live", "/api/planner/sensors/live", "/api/events");
        Cookie lost = ownerSignIn();
        Cookie kept = ownerSignIn();
        List<MvcResult> streams = new ArrayList<>();
        List<MvcResult> others = new ArrayList<>();
        for (String path : paths) {
            streams.add(open(path, lost));
            others.add(open(path, kept));
        }

        LOGIN.signOut(lost);
        CLOCK.forgetAnswers();

        long until = System.currentTimeMillis() + RECHECK_TIME_MS;
        SoftAssertions all = new SoftAssertions();
        for (int i = 0; i < paths.size(); i++) {
            long left = Math.max(10, until - System.currentTimeMillis());
            all.assertThat(ended(streams.get(i), left))
                    .as("%s of the signed-out sign-in has ended within the recheck time", paths.get(i)).isTrue();
        }
        for (int i = 0; i < paths.size(); i++) {
            all.assertThat(ended(others.get(i), 10)).as("%s of the owner's other sign-in has ended", paths.get(i)).isFalse();
        }
        all.assertAll();
    }
}
