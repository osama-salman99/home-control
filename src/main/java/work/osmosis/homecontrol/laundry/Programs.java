package work.osmosis.homecontrol.laundry;

import java.util.List;
import java.util.Map;

/**
 * The programs on each machine's dial, by the code the machine reports and takes ("1B" in "Table_02_Course_1B"),
 * in the order of its manual. The machines give no names themselves.
 *
 * <p>The washer's codes are those of its family's table (Table_02), the same in three independent lists
 * and two dumps of a similar model. Of the dryer's (Table_03) only Eco Cotton was read from this model; the
 * rest are the names other Table_03 dryers give those codes, matched to the programs in this dryer's manual.
 * "Downloaded" is the dial position that holds a program sent from Samsung's app; it can be named, not picked.
 */
public final class Programs {

    /** A program as the page shows it. */
    public record Program(String code, String name) {
    }

    private static final Map<String, List<Program>> DIAL = Map.of(
            "washer", List.of(
                    new Program("1C", "Eco 40-60"), new Program("1B", "Cotton"), new Program("25", "Synthetics"),
                    new Program("20", "Hygiene Steam"), new Program("A0", "Quick Wash 15'"), new Program("34", "Mixed Load"),
                    new Program("65", "Colours"), new Program("7F", "Wool/Delicates"), new Program("06", "Bedding"),
                    new Program("8F", "Intense Cold"), new Program("96", "Less Microfiber"), new Program("08", "Rinse+Spin"),
                    new Program("74", "Drum Clean")),
            "dryer", List.of(
                    new Program("51", "Eco Cotton"), new Program("1F", "Mixed Load"), new Program("18", "Synthetics"),
                    new Program("1D", "Towels"), new Program("1B", "Bedding"), new Program("19", "Delicates"),
                    new Program("1A", "Wool"), new Program("1E", "Outdoor"), new Program("20", "Iron Dry"),
                    new Program("21", "Hygiene Care"), new Program("23", "Quick Dry 35'"), new Program("27", "Time Dry"),
                    new Program("24", "Cool Air")));
    private static final Map<String, Map<String, String>> NAMED_ONLY = Map.of(
            "washer", Map.of("87", "Downloaded"), "dryer", Map.of("43", "Downloaded"));

    private Programs() {
    }

    /** The programs that can be put on this machine with a tap. */
    public static List<Program> of(String id) {
        return DIAL.getOrDefault(id, List.of());
    }

    /** The name of the program with this code on this machine, or null when it isn't known. */
    static String name(String id, String code) {
        if (code == null) {
            return null;
        }
        for (Program p : of(id)) {
            if (p.code().equalsIgnoreCase(code)) {
                return p.name();
            }
        }
        return NAMED_ONLY.getOrDefault(id, Map.of()).get(code.toUpperCase());
    }

    static boolean has(String id, String code) {
        return code != null && of(id).stream().anyMatch(p -> p.code().equals(code));
    }
}
