package work.osmosis.homecontrol.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Stands in for the login service's loopback {@code /api/me}, which the app asks about every cookie. It checks the
 * cookie's signature the way the login service does (the owner's own kind on the name "owner", the newer kind on
 * anyone else) and refuses a forged one; it answers the owner's cookie as the owner, and a guest's with the
 * privileges the owner has set here. Anyone not given anything gets a 401. Every guest has an account id
 * ({@link #idOf}), and {@code /internal/rights?id=} says whose an id is today, the way the login service does: an id
 * nobody holds anything under gets the same answer as one that never existed.
 */
public final class FakeLogin implements AutoCloseable {

    static final String KEY = "test-signing-key";
    static final String OWNER = "owner";

    private static volatile FakeLogin shared;

    private final HttpServer server;
    private final Map<String, Set<String>> held = new ConcurrentHashMap<>();
    /** Cookies signed out since they were given: refused from then on, whoever they belong to. */
    private final Set<String> signedOut = ConcurrentHashMap.newKeySet();

    FakeLogin() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/api/me", this::answer);
        server.createContext("/internal/rights", this::rights);
        server.start();
    }

    /** One stand-in for the tests that only sign in as the owner; it lives as long as the test run. */
    public static synchronized FakeLogin shared() {
        if (shared == null) {
            shared = new FakeLogin();
        }
        return shared;
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/me";
    }

    void give(String user, String... privileges) {
        held.put(user, Set.of(privileges));
    }

    /** The account id of the guest called {@code user}: the same every time, shaped like the login service's. */
    static String idOf(String user) {
        return UUID.nameUUIDFromBytes(user.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** How often an id has been asked about. */
    final java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();

    private void rights(HttpExchange ex) throws IOException {
        asked.incrementAndGet();
        String query = ex.getRequestURI().getQuery();
        String id = query != null && query.startsWith("id=") ? query.substring(3) : "";
        String user = held.keySet().stream().filter(u -> idOf(u).equals(id)).findFirst().orElse(null);
        String body = user == null
                ? "{\"id\":\"" + id + "\",\"user\":null,\"owner\":false,\"privileges\":[],\"since\":0}"
                : "{\"id\":\"" + id + "\",\"user\":\"" + user + "\",\"owner\":false,\"privileges\":["
                        + held.get(user).stream().map(p -> "\"" + p + "\"").collect(Collectors.joining(",")) + "],\"since\":0}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    void remove(String user) {
        held.remove(user);
    }

    /** The login service no longer accepts this one cookie (signed out, or cut off with the other devices). */
    void signOut(Cookie cookie) {
        signedOut.add(cookie.getValue());
    }

    /** The owner's own cookie, which the login service answers as the owner. */
    public static Cookie owner() {
        return new Cookie(SsoCookie.NAME, SsoCookie.mint(KEY, OWNER, Instant.now().getEpochSecond() + 3600));
    }

    /** A guest's cookie, as the login service gives anyone who signed up. */
    static Cookie guest(String user) {
        return new Cookie(SsoCookie.NAME, SsoCookie.mintV2(KEY, user, Instant.now().getEpochSecond() + 3600));
    }

    private void answer(HttpExchange ex) throws IOException {
        String value = valueIn(ex.getRequestHeaders().getFirst("Cookie"));
        String user = value != null && signedOut.contains(value) ? null : signedRight(value);
        String body;
        int status = 200;
        if (OWNER.equals(user)) {
            body = "{\"user\":\"owner\",\"owner\":true,\"role\":\"osmosis\",\"privileges\":[\"*\"]}";
        } else if (user != null && held.containsKey(user)) {
            body = "{\"id\":\"" + idOf(user) + "\",\"user\":\"" + user + "\",\"owner\":false,\"role\":\"guest\",\"privileges\":["
                    + held.get(user).stream().map(p -> "\"" + p + "\"").collect(Collectors.joining(",")) + "]}";
        } else {
            status = 401;
            body = "{\"user\":null,\"role\":null,\"privileges\":[]}";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    /** The name in a cookie signed with {@link #KEY} and not yet run out, else null. */
    private static String signedRight(String value) {
        if (value == null) {
            return null;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
            int sig = raw.lastIndexOf(':');
            int at = raw.lastIndexOf(':', sig - 1);
            if (at <= 0) {
                return null;
            }
            String user = raw.substring(0, at);
            long exp = Long.parseLong(raw.substring(at + 1, sig));
            if (exp <= Instant.now().getEpochSecond()) {
                return null;
            }
            String expected = OWNER.equals(user) ? SsoCookie.mint(KEY, user, exp) : SsoCookie.mintV2(KEY, user, exp);
            return expected.equals(value) ? user : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String valueIn(String header) {
        if (header == null) {
            return null;
        }
        for (String part : header.split(";")) {
            String p = part.trim();
            if (p.startsWith(SsoCookie.NAME + "=")) {
                return p.substring(SsoCookie.NAME.length() + 1);
            }
        }
        return null;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
