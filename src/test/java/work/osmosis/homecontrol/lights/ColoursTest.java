package work.osmosis.homecontrol.lights;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class ColoursTest {

    private static final List<String> SOME = List.of("#ff0000", "#00ff00", "#0000ff", "#ff6a2b", "#ffd23f", "#3fb6ff",
            "#8a4dff", "#ff4fa8", "#bfe3ff", "#fff1b3", "#ff2045");

    @Test
    void aFullRedIsTheBulbsOwnDeepestRed() {
        // A full red is the bulb's red LED itself, whatever the make, not a point it reaches by mixing.
        double[] xy = Colours.toBulb("#ff0000", Colours.INNR);
        assertThat(Math.hypot(xy[0] - Colours.INNR.rx(), xy[1] - Colours.INNR.ry())).isLessThan(0.002);
        double[] hue = Colours.toBulb("#ff0000", Colours.HUE_C);
        assertThat(Math.hypot(hue[0] - Colours.HUE_C.rx(), hue[1] - Colours.HUE_C.ry())).isLessThan(0.02);
    }

    @Test
    void aFullColourLandsOnTheBulbsEdgeAndAPaleOneStaysPale() {
        for (String hex : List.of("#ff0000", "#ffff00", "#00ffff", "#ff00ff", "#ff8000")) {
            double[] xy = Colours.toBulb(hex, Colours.INNR);
            assertThat(distanceToEdge(xy, Colours.INNR)).as(hex).isLessThan(0.002);
        }
        double[] pale = Colours.toBulb("#ffe0e0", Colours.INNR), white = Colours.toXy("#ffffff");
        assertThat(Math.hypot(pale[0] - white[0], pale[1] - white[1])).isLessThan(0.1);
    }

    @Test
    void aColourReadBackIsTheColourThatWasSent() {
        for (Colours.Gamut g : List.of(Colours.INNR, Colours.HUE_C)) {
            for (String hex : SOME) {
                double[] xy = Colours.toBulb(hex, g);
                String back = Colours.fromBulb(xy[0], xy[1], g);
                assertThat(channelGap(back, full(hex))).as(hex + " came back as " + back).isLessThanOrEqualTo(3);
            }
        }
    }

    @Test
    void theHueIsKept() {
        double[] white = Colours.toXy("#ffffff");
        for (String hex : SOME) {
            double[] screen = Colours.toXy(hex), bulb = Colours.toBulb(hex, Colours.INNR);
            double a = Math.atan2(screen[1] - white[1], screen[0] - white[0]);
            double b = Math.atan2(bulb[1] - white[1], bulb[0] - white[0]);
            assertThat(Math.abs(a - b)).as(hex).isLessThan(1e-6);
        }
    }

    @Test
    void bulbsAreToldByTheirMaker() {
        assertThat(Colours.gamut("Innr")).isEqualTo(Colours.INNR);
        assertThat(Colours.gamut("Philips")).isEqualTo(Colours.HUE_C);
        assertThat(Colours.gamut(null)).isEqualTo(Colours.HUE_C);
    }

    private static double distanceToEdge(double[] p, Colours.Gamut g) {
        double[][] c = {{g.rx(), g.ry()}, {g.gx(), g.gy()}, {g.bx(), g.by()}};
        double best = Double.MAX_VALUE;
        for (int i = 0; i < 3; i++) {
            double[] a = c[i], b = c[(i + 1) % 3];
            double ex = b[0] - a[0], ey = b[1] - a[1];
            double t = Math.max(0, Math.min(1, ((p[0] - a[0]) * ex + (p[1] - a[1]) * ey) / (ex * ex + ey * ey)));
            best = Math.min(best, Math.hypot(p[0] - a[0] - t * ex, p[1] - a[1] - t * ey));
        }
        return best;
    }

    /** The colour at full strength, as {@link Colours#fromXy} gives it. */
    private static String full(String hex) {
        double[] xy = Colours.toXy(hex);
        return Colours.fromXy(xy[0], xy[1]);
    }

    private static int channelGap(String a, String b) {
        int x = Integer.parseInt(a.substring(1), 16), y = Integer.parseInt(b.substring(1), 16), gap = 0;
        for (int shift = 0; shift <= 16; shift += 8) {
            gap = Math.max(gap, Math.abs(((x >> shift) & 255) - ((y >> shift) & 255)));
        }
        return gap;
    }
}
