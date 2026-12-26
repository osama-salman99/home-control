package work.osmosis.homecontrol;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import work.osmosis.homecontrol.lights.Change;
import work.osmosis.homecontrol.lights.DemoGateway;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.web.FakeLogin;

@SpringBootTest(properties = {
        "management.server.port=0",
        // The pretend house: nothing leaves the machine.
        "home.gateway=demo",
        "home.rate.burst=1000",
        // Totals in memory only, so a test run leaves no file behind.
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.sensor.rooms-file=",
        "home.sensor.walks-dir=",
        "home.sensor.self-check-file=",
        "home.sensor.reminder-file=",
        "home.left-on.file=",
        // The lights rule off (see the class): following the pretend sensor it switches the kitchen in the
        // background, and the tests that check nothing was sent would fail now and then under load.
        "home.reflex.file=build/api-test-reflex.json",
        "home.sensor.feedback-file=build/api-test-feedback.jsonl"
})
@AutoConfigureMockMvc
class ApiTest {

    static {
        try {
            Files.createDirectories(Path.of("build"));
            Files.writeString(Path.of("build/api-test-reflex.json"), "{\"follow\":false,\"kitchen\":false}");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void login(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", FakeLogin.shared()::url);
    }

    @MockitoSpyBean
    DemoGateway gateway;

    private static final Cookie SIGNED_IN = FakeLogin.owner();

    private static MockHttpServletRequestBuilder set(String body) {
        return post("/api/set").cookie(SIGNED_IN).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static MockHttpServletRequestBuilder speaker(String body) {
        return post("/api/speaker").cookie(SIGNED_IN).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static MockHttpServletRequestBuilder scene(String body) {
        return post("/api/scene").cookie(SIGNED_IN).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    @BeforeEach
    void forget() {
        clearInvocations(gateway);
    }

    @Test
    void theHouseIsBehindTheLogin() throws Exception {
        mvc.perform(get("/api/house"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", startsWith("https://auth.example.test/")));
        mvc.perform(get("/api/events"))
                .andExpect(status().is3xxRedirection());
        mvc.perform(post("/api/set").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"Kitchen\",\"kind\":\"room\",\"on\":false}"))
                .andExpect(status().is3xxRedirection());
        verify(gateway, never()).send(anyString(), any());
    }

    @Test
    void aChangeNeedsTheFormToken() throws Exception {
        mvc.perform(post("/api/set").cookie(SIGNED_IN).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"Kitchen\",\"kind\":\"room\",\"on\":false}"))
                .andExpect(status().isForbidden());
        verify(gateway, never()).send(anyString(), any());
    }

    @Test
    void theSpeakerIsBehindTheLoginToo() throws Exception {
        mvc.perform(get("/api/speaker")).andExpect(status().is3xxRedirection());
        mvc.perform(post("/api/speaker").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"power\":\"off\"}"))
                .andExpect(status().is3xxRedirection());
        verify(gateway, never()).command(anyString());
    }

    @Test
    void switchesTheSpeaker() throws Exception {
        mvc.perform(get("/api/speaker").cookie(SIGNED_IN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.on").value(true))
                .andExpect(jsonPath("$.battery").value(64))
                .andExpect(jsonPath("$.volume").doesNotExist());
        mvc.perform(speaker("{\"power\":\"off\"}")).andExpect(status().isOk());
        verify(gateway).command("{\"power\":\"off\"}");
        mvc.perform(get("/api/speaker").cookie(SIGNED_IN)).andExpect(jsonPath("$.on").value(false));
        mvc.perform(speaker("{\"power\":\"on\"}")).andExpect(status().isOk());
        verify(gateway).command("{\"power\":\"on\"}");
    }

    @Test
    void aSpeakerCommandOutOfRangeIsRefused() throws Exception {
        for (String body : new String[] {"{\"volume\":50}", "{\"to\":\"pi\"}", "{\"power\":\"loud\"}", "{}"}) {
            mvc.perform(speaker(body)).andExpect(status().isBadRequest());
        }
        verify(gateway, never()).command(anyString());
    }

    @Test
    void theSensorIsBehindTheLoginToo() throws Exception {
        mvc.perform(get("/api/sensor")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/api/sensor/live")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/api/sensor/footprints")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/api/sensor/history")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/api/sensor/history/frames").param("at", "0")).andExpect(status().is3xxRedirection());
    }

    @Test
    void theHomeAppMayPlayTheSensorBack() throws Exception {
        // No recording in this test, so the week is all "nothing recorded" and a moment has no frames.
        mvc.perform(get("/api/sensor/history").cookie(SIGNED_IN).header("Origin", "https://home.example.test"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://home.example.test"))
                .andExpect(jsonPath("$.step").value(60000))
                .andExpect(jsonPath("$.minutes").value(org.hamcrest.Matchers.matchesPattern("\\.{10000,}")));
        mvc.perform(get("/api/sensor/history/frames").param("at", "1793042145000").param("seconds", "5").cookie(SIGNED_IN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/sensor/history").cookie(SIGNED_IN).header("Origin", "https://evil.example"))
                .andExpect(status().isForbidden());
    }

    @Test
    void theOwnerMarksWhereTheyReallyAreOnThisPageOnly() throws Exception {
        mvc.perform(post("/api/sensor/spot").cookie(SIGNED_IN).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"x": 2.0, "z": 3.0, "seen": [{"n": 1, "sensorX": -0.5, "sensorY": 3.0, "x": 3.6, "z": 3.8}],
                                 "placement": {"x": 2.5, "z": 0.5, "height": 0.8, "facing": 80}}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.x").value(2.0));
        // The shared site may not mark: another site is not let in, and the marks are not read out.
        mvc.perform(options("/api/sensor/spot").header("Origin", "https://home.example.test")
                        .header("Access-Control-Request-Method", "POST"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
        mvc.perform(get("/api/sensor/spots").param("from", "0").cookie(SIGNED_IN))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/sensor/csrf").cookie(SIGNED_IN))
                .andExpect(status().isNotFound());
        // A mark is a change: no anti-forgery token, no mark; no login, no mark.
        mvc.perform(post("/api/sensor/spot").cookie(SIGNED_IN).contentType(MediaType.APPLICATION_JSON).content("{\"x\": 1, \"z\": 1}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/sensor/spot").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"x\": 1, \"z\": 1}"))
                .andExpect(status().is3xxRedirection());
    }

    @Test
    void theCalibrationWalkGoesStepByStepForTheOwner() throws Exception {
        mvc.perform(get("/api/sensors/walk").cookie(SIGNED_IN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stage").value("NONE"))
                .andExpect(jsonPath("$.dots[0].pose").value("STAND"));
        // A step that makes no sense now is refused with words for the page; a change needs the anti-forgery token.
        mvc.perform(post("/api/sensors/walk/here").cookie(SIGNED_IN).with(csrf()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error").isString());
        mvc.perform(post("/api/sensors/walk/start").cookie(SIGNED_IN)).andExpect(status().isForbidden());
        mvc.perform(post("/api/sensors/walk/start").with(csrf())).andExpect(status().is3xxRedirection());
        mvc.perform(post("/api/sensors/walk/start").cookie(SIGNED_IN).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stage").value("GOING"))
                .andExpect(jsonPath("$.seconds").value(6));
        mvc.perform(post("/api/sensors/walk/here").param("near", "true").cookie(SIGNED_IN).with(csrf()))
                .andExpect(jsonPath("$.stage").value("HOLDING"));
        mvc.perform(post("/api/sensors/walk/back").cookie(SIGNED_IN).with(csrf()))
                .andExpect(jsonPath("$.stage").value("GOING"));
        mvc.perform(post("/api/sensors/walk/skip").cookie(SIGNED_IN).with(csrf()))
                .andExpect(jsonPath("$.at").value(1))
                .andExpect(jsonPath("$.dots[0].stood").value("NOT"));
        mvc.perform(post("/api/sensors/walk/stop").cookie(SIGNED_IN).with(csrf()))
                .andExpect(jsonPath("$.stage").value("NONE"));
    }

    @Test
    void listsTheSensorsByNumberAndLabelsOneWithARoom() throws Exception {
        mvc.perform(get("/api/sensors").cookie(SIGNED_IN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].number").value(1))
                .andExpect(jsonPath("$[0].now.co2").isNumber())
                .andExpect(jsonPath("$[1].now.present").value(true))
                .andExpect(jsonPath("$[1].now.co2").isEmpty())
                .andExpect(jsonPath("$[1].room").isEmpty())
                .andExpect(jsonPath("$[1].seen.people.length()").value(1))
                .andExpect(jsonPath("$[1].seen.people[0].y").isNumber())
                .andExpect(jsonPath("$[2].seen.people.length()").value(1))
                .andExpect(jsonPath("$[2].now.co2").isNumber());
        mvc.perform(get("/api/sensors/1/air").param("range", "1h").cookie(SIGNED_IN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.mean.length()").value(240));
        mvc.perform(get("/api/sensors/1/air").param("range", "2h").cookie(SIGNED_IN)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/sensors/9/air").cookie(SIGNED_IN)).andExpect(status().isNotFound());
        mvc.perform(get("/api/sensors/air").param("what", "light").param("range", "1h").cookie(SIGNED_IN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.mean.length()").value(240));
        mvc.perform(get("/api/sensors/air").param("what", "noise").cookie(SIGNED_IN)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/sensors/1/history").cookie(SIGNED_IN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.minutes").isString());
        mvc.perform(get("/api/sensors/9/history").cookie(SIGNED_IN)).andExpect(status().isNotFound());
        mvc.perform(get("/api/sensors/9/history/frames").param("at", "1").cookie(SIGNED_IN)).andExpect(status().isNotFound());
        mvc.perform(post("/api/sensors/2/room").cookie(SIGNED_IN).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"room\": \"KITCHEN\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[1].room").value("KITCHEN"));
        mvc.perform(post("/api/sensors/2/room").cookie(SIGNED_IN).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"room\": null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[1].room").isEmpty());
        mvc.perform(post("/api/sensors/9/room").cookie(SIGNED_IN).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"room\": \"KITCHEN\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/sensors/2/room").cookie(SIGNED_IN).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"room\": \"GARAGE\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/sensors")).andExpect(status().is3xxRedirection());
    }

    @Test
    void showsTheSensor() throws Exception {
        mvc.perform(get("/api/sensor").cookie(SIGNED_IN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(true))
                .andExpect(jsonPath("$.range.stillGates.length()").value(14))
                .andExpect(jsonPath("$.range.stillDistance").value(1.6))
                .andExpect(jsonPath("$.air.co2").isNumber());
        mvc.perform(get("/api/sensor/footprints").cookie(SIGNED_IN)).andExpect(status().isOk());
    }

    @Test
    void theHomeAppMayReadTheSensorWithTheLogin() throws Exception {
        mvc.perform(get("/api/sensor").cookie(SIGNED_IN).header("Origin", "https://home.example.test"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://home.example.test"))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"));
        // Signed out, the planner gets the login redirect and no reading; the shared-site header on a bare
        // redirect gives it nothing, as the login it is sent to answers no other site.
        mvc.perform(get("/api/sensor").header("Origin", "https://home.example.test"))
                .andExpect(status().is3xxRedirection())
                .andExpect(content().string(""));
    }

    @Test
    void noOtherSiteMayReadTheSensor() throws Exception {
        mvc.perform(get("/api/sensor").cookie(SIGNED_IN).header("Origin", "https://evil.example"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/sensor/footprints").cookie(SIGNED_IN).header("Origin", "https://home.example.test"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
        mvc.perform(get("/api/house").cookie(SIGNED_IN).header("Origin", "https://home.example.test"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    @Test
    void showsTheRoomsAndBulbs() throws Exception {
        mvc.perform(get("/api/house").cookie(SIGNED_IN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.link").value("CONNECTED"))
                .andExpect(jsonPath("$.rooms[*].name", contains("Kitchen", "Living room", "Bedroom")))
                .andExpect(jsonPath("$.lights.length()").value(9));
    }

    @Test
    void switchesARoom() throws Exception {
        mvc.perform(set("{\"target\":\"Living room\",\"kind\":\"room\",\"on\":true,\"brightness\":90,\"warmth\":454}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent", contains("Living room")));
        verify(gateway).send(eq("Living room"), eq(new Change(true, 90, 454, null, Lights.FADE)));
        mvc.perform(get("/api/house").cookie(SIGNED_IN))
                .andExpect(jsonPath("$.lights[?(@.name == 'Living room 2')].brightness", contains(90)));
    }

    @Test
    void aColourSceneSpreadsItsPaletteOverTheRoom() throws Exception {
        mvc.perform(scene("{\"target\":\"Kitchen\",\"kind\":\"room\",\"scene\":\"savanna\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent", contains("Kitchen 1", "Kitchen 2", "Kitchen 3")));
        // In hue order along the row: red on the left, yellow on the right.
        verify(gateway).send(eq("Kitchen 1"), eq(new Change(true, 200, null, "#ff3d3d", Lights.FADE)));
        verify(gateway).send(eq("Kitchen 2"), eq(new Change(true, 200, null, "#ff8f3a", Lights.FADE)));
        verify(gateway).send(eq("Kitchen 3"), eq(new Change(true, 200, null, "#ffd166", Lights.FADE)));
        mvc.perform(get("/api/house").cookie(SIGNED_IN))
                .andExpect(jsonPath("$.showing.Kitchen").value("savanna"));
        // Dimming keeps the scene; a new warmth ends it.
        mvc.perform(set("{\"target\":\"Kitchen\",\"kind\":\"room\",\"brightness\":40}"));
        mvc.perform(get("/api/house").cookie(SIGNED_IN)).andExpect(jsonPath("$.showing.Kitchen").value("savanna"));
        mvc.perform(set("{\"target\":\"Kitchen\",\"kind\":\"room\",\"warmth\":300}"));
        mvc.perform(get("/api/house").cookie(SIGNED_IN)).andExpect(jsonPath("$.showing.Kitchen").doesNotExist());
    }

    @Test
    void aWhiteSceneGoesToEveryRoomWithinWhatItsBulbsCanDo() throws Exception {
        // Rest is 500 mireds: one room's bulbs go that warm, another's stop at 455.
        mvc.perform(scene("{\"target\":\"all\",\"kind\":\"all\",\"scene\":\"rest\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent", contains("Kitchen", "Living room", "Bedroom")));
        verify(gateway).send(eq("Kitchen"), eq(new Change(true, 50, 500, null, Lights.FADE)));
        verify(gateway).send(eq("Living room"), eq(new Change(true, 50, 455, null, Lights.FADE)));
        verify(gateway).send(eq("Bedroom"), eq(new Change(true, 50, 455, null, Lights.FADE)));
        mvc.perform(get("/api/house").cookie(SIGNED_IN))
                .andExpect(jsonPath("$.showing.Kitchen").value("rest"))
                .andExpect(jsonPath("$.showing['Living room']").value("rest"));
        mvc.perform(get("/api/scenes").cookie(SIGNED_IN))
                .andExpect(jsonPath("$[?(@.id == 'savanna')].name", contains("Savanna sunset")));
    }

    @Test
    void anUnknownSceneIsRefused() throws Exception {
        mvc.perform(scene("{\"target\":\"Kitchen\",\"kind\":\"room\",\"scene\":\"disco\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("There is no scene called that"));
        mvc.perform(scene("{\"target\":\"bridge/request/restart\",\"kind\":\"light\",\"scene\":\"bright\"}"))
                .andExpect(status().isBadRequest());
        verify(gateway, never()).send(anyString(), any());
    }

    @Test
    void allOffGoesToEachRoomOnce() throws Exception {
        mvc.perform(set("{\"target\":\"all\",\"kind\":\"all\",\"on\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent", contains("Kitchen", "Living room", "Bedroom")));
    }

    @Test
    void onlyLightsTheHouseKnowsAreSentTo() throws Exception {
        // A made-up name could otherwise reach Zigbee2MQTT's own topics, such as bridge/request/....
        mvc.perform(set("{\"target\":\"bridge/request/permit_join\",\"kind\":\"light\",\"on\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("There is no light called that"));
        mvc.perform(set("{\"target\":\"Kitchen 1\",\"kind\":\"room\",\"on\":true}"))
                .andExpect(status().isBadRequest());
        mvc.perform(set("{\"target\":\"Kitchen\",\"kind\":\"group\",\"on\":true}"))
                .andExpect(status().isBadRequest());
        verify(gateway, never()).send(anyString(), any());
    }

    @Test
    void valuesOutOfRangeAreRefused() throws Exception {
        for (String body : new String[] {
                "{\"target\":\"Kitchen\",\"kind\":\"room\",\"brightness\":0}",
                "{\"target\":\"Kitchen\",\"kind\":\"room\",\"brightness\":255}",
                "{\"target\":\"Kitchen\",\"kind\":\"room\",\"warmth\":50}",
                "{\"target\":\"Kitchen\",\"kind\":\"room\",\"colour\":\"red\"}",
                "{\"target\":\"Kitchen\",\"kind\":\"room\",\"colour\":\"#ff0000\\\"}\"}",
                "{\"target\":\"Kitchen\",\"kind\":\"room\",\"on\":true,\"transition\":3600}",
                "{\"target\":\"Kitchen\",\"kind\":\"room\"}"}) {
            mvc.perform(set(body)).andExpect(status().isBadRequest());
        }
        verify(gateway, never()).send(anyString(), any());
    }

    @Test
    void theSharedSiteMayReadWhichBulbsAreOn() throws Exception {
        mvc.perform(get("/api/planner/lights").cookie(SIGNED_IN).header("Origin", "https://home.example.test"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://home.example.test"))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$.lights.length()").value(9))
                .andExpect(jsonPath("$.lights[?(@.name == 'Kitchen 1')].room", contains("Kitchen")))
                .andExpect(jsonPath("$.lights[?(@.name == 'Living room 3')].room", contains("Living room")))
                .andExpect(jsonPath("$.lights[0].keys()", org.hamcrest.Matchers.containsInAnyOrder(
                        "room", "name", "on", "brightness", "shade", "online")))
                .andExpect(jsonPath("$.lights[0].warmth").doesNotExist())
                .andExpect(jsonPath("$.lights[0].mode").doesNotExist());
        // The browser's preflight carries no cookie and must not be sent to the login.
        mvc.perform(options("/api/planner/lights/live").header("Origin", "https://home.example.test")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://home.example.test"));
    }

    @Test
    void noOtherSiteMayReadTheBulbs() throws Exception {
        mvc.perform(get("/api/planner/lights").cookie(SIGNED_IN).header("Origin", "https://evil.example"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/planner/lights/live").cookie(SIGNED_IN).header("Origin", "https://evil.example"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/planner/lights"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", startsWith("https://auth.example.test/")));
        mvc.perform(get("/api/planner/lights/live").header("Origin", "https://home.example.test"))
                .andExpect(status().is3xxRedirection())
                .andExpect(content().string(""));
    }

    @Test
    void theBulbStreamSendsTheBulbsThenEachChange() throws Exception {
        var result = mvc.perform(get("/api/planner/lights/live").cookie(SIGNED_IN).header("Origin", "https://home.example.test"))
                .andExpect(request().asyncStarted())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://home.example.test"))
                .andReturn();
        String first = result.getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(first).contains("event:lights").contains("\"Kitchen 1\"")
                .doesNotContain("warmth");
        mvc.perform(set("{\"target\":\"Kitchen\",\"kind\":\"room\",\"on\":true,\"brightness\":77}")).andExpect(status().isOk());
        long until = System.currentTimeMillis() + 3000;
        while (!result.getResponse().getContentAsString().contains("\"brightness\":77")
                && System.currentTimeMillis() < until) {
            Thread.sleep(20);
        }
        String all = result.getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(all.split("event:lights", -1)).hasSizeGreaterThan(2);
        org.assertj.core.api.Assertions.assertThat(all).contains("\"brightness\":77");
    }

    @Test
    void theLiveStreamStartsWithTheHouse() throws Exception {
        mvc.perform(get("/api/events").cookie(SIGNED_IN))
                .andExpect(request().asyncStarted());
    }
}
