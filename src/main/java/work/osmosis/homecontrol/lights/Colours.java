package work.osmosis.homecontrol.lights;

import java.util.Locale;

/**
 * Between the colours bulbs speak (CIE xy, colour temperature in mireds) and the #rrggbb the page draws.
 * The xy conversions are the ones Philips publishes for Hue bulbs (wide gamut, sRGB gamma).
 *
 * <p>A bulb cannot give off every colour a #rrggbb names: it mixes its own red, green and blue LEDs, whose colour
 * points ({@link Gamut}) differ per make. So a colour goes to a bulb stretched from the screen's triangle of colours
 * onto the bulb's own, keeping its hue: a full red on the screen becomes the deepest red that bulb has, rather than
 * a point just inside it that it can only reach by mixing in some blue and green, which looks pink. Coming back,
 * the bulb's colour point is shrunk the same way, so a colour read back and sent again lands where it was.
 */
public final class Colours {

    private Colours() {
    }

    /** The colour points of a bulb's red, green and blue LEDs: the most saturated colours it can give off. */
    public record Gamut(double rx, double ry, double gx, double gy, double bx, double by) {
    }

    /** Innr colour bulbs (RB 287 C), as the bulbs themselves report it (their Zigbee colour primaries). */
    public static final Gamut INNR = new Gamut(45822 / 65536.0, 19641 / 65536.0, 9260 / 65536.0, 46412 / 65536.0,
            10335 / 65536.0, 1585 / 65536.0);
    /** Philips Hue's gamut C, which Hue colour bulbs report too; the guess for any other make. */
    public static final Gamut HUE_C = new Gamut(0.6915, 0.3083, 0.17, 0.70, 0.1532, 0.0475);
    /** What a #rrggbb can name: the corners are pure red, green and blue. */
    static final Gamut SCREEN = screen();
    /** White (#ffffff), the centre both triangles are stretched from. */
    private static final double[] WHITE = toXy("#ffffff");

    /** The gamut of a bulb by its maker, as Zigbee2MQTT names it. */
    public static Gamut gamut(String vendor) {
        return vendor != null && vendor.toLowerCase(Locale.ROOT).contains("innr") ? INNR : HUE_C;
    }

    /** The colour point to send a bulb with {@code gamut} for a #rrggbb. */
    public static double[] toBulb(String hex, Gamut gamut) {
        return stretch(toXy(hex), SCREEN, gamut);
    }

    /** The #rrggbb a bulb with {@code gamut} at this colour point stands for: {@link #toBulb} the other way. */
    public static String fromBulb(double x, double y, Gamut gamut) {
        double[] xy = stretch(new double[] {x, y}, gamut, SCREEN);
        return fromXy(xy[0], xy[1]);
    }

    /** Moves {@code xy} along its line from white so it sits as far into {@code to} as it sat into {@code from}. */
    private static double[] stretch(double[] xy, Gamut from, Gamut to) {
        double dx = xy[0] - WHITE[0], dy = xy[1] - WHITE[1], d = Math.hypot(dx, dy);
        if (d < 1e-9) {
            return xy;
        }
        double ux = dx / d, uy = dy / d, a = edge(from, ux, uy), b = edge(to, ux, uy);
        if (a <= 0 || b <= 0) {
            return xy;
        }
        double t = Math.min(1, d / a) * b;
        return new double[] {WHITE[0] + ux * t, WHITE[1] + uy * t};
    }

    /** How far from white a gamut's edge is, going in direction (ux, uy). */
    private static double edge(Gamut g, double ux, double uy) {
        double[][] c = {{g.rx(), g.ry()}, {g.gx(), g.gy()}, {g.bx(), g.by()}};
        double best = -1;
        for (int i = 0; i < 3; i++) {
            double px = c[i][0] - WHITE[0], py = c[i][1] - WHITE[1];
            double ex = c[(i + 1) % 3][0] - c[i][0], ey = c[(i + 1) % 3][1] - c[i][1];
            double den = ux * ey - uy * ex;
            if (Math.abs(den) < 1e-12) {
                continue;
            }
            double t = (px * ey - py * ex) / den, s = (px * uy - py * ux) / den;
            if (t > 0 && s >= -1e-9 && s <= 1 + 1e-9 && (best < 0 || t < best)) {
                best = t;
            }
        }
        return best;
    }

    private static Gamut screen() {
        double[] r = toXy("#ff0000"), g = toXy("#00ff00"), b = toXy("#0000ff");
        return new Gamut(r[0], r[1], g[0], g[1], b[0], b[1]);
    }

    /** The colour a bulb at this xy gives off, at full strength. */
    public static String fromXy(double x, double y) {
        if (y <= 0) {
            return "#ffffff";
        }
        double bigY = 1, bigX = x / y, bigZ = (1 - x - y) / y;
        double r = bigX * 1.656492 - bigY * 0.354851 - bigZ * 0.255038;
        double g = -bigX * 0.707196 + bigY * 1.655397 + bigZ * 0.036152;
        double b = bigX * 0.051713 - bigY * 0.121364 + bigZ * 1.011530;
        return full(gamma(Math.max(0, r)), gamma(Math.max(0, g)), gamma(Math.max(0, b)));
    }

    /** The white a bulb at this colour temperature gives off. */
    public static String fromMired(int mired) {
        double t = 1_000_000.0 / Math.max(100, mired) / 100;
        double r = t <= 66 ? 255 : 329.698727446 * Math.pow(t - 60, -0.1332047592);
        double g = t <= 66 ? 99.4708025861 * Math.log(t) - 161.1195681661 : 288.1221695283 * Math.pow(t - 60, -0.0755148492);
        double b = t >= 66 ? 255 : t <= 19 ? 0 : 138.5177312231 * Math.log(t - 10) - 305.0447927307;
        return full(clamp(r) / 255, clamp(g) / 255, clamp(b) / 255);
    }

    /** The xy of a #rrggbb colour, which is what Zigbee2MQTT reports back after a hex is set. */
    public static double[] toXy(String hex) {
        int v = Integer.parseInt(hex.substring(1), 16);
        double r = linear(((v >> 16) & 255) / 255.0), g = linear(((v >> 8) & 255) / 255.0), b = linear((v & 255) / 255.0);
        double bigX = r * 0.664511 + g * 0.154324 + b * 0.162028;
        double bigY = r * 0.283881 + g * 0.668433 + b * 0.047685;
        double bigZ = r * 0.000088 + g * 0.072310 + b * 0.986039;
        double sum = bigX + bigY + bigZ;
        return sum == 0 ? new double[] {0.3227, 0.329} : new double[] {bigX / sum, bigY / sum};
    }

    private static double gamma(double v) {
        return v <= 0.0031308 ? 12.92 * v : 1.055 * Math.pow(v, 1 / 2.4) - 0.055;
    }

    private static double linear(double v) {
        return v > 0.04045 ? Math.pow((v + 0.055) / 1.055, 2.4) : v / 12.92;
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(255, v));
    }

    /** Scaled so the strongest channel is full: the hue and saturation, not the brightness. */
    private static String full(double r, double g, double b) {
        double top = Math.max(r, Math.max(g, b));
        if (top <= 0) {
            return "#ffffff";
        }
        return String.format(Locale.ROOT, "#%02x%02x%02x",
                Math.round(r / top * 255), Math.round(g / top * 255), Math.round(b / top * 255));
    }
}
