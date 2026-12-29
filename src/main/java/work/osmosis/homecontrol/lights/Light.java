package work.osmosis.homecontrol.lights;

/**
 * One bulb as the page draws it: what it can do and how it is now. The state fields are null until the
 * bulb has reported them. {@code shade} is the colour it gives off, as #rrggbb at full strength, for the
 * page's glow; {@code x} and {@code y} are its colour as the bulb reports it (CIE xy), for telling which
 * scene a room is showing; {@code online} is null when Zigbee2MQTT does not track whether the bulb answers.
 * {@code signal} is how strong its way to the hub's stick is, 1 (weak) to 4 (strong), and {@code via} the bulb it
 * goes through when that way is not a direct one; both are null until the network map has been read, and while the
 * bulb is out of reach.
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
        Boolean online,
        Integer signal,
        String via) {

    /** A bulb whose signal is not known. */
    public Light(String name, String vendor, String model, boolean canDim, boolean canWarmth, boolean canColour,
                 int warmthMin, int warmthMax, Boolean on, Integer brightness, Integer warmth, String mode, String shade,
                 Double x, Double y, Boolean online) {
        this(name, vendor, model, canDim, canWarmth, canColour, warmthMin, warmthMax, on, brightness, warmth, mode,
                shade, x, y, online, null, null);
    }

    /** This bulb, on or off. */
    Light lit(boolean on) {
        return new Light(name, vendor, model, canDim, canWarmth, canColour, warmthMin, warmthMax, on, brightness, warmth, mode, shade,
                x, y, online, signal, via);
    }

    /** This bulb at another level and warmth. */
    Light at(Integer brightness, Integer warmth) {
        return new Light(name, vendor, model, canDim, canWarmth, canColour, warmthMin, warmthMax, on, brightness, warmth, mode, shade,
                x, y, online, signal, via);
    }
}
