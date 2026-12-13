package work.osmosis.homecontrol;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import eu.osmosis.auth.core.SsoCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import work.osmosis.homecontrol.web.FakeLogin;

/**
 * Why a change was refused reaches the page ("That is not a phone's push subscription."), not just a bare 400.
 * This needs a real server: the reason is written by Spring's error page, which MockMvc never runs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0",
        // The pretend house, and every file in build/, so nothing leaves the machine or the build folder.
        "home.gateway=demo",
        "home.energy.file=",
        "home.sensor.record-dir=",
        "home.left-on.file=",
        "home.reflex.file=build/refusal-test-reflex.json",
        "home.sensor.feedback-file=build/refusal-test-feedback.jsonl",
        "home.push.file=build/refusal-test-push.json",
        "home.alerts.file=build/refusal-test-air-alert.json",
        "home.alerts.ntfy-url=",
        "home.where-ask.file=build/refusal-test-where-ask.json",
        "home.daylight.file=build/refusal-test-daylight.json",
        "home.lights.history-file="
})
class RefusalMessageTest {

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void login(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", FakeLogin.shared()::url);
    }

    @Test
    void aRefusedChangeSaysWhy() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        String owner = SsoCookie.NAME + "=" + FakeLogin.owner().getValue();
        HttpResponse<String> csrf = http.send(HttpRequest.newBuilder(uri("/api/csrf")).header("Cookie", owner).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(csrf.statusCode()).isEqualTo(200);
        String session = csrf.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
        String header = JsonPath.read(csrf.body(), "$.headerName");
        String token = JsonPath.read(csrf.body(), "$.token");

        HttpResponse<String> refused = http.send(HttpRequest.newBuilder(uri("/api/push/subscription"))
                .header("Cookie", owner + "; " + session).header(header, token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"endpoint\":\"https://example.com/not-a-push-service\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(refused.statusCode()).isEqualTo(400);
        assertThat((String) JsonPath.read(refused.body(), "$.message")).isEqualTo("That is not a phone's push subscription.");
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }
}
