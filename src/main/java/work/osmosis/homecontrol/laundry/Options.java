package work.osmosis.homecontrol.laundry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * The switches a machine keeps whatever program is on its dial: whether Smart Control stays on after a cycle
 * ("Stay connected" in Samsung's app), its sounds, its reminder to take the laundry out, the dryer's drum light
 * and damp alert and its welcome lighting, the washer's bubble soak, pre-wash and intensive wash.
 *
 * <p>Most of them live in the machine's list of loose words ("SeamlessControl_Enable", "LaundryOutTime_30") and
 * are changed by sending the new word; the two sounds have a place of their own. Only what was tried on the real
 * machine, and seen to take, is offered: a machine also lists words it reads but ignores when written (its child
 * lock, Smart Control itself, the washer's own drum-clean reminder). Both machines took theirs while switched off
 * too. The dryer can be switched on and off from afar; the washer ignores that, so its power stays at its button.
 */
public final class Options {

    /** Where a machine keeps an option and how it words each choice; {@code words} is the machine's word by ours. */
    record Kind(String key, String token, Map<String, String> words, boolean sound) {
    }

    private static final String PREFIX = "x.com.samsung.da.";
    private static final List<Kind> KINDS = List.of(
            new Kind("stayConnect", "SeamlessControl", words("Off", "Disable", "On", "Enable"), false),
            new Kind("takeOut", "LaundryOutTime", words("0", "0", "30", "30", "60", "60", "90", "90"), false),
            new Kind("sound", "setBuzzerSound", words("Off", "Volume_Off", "Low", "Volume_Low", "Med", "Volume_Med",
                    "High", "Volume_High"), true),
            new Kind("melody", "setFinishSound", words("1", "FinishSound_1", "2", "FinishSound_2", "3", "FinishSound_3"), true),
            new Kind("dampAlert", "MixedLoadBell", words("Off", "Disable", "On", "Enable"), false),
            new Kind("drumLight", "DrumLight", words("Off", "Off", "On", "On"), false),
            // The light show when the dryer is switched on. It offers styles 0, 1 and 2: 0 is off, and 2 is the one
            // Samsung's app calls Dynamic. What it calls 1 hasn't been seen, so 1 isn't offered.
            new Kind("welcome", "WelcomeLighting", words("Off", "0", "Dynamic", "2"), false),
            new Kind("bubbleSoak", "BubbleSoak", words("Off", "Off", "On", "On"), false),
            new Kind("preWash", "PreWashSetting", words("Off", "Off", "On", "On"), false),
            new Kind("intensive", "IntensiveSetting", words("Off", "Off", "On", "On"), false));
    /** What each machine was seen to take, on the machine itself. */
    private static final Map<String, Set<String>> TAKES = Map.of(
            "dryer", Set.of("stayConnect", "takeOut", "sound", "melody", "dampAlert", "drumLight", "welcome"),
            "washer", Set.of("stayConnect", "takeOut", "sound", "melody", "bubbleSoak", "preWash", "intensive"));
    /** The machines that can be switched on and off from afar. */
    private static final Set<String> SWITCHED = Set.of("dryer");

    private Options() {
    }

    private static Map<String, String> words(String... pairs) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put(pairs[i], pairs[i + 1]);
        }
        return out;
    }

    /** Whether this machine can be switched on and off from afar. */
    static boolean switched(String id) {
        return SWITCHED.contains(id);
    }

    /** The options this machine reports, of those it is known to take, each with what it is set to. */
    static List<Machine.Setting> read(String id, JsonNode report) {
        List<Machine.Setting> out = new ArrayList<>();
        for (Kind k : KINDS) {
            if (!TAKES.getOrDefault(id, Set.of()).contains(k.key())) {
                continue;
            }
            String said = k.sound() ? word(report, k.key()) : null;
            if (!k.sound()) {
                for (JsonNode o : report.path("options")) {
                    if (o.isString() && o.asString().startsWith(k.token() + "_")) {
                        said = o.asString().substring(k.token().length() + 1);
                    }
                }
            }
            for (Map.Entry<String, String> w : k.words().entrySet()) {
                if (w.getValue().equals(said)) {
                    out.add(new Machine.Setting(k.key(), w.getKey(), List.copyOf(k.words().keySet())));
                }
            }
        }
        return List.copyOf(out);
    }

    private static String word(JsonNode report, String field) {
        return report.path(field).isString() ? report.path(field).asString() : null;
    }

    /**
     * What a machine's options would be after it took this command, for the demo house: the same list with the
     * one option the command names set to its new choice.
     */
    public static List<Machine.Setting> after(List<Machine.Setting> options, String command) {
        List<Machine.Setting> out = new ArrayList<>();
        for (Machine.Setting o : options) {
            Kind k = KINDS.stream().filter(x -> x.key().equals(o.key())).findFirst().orElseThrow();
            String value = o.value();
            for (Map.Entry<String, String> w : k.words().entrySet()) {
                String told = k.sound() ? "\"" + k.token() + "\":\"" + w.getValue() + "\"" : "\"" + k.token() + "_" + w.getValue() + "\"";
                if (command.contains(told)) {
                    value = w.getKey();
                }
            }
            out.add(new Machine.Setting(o.key(), value, o.choices()));
        }
        return List.copyOf(out);
    }

    /** Whether this is the name of an option at all (on any machine). */
    static boolean has(String key) {
        return KINDS.stream().anyMatch(k -> k.key().equals(key));
    }

    /** Where to write, and what, to set this option to this choice: the machine's resource and the body to post. */
    static Map.Entry<String, Map<String, Object>> write(String key, String choice) {
        Kind k = KINDS.stream().filter(x -> x.key().equals(key)).findFirst().orElseThrow();
        String word = k.words().get(choice);
        if (k.sound()) {
            // The sounds' names are the machine's own, without the usual prefix.
            return Map.entry("buzzersound/vs/0", Map.of(k.token(), word));
        }
        return Map.entry("course/vs/0", Map.of(PREFIX + "options", List.of(k.token() + "_" + word)));
    }
}
