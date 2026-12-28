package work.osmosis.homecontrol.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** On a phone two people share, a guest never sees the house the page kept for the owner. */
@SpringBootTest(properties = {"management.server.port=0",
        // The pretend house and sensor: nothing leaves the machine.
        "home.gateway=demo",
        "home.alerts.ntfy-url=",
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.left-on.file=",
        "home.reflex.file=",
        "home.lights.history-file=build/whose-test-history.jsonl",
        "home.sensor.feedback-file=build/whose-test-feedback.jsonl"
})
@AutoConfigureMockMvc
class WhoseTest {

    private static final FakeLogin LOGIN = new FakeLogin();

    @Autowired private MockMvc mvc;

    @DynamicPropertySource
    static void login(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", LOGIN::url);
    }

    @AfterAll
    static void stop() {
        LOGIN.close();
    }

    private Cookie mark(Cookie who) throws Exception {
        return mvc.perform(get("/").cookie(who).accept(MediaType.TEXT_HTML)).andReturn().getResponse()
                .getCookie("home-control-whose");
    }

    @Test
    void thePageComesWithAMarkOfWhoseItIs() throws Exception {
        LOGIN.give("w1", "home-control:lights");
        LOGIN.give("w2", "home-control:lights");
        Cookie owner = mark(FakeLogin.owner()), sam = mark(FakeLogin.guest("w1")), pat = mark(FakeLogin.guest("w2"));
        assertThat(owner).isNotNull();
        assertThat(owner.isHttpOnly()).isFalse();
        assertThat(sam.getValue()).isNotEqualTo(owner.getValue()).isNotEqualTo(pat.getValue()).doesNotContain("w1");
        assertThat(mark(FakeLogin.guest("w1")).getValue()).isEqualTo(sam.getValue());
    }

    @Test
    void someoneSignedOutGetsNoMark() throws Exception {
        assertThat(mvc.perform(get("/").accept(MediaType.TEXT_HTML)).andReturn().getResponse()
                .getCookie("home-control-whose")).isNull();
    }

    @Test
    void whatThePageKeptIsDrawnOnlyForThatPerson() throws Exception {
        String js = Files.readString(Path.of("src/main/resources/static/app.js"));
        assertThat(js).contains("if (me && (!whose || me.whose !== whose)) { snap.forget(); return; }");
        // Somebody else signed in while the page stood open: it starts over as theirs.
        assertThat(js).contains("if (!me || me.user === person) { return; }").contains("samePerson();");
    }
}
