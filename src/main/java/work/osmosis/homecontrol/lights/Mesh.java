package work.osmosis.homecontrol.lights;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * How well the bulbs hear the hub's stick and each other, from Zigbee2MQTT's network map, and from that how strong
 * each bulb's way to the stick is.
 *
 * <p>A bulb's own reading of its last message (much the same for every bulb) only measures the final hop, so it
 * says nothing about a bulb that is barely heard and gets through only by way of another. The network map holds each
 * device's table of neighbours with how well it hears each one. A way to the stick is as strong as its weakest
 * hop, so a bulb's signal is the strongest such way, and the bulb it goes through when that is not a direct one. A
 * bulb that is cut at the wall carries nothing, so it is left out of every way, and the bulbs it was relaying for
 * show their weaker way straight away rather than at the next map.
 */
public final class Mesh {

    /** A bulb's way to the stick: {@code bars} from 1 (weak) to 4 (strong); {@code via} is null for a direct one. */
    public record Signal(int bars, int quality, String via) {
    }

    static final String STICK = "\u0000stick";

    /** How well each pair hears each other: the weaker of what the two said, or the one that said anything. */
    private final Map<String, Map<String, Integer>> links;

    private Mesh(Map<String, Map<String, Integer>> links) {
        this.links = links;
    }

    /** Reads the {@code data.value} of a raw network map; null when it holds nothing usable. */
    public static Mesh read(JsonNode value) {
        Map<String, String> names = new HashMap<>();
        for (JsonNode n : value.path("nodes")) {
            String ieee = n.path("ieeeAddr").asString("");
            names.put(ieee, "Coordinator".equals(n.path("type").asString("")) ? STICK : n.path("friendlyName").asString(ieee));
        }
        // heard.get(a).get(b): how well a's table says a hears b. Zero means the device did not measure it.
        Map<String, Map<String, Integer>> heard = new HashMap<>();
        for (JsonNode l : value.path("links")) {
            String from = names.get(l.path("source").path("ieeeAddr").asString(""));
            String table = names.get(l.path("target").path("ieeeAddr").asString(""));
            int q = l.path("lqi").asInt(l.path("linkquality").asInt(0));
            if (from == null || table == null || from.equals(table) || q <= 0) {
                continue;
            }
            heard.computeIfAbsent(table, k -> new HashMap<>()).merge(from, q, Math::max);
        }
        Map<String, Map<String, Integer>> links = new HashMap<>();
        heard.forEach((a, row) -> row.forEach((b, q) -> {
            Integer back = heard.getOrDefault(b, Map.of()).get(a);
            int both = back == null ? q : Math.min(q, back);
            links.computeIfAbsent(a, k -> new HashMap<>()).put(b, both);
            links.computeIfAbsent(b, k -> new HashMap<>()).put(a, both);
        }));
        return links.containsKey(STICK) ? new Mesh(links) : null;
    }

    /** Each bulb's strongest way to the stick, through bulbs that are not {@code cut}. */
    public Map<String, Signal> signals(Set<String> cut) {
        // The widest way from the stick to every device: the strongest weakest hop, and fewer hops when two are equal.
        Map<String, Integer> best = new HashMap<>();
        Map<String, Integer> hops = new HashMap<>();
        Map<String, String> before = new HashMap<>();
        Set<String> done = new HashSet<>();
        best.put(STICK, Integer.MAX_VALUE);
        hops.put(STICK, 0);
        while (true) {
            String next = null;
            for (Map.Entry<String, Integer> e : best.entrySet()) {
                if (done.contains(e.getKey())) {
                    continue;
                }
                if (next == null || e.getValue() > best.get(next)
                        || e.getValue().equals(best.get(next)) && hops.get(e.getKey()) < hops.get(next)) {
                    next = e.getKey();
                }
            }
            if (next == null) {
                break;
            }
            done.add(next);
            for (Map.Entry<String, Integer> e : links.getOrDefault(next, Map.of()).entrySet()) {
                String to = e.getKey();
                if (done.contains(to) || cut.contains(to)) {
                    continue;
                }
                int width = Math.min(best.get(next), e.getValue());
                int h = hops.get(next) + 1;
                Integer had = best.get(to);
                if (had == null || width > had || width == had && h < hops.get(to)) {
                    best.put(to, width);
                    hops.put(to, h);
                    before.put(to, next);
                }
            }
        }
        Map<String, Signal> out = new HashMap<>();
        best.forEach((name, q) -> {
            if (!name.equals(STICK)) {
                String via = before.get(name);
                out.put(name, new Signal(bars(q), q, STICK.equals(via) ? null : via));
            }
        });
        return out;
    }

    /** The devices the map knows, for tests. */
    List<String> devices() {
        List<String> all = new ArrayList<>(links.keySet());
        all.remove(STICK);
        return all;
    }

    /**
     * Zigbee link quality runs 0-255: a bulb in the same room as the coordinator typically reads well over 100,
     * one a few walls away much less, and a link under 60 is a weak one.
     */
    static int bars(int quality) {
        return quality >= 120 ? 4 : quality >= 90 ? 3 : quality >= 60 ? 2 : 1;
    }
}
