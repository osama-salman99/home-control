package work.osmosis.homecontrol.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import eu.osmosis.auth.core.LookupWithClock;
import eu.osmosis.auth.core.PrivilegeLookup;
import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Through the real login wall, with a stand-in for the login service: a guest given the lights sees and switches
 * them and is refused everything else; the owner gets every endpoint as before; someone given nothing here gets
 * nothing at all.
 */
@SpringBootTest(properties = {
        "management.server.port=0",
        // The pretend house and sensor: nothing leaves the machine.
        "home.gateway=demo",
        "home.rate.burst=1000",
        "home.alerts.ntfy-url=",
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.left-on.file=",
        "home.reflex.file=",
        "home.lights.history-file=build/guest-access-test-history.jsonl",
        "home.sensor.feedback-file=build/guest-access-test-feedback.jsonl",
        "home.sensor.test-walks-dir=",
        // The most used scenes in memory only, so each run starts from none.
        "home.scenes.used-file=",
        "home.events.recheck-seconds=1"
})
@AutoConfigureMockMvc
class GuestAccessTest {

    static final FakeLogin LOGIN = new FakeLogin();
    static final LookupWithClock CLOCK = new LookupWithClock();
    @TestBean(name = "osmosisPrivilegeLookup")
    PrivilegeLookup lookup;

    static PrivilegeLookup lookup() {
        return CLOCK.lookup(LOGIN.url());
    }

    static {
        try {
            Files.deleteIfExists(Path.of("build/guest-access-test-history.jsonl"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void login(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", LOGIN::url);
    }

    @AfterAll
    static void stopLogin() {
        LOGIN.close();
    }

    /** Every endpoint the app has, with what a guest given the lights may do there: "lights", or "view"/"edit". */
    static final Map<String, String> NEEDS = new LinkedHashMap<>();

    static {
        for (String lights : List.of("GET /api/csrf", "GET /api/house", "GET /api/scenes", "GET /api/events",
                "GET /flat.js", "POST /api/set", "POST /api/scene", "POST /api/reflex")) {
            NEEDS.put(lights, "lights");
        }
        for (String view : List.of("GET /api/energy", "GET /api/speaker", "GET /api/laundry", "GET /api/reflex", "GET /api/labels",
                "GET /api/occupancy", "GET /api/air/levels", "GET /api/daylight/plan", "GET /api/left-on",
                "GET /api/where-ask", "GET /api/lights/history", "GET /api/planner/lights",
                "GET /api/planner/lights/live", "GET /api/planner/sensors/live", "GET /api/planner/sensors/frames",
                "GET /api/planner/sensors/history", "GET /api/push/key", "GET /api/sensor", "GET /api/sensor/footprints",
                "GET /api/sensor/live", "GET /api/sensor/history", "GET /api/sensor/history/frames",
                "GET /api/sensors/air", "GET /api/sensor/brightest", "GET /api/sensor/placement", "GET /api/sensors", "GET /api/sensors/{number}/air",
                "GET /api/sensors/{number}/history", "GET /api/sensors/{number}/history/frames", "GET /api/sensors/history",
                "GET /api/sensors/history/frames", "GET /api/sensors/footprints", "GET /api/sensors/live", "GET /api/sensors/walk",
                "GET /api/test-walk", "GET /api/backup-wifi")) {
            NEEDS.put(view, "view");
        }
        for (String edit : List.of("POST /api/speaker", "POST /api/laundry/{id}", "POST /api/air/levels",
                "POST /api/daylight/plan", "POST /api/left-on", "POST /api/where-ask", "POST /api/feedback",
                "POST /api/sensor/spot", "POST /api/push/subscription", "POST /api/sensors/walk/start",
                "POST /api/sensors/walk/here", "POST /api/sensors/walk/skip", "POST /api/sensors/walk/back", "POST /api/sensors/walk/stop",
                "POST /api/test-walk/tap", "POST /api/test-walk/back", "POST /api/test-walk/stop", "GET /api/measure/turns", "POST /api/measure/turns",
                "GET /api/backup-wifi/password", "POST /api/backup-wifi/try")) {
            NEEDS.put(edit, "edit");
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    MockMvc mvc;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    /** Every endpoint this app's own controllers serve, as "METHOD /path". */
    private Set<String> endpoints() {
        Set<String> out = new TreeSet<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mappings.getHandlerMethods().entrySet()) {
            if (!e.getValue().getBeanType().getPackageName().startsWith("work.osmosis.homecontrol")) {
                continue;
            }
            for (String path : e.getKey().getPatternValues()) {
                e.getKey().getMethodsCondition().getMethods().forEach(m -> out.add(m.name() + " " + path));
            }
        }
        return out;
    }

    /**
     * The request for an endpoint. A change is sent with a body that cannot be read, so nothing changes: a
     * refusal comes before the body is read, and anyone let through gets a 400.
     */
    private static MockHttpServletRequestBuilder ask(String endpoint, Cookie who) {
        String[] mp = endpoint.replace("{id}", "washer").replace("{number}", "2").split(" ");
        if (mp[0].equals("GET")) {
            return get(mp[1]).cookie(who).accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM);
        }
        return post(mp[1]).cookie(who).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{")
                .accept(MediaType.APPLICATION_JSON);
    }

    private final List<MvcResult> streams = new ArrayList<>();

    private int answer(String endpoint, Cookie who) throws Exception {
        MvcResult r = mvc.perform(ask(endpoint, who)).andReturn();
        if (r.getRequest().isAsyncStarted()) {
            streams.add(r);
        }
        return r.getResponse().getStatus();
    }

    @Test
    void everyEndpointIsInTheTable() {
        assertThat(endpoints()).as("endpoints with no line in this test's table").isEqualTo(new TreeSet<>(NEEDS.keySet()));
    }

    @Test
    void aGuestGetsTheLightsAndIsRefusedEverythingElse() throws Exception {
        LOGIN.give("alice", "home-control:lights");
        Cookie alice = FakeLogin.guest("alice");
        for (Map.Entry<String, String> e : NEEDS.entrySet()) {
            MvcResult r = mvc.perform(ask(e.getKey(), alice)).andReturn();
            if (r.getRequest().isAsyncStarted()) {
                streams.add(r);
            }
            if (e.getValue().equals("lights")) {
                assertThat(r.getResponse().getStatus()).as(e.getKey()).isNotEqualTo(403).isLessThan(500);
            } else {
                assertThat(r.getResponse().getStatus()).as(e.getKey()).isEqualTo(403);
                assertThat(r.getResponse().getContentAsString()).as(e.getKey()).contains("forbidden");
            }
        }
    }

    @Test
    void someoneWhoMaySeeButNotChangeIsRefusedTheSettings() throws Exception {
        LOGIN.give("vera", "home-control:view");
        Cookie vera = FakeLogin.guest("vera");
        for (Map.Entry<String, String> e : NEEDS.entrySet()) {
            boolean lightsChange = e.getKey().startsWith("POST ");
            int s = answer(e.getKey(), vera);
            if (e.getValue().equals("edit") || lightsChange) {
                assertThat(s).as(e.getKey()).isEqualTo(403);
            } else {
                assertThat(s).as(e.getKey()).isNotEqualTo(403).isLessThan(500);
            }
        }
    }

    @Test
    void theOwnerGetsEveryEndpointAsBefore() throws Exception {
        for (String endpoint : NEEDS.keySet()) {
            assertThat(answer(endpoint, FakeLogin.owner())).as(endpoint).isNotEqualTo(403).isNotEqualTo(401).isLessThan(500);
        }
    }

    /** The app holds no key: a cookie made up with the owner's name is the login service's to refuse. */
    @Test
    void aMadeUpOwnerCookieIsSentToTheLogin() throws Exception {
        Cookie forged = new Cookie(SsoCookie.NAME,
                SsoCookie.mint("not-the-key", "owner", System.currentTimeMillis() / 1000 + 3600));
        for (String path : new String[] {"/", "/api/house"}) {
            mvc.perform(get(path).cookie(forged).accept(MediaType.TEXT_HTML, MediaType.ALL))
                    .andExpect(status().is3xxRedirection());
        }
        mvc.perform(post("/api/set").cookie(forged).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"Kitchen\",\"kind\":\"room\",\"on\":false}"))
                .andExpect(status().is3xxRedirection());
    }

    /** The phone keeps this page for when nothing can be reached, so it must come without signing in; it holds no secret. */
    @Test
    void thePageForWhenThereIsNoConnectionNeedsNoSignIn() throws Exception {
        String page = mvc.perform(get("/offline.html")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(page).contains("Local controls").doesNotContainIgnoringCase("password");
        // Its name in the phone's store is made from what it holds: the build must have filled it in.
        String worker = mvc.perform(get("/sw.js")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(worker).containsPattern("'offline-[0-9a-f]{12}'");
    }

    @Test
    void theBackupWifisPasswordIsNeverKeptOnTheWay() throws Exception {
        MvcResult r = mvc.perform(get("/api/backup-wifi/password").cookie(FakeLogin.owner())).andExpect(status().isOk()).andReturn();
        assertThat(r.getResponse().getHeader("Cache-Control")).contains("no-store");
        mvc.perform(get("/api/backup-wifi/password")).andExpect(status().is3xxRedirection());
    }

    @Test
    void someoneGivenNothingHereGetsNothing() throws Exception {
        LOGIN.give("carol", "cart:use");
        Cookie carol = FakeLogin.guest("carol");
        for (String endpoint : NEEDS.keySet()) {
            MvcResult r = mvc.perform(ask(endpoint, carol)).andReturn();
            assertThat(r.getResponse().getStatus()).as(endpoint).isEqualTo(403);
            assertThat(r.getResponse().getContentAsString()).as(endpoint).contains("no access");
        }
        mvc.perform(get("/").cookie(carol)).andExpect(status().isForbidden());
        mvc.perform(get("/flat.js").cookie(carol)).andExpect(status().isForbidden());
    }

    @Test
    void aGuestSwitchesWhetherTheRoomsFollowTheSensorButNotHowLongTheLightsWait() throws Exception {
        LOGIN.give("finn", "home-control:lights");
        Cookie finn = FakeLogin.guest("finn");
        JsonNode before = rule();
        boolean was = before.path("follow").booleanValue();
        int wait = before.path("offAfter").intValue();

        mvc.perform(reflex(finn, "{\"room\":\"All\",\"follow\":" + !was + "}")).andExpect(status().isOk());
        assertThat(rule().path("follow").booleanValue()).as("the living room after the guest's switch").isEqualTo(!was);
        assertThat(rule().path("kitchen").booleanValue()).as("the kitchen after the guest's switch").isEqualTo(!was);

        int other = wait == 120 ? 180 : 120;
        mvc.perform(reflex(finn, "{\"offAfter\":" + other + "}")).andExpect(status().isForbidden());
        mvc.perform(reflex(finn, "{\"room\":\"All\",\"follow\":" + was + ",\"offAfter\":" + other + "}"))
                .andExpect(status().isForbidden());
        assertThat(rule().path("offAfter").intValue()).as("the wait, which stays the owner's").isEqualTo(wait);
        assertThat(rule().path("follow").booleanValue()).as("nothing of a refused request was kept").isEqualTo(!was);

        mvc.perform(reflex(FakeLogin.owner(), "{\"room\":\"All\",\"follow\":" + was + ",\"offAfter\":" + wait + "}"))
                .andExpect(status().isOk());
        assertThat(rule().path("follow").booleanValue()).isEqualTo(was);
    }

    @Test
    void aGuestDoesNotChangeWhichRoomsLightAhead() throws Exception {
        LOGIN.give("finn", "home-control:lights");
        Cookie finn = FakeLogin.guest("finn");
        boolean was = rule().path("ahead").path("Kitchen").booleanValue();

        mvc.perform(reflex(finn, "{\"room\":\"Kitchen\",\"ahead\":" + !was + "}")).andExpect(status().isForbidden());
        assertThat(rule().path("ahead").path("Kitchen").booleanValue()).as("light ahead, which stays the owner's").isEqualTo(was);

        mvc.perform(reflex(FakeLogin.owner(), "{\"room\":\"Kitchen\",\"ahead\":" + !was + "}")).andExpect(status().isOk());
        assertThat(rule().path("ahead").path("Kitchen").booleanValue()).isEqualTo(!was);
        mvc.perform(reflex(FakeLogin.owner(), "{\"room\":\"Kitchen\",\"ahead\":" + was + "}")).andExpect(status().isOk());
    }

    @Test
    void aGuestSwitchesOneRoomsFollowOnItsOwn() throws Exception {
        LOGIN.give("finn", "home-control:lights");
        Cookie finn = FakeLogin.guest("finn");
        JsonNode before = rule();
        boolean living = before.path("follow").booleanValue(), kitchen = before.path("kitchen").booleanValue();

        mvc.perform(reflex(finn, "{\"room\":\"Kitchen\",\"follow\":" + !kitchen + "}")).andExpect(status().isOk());
        assertThat(rule().path("kitchen").booleanValue()).as("the kitchen after the guest's switch").isEqualTo(!kitchen);
        assertThat(rule().path("follow").booleanValue()).as("the living room, untouched").isEqualTo(living);

        mvc.perform(reflex(finn, "{\"room\":\"Kitchen\",\"follow\":" + kitchen + "}")).andExpect(status().isOk());
        assertThat(rule().path("kitchen").booleanValue()).isEqualTo(kitchen);
    }

    private static MockHttpServletRequestBuilder reflex(Cookie who, String body) {
        return post("/api/reflex").cookie(who).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    /** The lights rule as the owner sees it. */
    private JsonNode rule() throws Exception {
        return JSON.readTree(mvc.perform(get("/api/reflex").cookie(FakeLogin.owner())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    @Test
    void aGuestGetsThePageAndIsToldTheyHoldTheLights() throws Exception {
        LOGIN.give("gina", "home-control:lights");
        Cookie gina = FakeLogin.guest("gina");
        mvc.perform(get("/").cookie(gina)).andExpect(status().isOk());
        mvc.perform(get("/flat.js").cookie(gina)).andExpect(status().isOk());
        JsonNode me = JSON.readTree(mvc.perform(get("/osmosis/me").cookie(gina)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(me.path("user").stringValue()).isEqualTo("gina");
        assertThat(me.path("owner").booleanValue()).isFalse();
        assertThat(me.path("privileges").toString()).isEqualTo("[\"home-control:lights\"]");
        JsonNode owner = JSON.readTree(mvc.perform(get("/osmosis/me").cookie(FakeLogin.owner()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(owner.path("owner").booleanValue()).isTrue();
        assertThat(owner.path("privileges").toString()).isEqualTo("[\"*\"]");
    }

    @Test
    void aGuestsChangeIsKeptUnderTheirAccountIdAndShownWithTheirNameOfToday() throws Exception {
        LOGIN.give("hana", "home-control:lights");
        mvc.perform(post("/api/set").cookie(FakeLogin.guest("hana")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"target\":\"Kitchen\",\"kind\":\"room\",\"on\":true,\"brightness\":17}")).andExpect(status().isOk());
        mvc.perform(post("/api/set").cookie(FakeLogin.owner()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"target\":\"Living room\",\"kind\":\"room\",\"on\":true,\"brightness\":23}")).andExpect(status().isOk());

        JsonNode lines = JSON.readTree(mvc.perform(get("/api/lights/history").cookie(FakeLogin.owner()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        JsonNode guests = null, owners = null;
        for (JsonNode line : lines) {
            if ("page".equals(line.path("source").stringValue()) && line.path("brightness").intValue() == 17) {
                guests = line;
            }
            if ("page".equals(line.path("source").stringValue()) && line.path("brightness").intValue() == 23) {
                owners = line;
            }
        }
        assertThat(guests).as("the guest's change in the history").isNotNull();
        assertThat(guests.path("user").stringValue()).as("the guest's line, as the page gets it").isEqualTo("hana");
        assertThat(guests.has("by")).as("the account id stays on the server").isFalse();
        String kept = Files.readString(Path.of("build/guest-access-test-history.jsonl"));
        assertThat(kept).as("what the history file holds").contains("\"by\":\"" + FakeLogin.idOf("hana") + "\"")
                .doesNotContain("hana");
        assertThat(owners).as("the owner's change in the history").isNotNull();
        assertThat(owners.has("user")).as("the owner's line names nobody").isFalse();
    }

    @Test
    void aGuestsStreamEndsOnceTheOwnerTakesTheLightsAway() throws Exception {
        LOGIN.give("ivan", "home-control:lights");
        MvcResult stream = mvc.perform(get("/api/events").cookie(FakeLogin.guest("ivan")))
                .andExpect(request().asyncStarted()).andReturn();
        MvcResult owners = mvc.perform(get("/api/events").cookie(FakeLogin.owner()))
                .andExpect(request().asyncStarted()).andReturn();
        streams.add(owners);
        Thread.sleep(1500);
        assertThat(closed(stream, 10)).as("the guest's stream while they hold the lights").isFalse();

        LOGIN.give("ivan"); // still a guest, just without the lights
        // The login service's answer is kept 15 seconds (skipped here), then the stream is asked about every
        // second; the wait leaves room for a busy build machine.
        CLOCK.forgetAnswers();
        assertThat(closed(stream, 40_000)).as("the guest's stream after the owner took the lights away").isTrue();
        assertThat(closed(owners, 10)).as("the owner's stream").isFalse();
        mvc.perform(get("/api/house").cookie(FakeLogin.guest("ivan"))).andExpect(status().isForbidden());
    }

    private static boolean closed(MvcResult r, long waitMs) {
        try {
            r.getAsyncResult(waitMs);
            return true;
        } catch (IllegalStateException e) {
            return false;
        }
    }
}
