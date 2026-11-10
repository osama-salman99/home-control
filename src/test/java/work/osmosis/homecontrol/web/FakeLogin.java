package work.osmosis.homecontrol.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Stands in for the login service's loopback {@code /api/me}: it answers which privileges the guest named in the
 * forwarded cookie holds, as the owner has set them here. Anyone not given anything gets a 401.
 */
final class FakeLogin implements AutoCloseable {

    static final String KEY = "test-signing-key";

    private final HttpServer server;
    private final Map<String, Set<String>> held = new ConcurrentHashMap<>();

    FakeLogin() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/api/me", this::answer);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/me";
    }

    void give(String user, String... privileges) {
        held.put(user, Set.of(privileges));
    }

    void remove(String user) {
        held.remove(user);
    }

    /** The owner's own cookie: never looked up. */
    static Cookie owner() {
        return new Cookie(SsoCookie.NAME, SsoCookie.mint(KEY, "owner", System.currentTimeMillis() / 1000 + 3600));
    }

    /** A guest's cookie, as the login service gives anyone who signed up. */
    static Cookie guest(String user) {
        return new Cookie(SsoCookie.NAME, SsoCookie.mintV2(KEY, user, System.currentTimeMillis() / 1000 + 3600));
    }

    private void answer(HttpExchange ex) throws IOException {
        String user = userIn(ex.getRequestHeaders().getFirst("Cookie"));
        Set<String> privileges = user == null ? null : held.get(user);
        String body = privileges == null
                ? "{\"user\":null,\"role\":null,\"privileges\":[]}"
                : "{\"user\":\"" + user + "\",\"owner\":false,\"role\":\"guest\",\"privileges\":["
                        + privileges.stream().map(p -> "\"" + p + "\"").collect(Collectors.joining(",")) + "]}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(privileges == null ? 401 : 200, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static String userIn(String header) {
        if (header == null) {
            return null;
        }
        for (String part : header.split(";")) {
            String p = part.trim();
            if (p.startsWith(SsoCookie.NAME + "=")) {
                String raw = new String(Base64.getUrlDecoder().decode(p.substring(SsoCookie.NAME.length() + 1)),
                        StandardCharsets.UTF_8);
                int sig = raw.lastIndexOf(':');
                int exp = raw.lastIndexOf(':', sig - 1);
                return exp > 0 ? raw.substring(0, exp) : null;
            }
        }
        return null;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
