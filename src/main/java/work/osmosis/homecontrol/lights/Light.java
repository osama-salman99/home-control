package work.osmosis.homecontrol.lights;

/**
 * One bulb as the page draws it: what it can do and how it is now. The state fields are null until the
 * bulb has reported them. {@code shade} is the colour it gives off, as #rrggbb at full strength, for the
 * page's glow; {@code x} and {@code y} are its colour as the bulb reports it (CIE xy), for telling which
 * scene a room is showing; {@code online} is null when Zigbee2MQTT does not track whether the bulb answers.
 */
public record Light(
        String name,
        String vendor,
        String model,
        boolean canDim,
        boolean canWarmth,
        boolean canColour,
        int warmthMin,
        int warmthMax,
        Boolean on,
        Integer brightness,
        Integer warmth,
        String mode,
        String shade,
        Double x,
        Double y,
        Boolean online) {
}
