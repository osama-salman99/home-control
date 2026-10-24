package work.osmosis.homecontrol.lights;

/**
 * A checked change for one bulb or one room. Each field is null when it is left as it is.
 *
 * @param brightness 1–254, Zigbee's scale
 * @param warmth colour temperature in mireds (a million divided by the kelvin): higher is warmer
 * @param colour #rrggbb
 * @param transition seconds to fade over
 */
public record Change(Boolean on, Integer brightness, Integer warmth, String colour, Double transition) {
}
