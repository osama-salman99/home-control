package work.osmosis.homecontrol.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * What a guest's page hears on the live stream, with who is asking decided by the test through {@link Access}: the
 * lights and nothing else, only when they change, and not for long once the owner takes the lights away.
 */
@SpringBootTest(properties = {
        "management.server.port=0",
        // The pretend house and sensor: nothing leaves the machine.
        "home.gateway=demo",
        "home.rate.burst=1000",
        // Nothing kept on disk.
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.left-on.file=",
        "home.reflex.file=",
        "home.scenes.used-file=",
        "home.sensor.feedback-file=build/guest-events-test-feedback.jsonl",
        // Asked about again every second, so a test needn't wait long.
        "home.events.recheck-seconds=1"
})
@AutoConfigureMockMvc
class GuestEventsTest {

    /** The owner of the privileges each stream was opened with, which a test may take away while it is open. */
    static final class Person implements Access.Holder {
        volatile Set<String> held;

        Person(Set<String> held) {
            this.held = held;
        }

        @Override
        public boolean stillHas(String privilege) {
            return held.contains(privilege);
        }
    }

    /** Whoever asks next holds {@link #held}; each stream keeps its own {@link Person}. */
    static final class FakeAccess implements Access {
        volatile Set<String> held = Set.of();
        final List<Person> people = new CopyOnWriteArrayList<>();

        @Override
        public boolean has(String privilege) {
            return held.contains(privilege);
        }

        @Override
        public Holder holder() {
            Person p = new Person(held);
            people.add(p);
            return p;
        }

        @Override
        public String guest() {
            return held.contains(Access.VIEW) ? null : "guest";
        }
    }

    @TestConfiguration
    static class Asking {
        @Bean
        @Primary
        FakeAccess fakeAccess() {
            return new FakeAccess();
        }
    }

    private static final Set<String> GUEST = Set.of(Access.LIGHTS);
    private static final Set<String> OWNER = Set.of(Access.LIGHTS, Access.VIEW, Access.EDIT);
    /** Everything else the whole-house stream carries, none of which a guest may hear. */
    private static final List<String> PRIVATE = List.of("speaker", "laundry", "sensor", "reflex", "where", "air", "lefton", "brightest", "daylight");
    /** The owner's cookie gets every request past the login wall; the pretend seam above decides what each stream holds. */
    private static final Cookie SIGNED_IN = FakeLogin.owner();
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void login(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", FakeLogin.shared()::url);
    }

    @Autowired
    FakeAccess access;

    private final List<MvcResult> opened = new ArrayList<>();

    private MvcResult open(Set<String> held) throws Exception {
        access.held = held;
        MvcResult r = mvc.perform(get("/api/events").cookie(SIGNED_IN)).andExpect(request().asyncStarted()).andReturn();
        opened.add(r);
        return r;
    }

    /** Who opened the newest stream, as the stream keeps them to ask about again. */
    private Person lastPerson() {
        assertThat(access.people).as("people whose open stream is asked about again").isNotEmpty();
        return access.people.getLast();
    }

    @AfterEach
    void closeEverything() {
        access.people.forEach(p -> p.held = Set.of());
        for (MvcResult r : opened) {
            try {
                r.getAsyncResult(3000);
            } catch (IllegalStateException e) {
                // Left open: the test that opened it has already failed.
            }
        }
        access.held = Set.of();
    }

    /** The stream's events so far, as name and data, in order; comments (the heartbeat) are left out. */
    private static List<String[]> events(MvcResult r) throws Exception {
        List<String[]> out = new ArrayList<>();
        for (String chunk : r.getResponse().getContentAsString().split("\n\n")) {
            String name = null;
            StringBuilder data = new StringBuilder();
            for (String line : chunk.split("\n")) {
                if (line.startsWith("event:")) {
                    name = line.substring(6);
                } else if (line.startsWith("data:")) {
                    data.append(line.substring(5));
                }
            }
            if (name != null) {
                out.add(new String[] {name, data.toString()});
            }
        }
        return out;
    }

    private static void waitFor(BooleanSupplier ok, String what) throws Exception {
        long until = System.currentTimeMillis() + 5000;
        while (!ok.getAsBoolean()) {
            if (System.currentTimeMillis() > until) {
                throw new AssertionError("Gave up waiting for " + what);
            }
            Thread.sleep(20);
        }
    }

    private static String body(MvcResult r) {
        try {
            return r.getResponse().getContentAsString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean closed(MvcResult r, long waitMs) {
        try {
            r.getAsyncResult(waitMs);
            return true;
        } catch (IllegalStateException e) {
            return false;
        }
    }

    @Test
    void aGuestHearsOfTheLightsAndNothingElse() throws Exception {
        MvcResult owner = open(OWNER);
        MvcResult guest = open(GUEST);
        assertThat(events(owner)).extracting(e -> e[0]).contains("house").containsAll(PRIVATE);
        assertThat(events(guest)).extracting(e -> e[0]).containsExactly("house", "used", "follow");

        // A change elsewhere (the left-on reminder) and a change to the lights, while the demo sensor walks about.
        mvc.perform(post("/api/left-on").cookie(SIGNED_IN).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"afterMinutes\":95}")).andExpect(status().isOk());
        waitFor(() -> body(owner).contains("\"afterMinutes\":95"), "the owner to hear of the reminder");
        mvc.perform(post("/api/set").cookie(SIGNED_IN).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"target\":\"Kitchen\",\"kind\":\"room\",\"on\":true,\"brightness\":83}")).andExpect(status().isOk());
        waitFor(() -> body(guest).contains("\"brightness\":83"), "the guest to hear of the lights");
        Thread.sleep(600);

        List<String[]> heard = events(guest);
        assertThat(heard).extracting(e -> e[0]).as("every event a guest hears").containsOnly("house", "used", "follow");
        assertThat(body(guest)).doesNotContain("afterMinutes").doesNotContain("present").doesNotContain("people")
                .doesNotContain("offAfter");
        // Each comes again only when it has changed, so even the moment of a change elsewhere stays hidden.
        heard = heard.stream().filter(e -> e[0].equals("house")).toList();
        for (int i = 1; i < heard.size(); i++) {
            assertThat(heard.get(i)[1]).as("house event %d repeats the one before it", i).isNotEqualTo(heard.get(i - 1)[1]);
        }
        assertThat(events(owner)).extracting(e -> e[0]).as("the owner's stream as it always was").containsAll(PRIVATE);
    }

    @Test
    void aGuestHearsWhetherTheRoomsFollowTheSensorAndNothingMore() throws Exception {
        MvcResult guest = open(GUEST);
        List<String[]> first = events(guest);
        assertThat(first).extracting(e -> e[0]).containsExactly("house", "used", "follow");
        JsonNode follow = JSON.readTree(first.get(2)[1]);
        assertThat(follow.propertyNames()).containsExactlyInAnyOrder("follow", "kitchen", "auto");

        // The guest switches every room the other way; their own page hears of it, and of nothing else.
        boolean was = follow.get("follow").booleanValue();
        mvc.perform(post("/api/reflex").cookie(SIGNED_IN).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"room\":\"All\",\"follow\":" + !was + "}")).andExpect(status().isOk());
        String after = "{\"follow\":" + !was + ",\"kitchen\":" + !was + ",";
        waitFor(() -> body(guest).contains(after), "the guest to hear the rooms now " + (was ? "no longer follow" : "follow"));
        assertThat(events(guest)).filteredOn(e -> e[0].equals("follow")).hasSize(2);
        mvc.perform(post("/api/reflex").cookie(SIGNED_IN).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"room\":\"All\",\"follow\":" + was + "}")).andExpect(status().isOk());
    }

    /** The round menu's five follow the house live: a pick that changes them reaches every open page, guest or owner. */
    @Test
    void everyPageHearsTheHousesFiveScenesAndHearsAgainWhenTheyChange() throws Exception {
        MvcResult owner = open(OWNER);
        MvcResult guest = open(GUEST);
        for (MvcResult r : List.of(owner, guest)) {
            List<String[]> first = events(r).stream().filter(e -> e[0].equals("used")).toList();
            assertThat(first).as("the five come with the opening").hasSize(1);
            assertThat(JSON.readTree(first.getFirst()[1]).size()).isEqualTo(5);
        }

        for (String target : List.of("Kitchen", "Living room", "Kitchen")) {
            for (int i = 0; i < 20; i++) {
                mvc.perform(post("/api/scene").cookie(SIGNED_IN).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"" + target + "\",\"kind\":\"room\",\"scene\":\"nebula\"}")).andExpect(status().isOk());
            }
        }
        for (MvcResult r : List.of(owner, guest)) {
            waitFor(() -> lastUsed(r).trim().startsWith("[\"nebula\""), "Nebula to lead the five on every page");
        }
        List<String[]> heard = events(guest).stream().filter(e -> e[0].equals("used")).toList();
        for (int i = 1; i < heard.size(); i++) {
            assertThat(heard.get(i)[1]).as("the five are sent again only when they change").isNotEqualTo(heard.get(i - 1)[1]);
        }
    }

    private static String lastUsed(MvcResult r) {
        try {
            return events(r).stream().filter(e -> e[0].equals("used")).reduce((a, b) -> b).map(e -> e[1]).orElse("");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void theHouseHoldsOnlyTheLights() throws Exception {
        MvcResult guest = open(GUEST);
        JsonNode house = JSON.readTree(events(guest).getFirst()[1]);
        assertThat(house.propertyNames()).containsExactlyInAnyOrder("link", "linkSince", "rooms", "lights", "showing", "held");
        assertThat(house.get("lights").get(0).propertyNames()).containsExactlyInAnyOrder("name", "vendor", "model",
                "canDim", "canWarmth", "canColour", "warmthMin", "warmthMax", "on", "brightness", "warmth", "mode",
                "shade", "x", "y", "online", "signal", "via");
        assertThat(house.get("rooms").get(0).propertyNames()).containsExactlyInAnyOrder("name", "lights");
    }

    @Test
    void aGuestsStreamEndsSoonAfterTheLightsAreTakenAway() throws Exception {
        MvcResult owner = open(OWNER);
        MvcResult guest = open(GUEST);
        Person guestPerson = lastPerson();
        MvcResult otherGuest = open(GUEST);

        guestPerson.held = Set.of();
        assertThat(closed(guest, 5000)).as("the stream of the guest who lost the lights has ended").isTrue();
        Thread.sleep(2500);
        assertThat(closed(otherGuest, 10)).as("another guest's stream").isFalse();
        assertThat(closed(owner, 10)).as("the owner's stream").isFalse();
    }

    @Test
    void someoneWhoMayNoLongerSeeEverythingDropsToTheLights() throws Exception {
        MvcResult whole = open(OWNER);
        lastPerson().held = GUEST;
        assertThat(closed(whole, 5000)).as("the whole-house stream ends once the house may no longer be seen").isTrue();
        MvcResult again = open(GUEST);
        assertThat(events(again)).extracting(e -> e[0]).containsExactly("house", "used", "follow");
    }

    @Test
    void guestsCannotUseUpTheOwnersPages() throws Exception {
        // Events.MAX_GUEST_STREAMS, written out so the test reads the same against the code before guests existed.
        for (int i = 0; i < 10; i++) {
            open(GUEST);
        }
        access.held = GUEST;
        mvc.perform(get("/api/events").cookie(SIGNED_IN)).andExpect(status().isServiceUnavailable());
        open(OWNER);
    }

    @Test
    void someoneWithNeitherIsTurnedAway() throws Exception {
        access.held = Set.of("home-control:something-else");
        mvc.perform(get("/api/events").cookie(SIGNED_IN)).andExpect(status().isForbidden());
    }
}
