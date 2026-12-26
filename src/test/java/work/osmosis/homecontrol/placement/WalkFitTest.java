package work.osmosis.homecontrol.placement;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class WalkFitTest {

    /** An L-shaped round of a made-up home: living room, bedroom, kitchen. */
    static final double[][] DOTS = {{2.2, 1.0}, {1.8, 2.4}, {1.4, 4.4}, {2.9, 4.6}, {4.6, 1.4}, {5.0, 2.6}, {4.2, 4.4},
            {2.0, 6.2}, {2.8, 7.4}, {2.0, 8.8}};
    static final double[] INNER = {0.25, 0.25, 5.7, 9.4};
    /** Where they really hang, and where they were said to: a hand's width off, turned, and nobody knew they lean. */
    static final Map<Integer, Placement> TRUE = Map.of(1, new Placement(5.5, 0.4, 2.3, 138, 9),
            2, new Placement(0.7, 9.2, 2.3, 296, -7), 3, new Placement(0.4, 0.4, 2.35, 55, 4));
    static final Map<Integer, Placement> SAID = Map.of(1, new Placement(5.6, 0.3, 2.35, 151),
            2, new Placement(0.8, 9.3, 2.25, 320), 3, new Placement(0.35, 0.35, 2.4, 42));
    /** The dots each sensor sees. */
    static final Map<Integer, Set<Integer>> SEES = Map.of(1, Set.of(4, 5, 6, 3), 2, Set.of(7, 8, 9, 3, 2), 3, Set.of(0, 1, 2, 3, 7));

    final Random random = new Random(7);

    double[] read(int n, double x, double z, double off) {
        double[] t = TRUE.get(n).sees(x, z);
        return new double[] {t[0] + random.nextGaussian() * off, t[1] + random.nextGaussian() * off};
    }

    List<WalkFit.Dot> dots() {
        return java.util.Arrays.stream(DOTS).map(d -> new WalkFit.Dot(d[0], d[1], WalkFit.Dot.ON)).toList();
    }

    List<WalkFit.Sight> sights(double off, double stand) {
        List<WalkFit.Sight> out = new ArrayList<>();
        for (int d = 0; d < DOTS.length; d++) {
            double x = DOTS[d][0] + random.nextGaussian() * stand, z = DOTS[d][1] + random.nextGaussian() * stand;
            for (int n : new TreeMap<>(TRUE).keySet()) {
                if (SEES.get(n).contains(d)) {
                    out.add(new WalkFit.Sight(d, n, List.of(read(n, x, z, off))));
                }
            }
        }
        return out;
    }

    /** Walking across the middle of the home, where each two of the sensors see the person. */
    List<WalkFit.Pair> pairs(int count) {
        List<WalkFit.Pair> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            double x = 1.2 + 2.4 * random.nextDouble(), z = 4 + 2 * random.nextDouble();
            int a = 1 + random.nextInt(2), b = a + 1;
            out.add(new WalkFit.Pair(a, read(a, x, z, 0.2), b, read(b, x, z, 0.2)));
        }
        return out;
    }

    /** How far off a sensor puts people over the dots it sees, by where it really hangs. */
    static double off(int n, Placement p) {
        return SEES.get(n).stream().mapToDouble(d -> {
            double[] t = TRUE.get(n).sees(DOTS[d][0], DOTS[d][1]), f = p.floor(t[0], t[1]);
            return Math.hypot(f[0] - DOTS[d][0], f[1] - DOTS[d][1]);
        }).average().orElseThrow();
    }

    @Test
    void placesAllThreeFromTheDots() {
        Map<Integer, Placement> p = new WalkFit(dots(), sights(0.08, 0.08), pairs(60), SAID, INNER).fit(Set.of(), -1);
        for (int n : TRUE.keySet()) {
            assertThat(off(n, SAID.get(n))).as("sensor %d before", n).isGreaterThan(0.35);
            assertThat(off(n, p.get(n))).as("sensor %d, %s", n, p.get(n)).isLessThan(0.17);
        }
    }

    @Test
    void sharedMomentsHoldASensorThatSawFewDots() {
        double with = 0, without = 0;
        for (int i = 0; i < 12; i++) {
            List<WalkFit.Sight> few = sights(0.12, 0.1).stream().filter(s -> s.sensor() != 2 || s.dot() == 7 || s.dot() == 3 || s.dot() == 2).toList();
            without += off(2, new WalkFit(dots(), few, List.of(), SAID, INNER).fit(Set.of(), -1).get(2));
            with += off(2, new WalkFit(dots(), few, pairs(60), SAID, INNER).fit(Set.of(), -1).get(2));
        }
        assertThat(with).isLessThan(without);
    }

    @Test
    void aGhostInAnotherSlotAndOneWildDotDoNotPullItOver() {
        List<WalkFit.Sight> all = new ArrayList<>();
        for (WalkFit.Sight s : sights(0.08, 0.08)) {
            all.add(new WalkFit.Sight(s.dot(), s.sensor(), List.of(new double[] {-1.5, 1.2}, s.seen().getFirst())));
        }
        WalkFit.Sight wild = all.stream().filter(s -> s.sensor() == 3).findFirst().orElseThrow();
        all.set(all.indexOf(wild), new WalkFit.Sight(wild.dot(), 3, List.of(new double[] {2.5, 5.5})));
        Map<Integer, Placement> p = new WalkFit(dots(), all, pairs(60), SAID, INNER).fit(Set.of(), -1);
        for (int n : TRUE.keySet()) {
            assertThat(off(n, p.get(n))).as("sensor %d, %s", n, p.get(n)).isLessThan(0.3);
        }
    }

    @Test
    void findsASensorThatWasMovedAcrossTheRoom() {
        Map<Integer, Placement> said = new TreeMap<>(SAID);
        said.put(3, new Placement(3.4, 5.9, 2.4, 200));
        Map<Integer, Placement> p = new WalkFit(dots(), sights(0.08, 0.08), pairs(60), said, INNER).fit(Set.of(), -1);
        assertThat(off(3, p.get(3))).as("%s", p.get(3)).isLessThan(0.3);
        assertThat(off(1, p.get(1))).isLessThan(0.2);
    }

    @Test
    void aDotSomeoneCouldOnlyGetNearCountsLoosely() {
        // Half a metre from the dot, said so or not.
        double exact = 0, near = 0;
        for (int i = 0; i < 8; i++) {
            List<WalkFit.Sight> all = new ArrayList<>(sights(0.05, 0.05));
            all.removeIf(s -> s.dot() == 5);
            all.add(new WalkFit.Sight(5, 1, List.of(read(1, DOTS[5][0] - 0.5, DOTS[5][1] + 0.3, 0.05))));
            exact += off(1, new WalkFit(dots(), all, pairs(60), SAID, INNER).fit(Set.of(), -1).get(1));
            List<WalkFit.Dot> loose = new ArrayList<>(dots());
            loose.set(5, new WalkFit.Dot(DOTS[5][0], DOTS[5][1], WalkFit.Dot.NEAR));
            near += off(1, new WalkFit(loose, all, pairs(60), SAID, INNER).fit(Set.of(), -1).get(1));
        }
        assertThat(near).isLessThan(exact);
    }

    @Test
    void leavesTheOnesToKeepWhereTheyWere() {
        Map<Integer, Placement> p = new WalkFit(dots(), sights(0.08, 0.08), pairs(60), SAID, INNER).fit(Set.of(1), -1);
        assertThat(p.get(1)).isEqualTo(SAID.get(1));
        assertThat(p.get(2)).isNotEqualTo(SAID.get(2));
    }
}
