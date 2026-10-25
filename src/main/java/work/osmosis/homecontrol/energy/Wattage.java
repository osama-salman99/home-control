package work.osmosis.homecontrol.energy;

import java.util.Map;
import work.osmosis.homecontrol.lights.Light;

/**
 * What a bulb draws, worked out from how it is set. Nothing at home measures it, so this is an estimate
 * from each model's figures: its draw at full white, its draw switched off (it still listens for Zigbee),
 * and a curve in between. LEDs draw far less dimmed than the brightness number suggests, and a colour
 * lights only some of a bulb's LEDs, so it draws less than white at the same brightness. Good to about a
 * quarter either way; a meter would do better.
 */
public final class Wattage {

    /** One model: watts at full white and switched off. */
    record Model(double full, double standby) {
    }

    /**
     * Hue White and Colour Ambiance A60 1100 lm: 8.1 W and 0.1 W from Philips' energy label. Innr RB 287 C:
     * 10.8 W measured by the Powercalc project; Innr gives no standby figure, so the usual 0.4 W for its bulbs.
     */
    private static final Map<String, Model> MODELS = Map.of(
            "9290038536H", new Model(8.1, 0.1),
            "RB 287 C", new Model(10.8, 0.4));

    /** Any other bulb: a typical 1000 lm colour bulb. */
    static final Model UNKNOWN = new Model(9.0, 0.4);

    /** The share of full power a bulb at its lowest step still draws. */
    private static final double FLOOR = 0.06;
    private static final double CURVE = 1.5;
    private static final double COLOUR = 0.7;

    private Wattage() {
    }

    static Model model(Light l) {
        return MODELS.getOrDefault(l.model(), UNKNOWN);
    }

    /** Watts now. A bulb that has stopped answering is taken to be switched off at the wall. */
    public static double of(Light l) {
        if (Boolean.FALSE.equals(l.online())) {
            return 0;
        }
        Model m = model(l);
        if (!Boolean.TRUE.equals(l.on())) {
            return m.standby();
        }
        double level = (l.brightness() == null ? 254 : Math.max(1, Math.min(254, l.brightness()))) / 254.0;
        double share = FLOOR + (1 - FLOOR) * Math.pow(level, CURVE);
        boolean colour = "xy".equals(l.mode()) || "hs".equals(l.mode());
        double light = (m.full() - m.standby()) * share * (colour ? COLOUR : 1);
        return m.standby() + light;
    }
}
