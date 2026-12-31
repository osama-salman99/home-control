package work.osmosis.homecontrol.placement;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.home.ExampleHome;
import work.osmosis.homecontrol.sensor.MoreSensors;

/** The nightly look: three pretend sensors in the example home, someone walking about for a few hours each evening. */
class SelfCheckTest {

    /** Where the walk put the sensors, which is where they hang until one is knocked. */
    static final Map<Integer, Placement> WALKED = Map.of(1, new Placement(0.4, 0.4, 2.3, 45, 3),
            2, new Placement(8.6, 0.4, 2.3, 135, -4), 3, new Placement(0.6, 8.6, 2.3, -60, 0));

    @TempDir
    Path dir;

    /** Made once the sensors hang ({@link #hang}): it takes the living room's place from the home as it is then. */
    final Placements placements;
    final Map<Integer, Placement> hangs = new HashMap<>(WALKED);
    final Random random = new Random(11);
    /** 04:00 in the example home's time, three days after the walk. */
    Instant now = Instant.parse("2026-11-05T03:00:00Z");
    /** A second person, who stays at one spot, or null. */
    double[] guest;
    /** What the third sensor holds, frozen, whenever it has nobody within its reach; or null. */
    double[] ghost;
    /** Where the one who walks about stays from the second hour on, or null. */
    double[] stays;

    SelfCheckTest() {
        hang();
        placements = new Placements(new ObjectMapper(), "");
        placements.walked(now.minus(Duration.ofDays(3)).toEpochMilli(), WALKED.get(1), 8, 0.2, Map.of(2, WALKED.get(2), 3, WALKED.get(3)));
    }

    @BeforeEach
    void hang() {
        ExampleHome.hanging(WALKED);
    }

    SelfCheck check() {
        return new SelfCheck(placements, this::recorded, 1, dir.resolve("self-check.json"), () -> now);
    }

    /** Someone home from 18:00 to 21:00 the evening before, wandering through the rooms; nobody otherwise. */
    List<MoreSensors.HomeMoment> recorded(long at, int count, long step) {
        List<MoreSensors.HomeMoment> out = new ArrayList<>();
        long evening = now.minus(Duration.ofHours(10)).toEpochMilli();
        for (int i = 0; i < count; i++) {
            long t = at + i * step;
            double s = (t - evening) / 1000.0;
            List<double[]> people = new ArrayList<>();
            if (s >= 0 && s < 3 * 3600) {
                people.add(stays != null && s >= 3600 ? stays : new double[] {4.5 + 3.5 * Math.sin(s / 97), 4.5 + 3.5 * Math.sin(s / 61 + 1)});
                if (guest != null) {
                    people.add(guest);
                }
            }
            List<MoreSensors.Live> sensors = new ArrayList<>();
            hangs.forEach((n, p) -> {
                List<MoreSensors.Spot> seen = new ArrayList<>();
                for (double[] person : people) {
                    double[] v = p.sees(person[0], person[1]);
                    if (v[1] > 0.3 && Math.hypot(v[0], v[1]) < 7 && Math.abs(Math.atan2(v[0], v[1])) < Math.toRadians(60)) {
                        seen.add(new MoreSensors.Spot(seen.size() + 1, v[0] + random.nextGaussian() * 0.08, v[1] + random.nextGaussian() * 0.08, 0, 0.36));
                    }
                }
                if (ghost != null && n == 3 && seen.stream().allMatch(q -> Math.hypot(q.x(), q.y()) > WalkFit.REACH)) {
                    seen.clear();
                    seen.add(new MoreSensors.Spot(1, ghost[0], ghost[1], 0, 0.36));
                }
                sensors.add(new MoreSensors.Live(n, new MoreSensors.Seen(seen, null, null)));
            });
            out.add(new MoreSensors.HomeMoment(t, sensors));
        }
        return out;
    }

    SelfCheck.Night night(SelfCheck c) {
        now = now.plus(Duration.ofDays(1));
        return c.check();
    }

    static double turned(Placement a, Placement b) {
        return Math.abs(Math.IEEEremainder(a.facing() - b.facing(), 360));
    }

    @Test
    void sensorsThatAgreeAreLeftAlone() {
        SelfCheck c = check();
        SelfCheck.Night n = night(c);
        assertThat(n.moments()).isGreaterThan(SelfCheck.LEAST);
        assertThat(n.all()).as("%s", n).isLessThan(0.25);
        // The second and the third hang too far apart to share anyone within their reach.
        assertThat(n.apart()).containsOnlyKeys("1-2", "1-3");
        assertThat(n.corrected()).isFalse();
        assertThat(placements.current()).isEqualTo(WALKED.get(1));
        assertThat(placements.others()).containsEntry(2, WALKED.get(2));
        assertThat(c.wantsWalk()).isFalse();
        assertThat(c.state().first()).isEqualTo(n.all());
    }

    @Test
    void aSensorKnockedALittleIsBroughtBackOverTheNights() {
        SelfCheck c = check();
        double first = night(c).all();
        // The bedroom's sensor is knocked: turned six degrees and tipped.
        Placement w = WALKED.get(2);
        hangs.put(2, new Placement(w.x(), w.z(), w.height(), w.facing() + 6, w.lean() + 2));
        SelfCheck.Night knocked = night(c);
        assertThat(knocked.all()).as("further apart than after the walk").isGreaterThan(first + 0.05);
        assertThat(knocked.corrected()).isTrue();
        assertThat(turned(placements.others().get(2), w)).as("a step a night").isBetween(1.0, SelfCheck.STEP_TURN + 0.01);
        SelfCheck.Night last = knocked;
        for (int i = 0; i < 5; i++) {
            last = night(c);
        }
        assertThat(last.all()).as("%s", c.state()).isLessThan(first + 0.04);
        assertThat(turned(placements.others().get(2), hangs.get(2))).as("%s", placements.others()).isLessThan(2.5);
        // The others were right and are still about where the walk put them.
        assertThat(turned(placements.current(), WALKED.get(1))).isLessThan(2);
        assertThat(c.wantsWalk()).isFalse();
        assertThat(placements.state().walked()).as("no walk was done").isEqualTo(c.state().walk());
        assertThat(placements.state().recalibrations().getFirst().why()).isIn("nightly self-check", "calibration walk");
    }

    @Test
    void aSensorTurnedFarWantsAWalkAndIsNamed() {
        SelfCheck c = check();
        night(c);
        Placement w = WALKED.get(3);
        hangs.put(3, new Placement(w.x(), w.z(), w.height(), w.facing() + 30, w.lean()));
        night(c);
        assertThat(c.wantsWalk()).as("one bad night could be guests").isFalse();
        for (int i = 0; i < 4 && !c.wantsWalk(); i++) {
            night(c);
        }
        assertThat(c.wantsWalk()).as("%s", c.state()).isTrue();
        assertThat(turned(placements.others().get(3), w)).as("never further than the nights may go").isLessThanOrEqualTo(SelfCheck.FAR_TURN + 0.01);
        assertThat(c.moved()).as("%s", c.state()).containsExactly(3);
        // Kept across a restart, and over once the walk is done.
        assertThat(check().wantsWalk()).isTrue();
        placements.walked(now.toEpochMilli(), null, 0, 0, Map.of(3, hangs.get(3)));
        assertThat(c.wantsWalk()).isFalse();
        assertThat(c.moved()).isEmpty();
        SelfCheck.Night after = night(c);
        assertThat(c.wantsWalk()).isFalse();
        assertThat(after.all()).isLessThan(0.25);
    }

    @Test
    void startsAfreshWhenTheWalkWasFittedAgain() throws Exception {
        // Kept by a release that fitted the walk the first way; the places are of the same walk, fitted anew.
        java.nio.file.Files.writeString(dir.resolve("self-check.json"),
                "{\"walk\": " + placements.state().walked() + ", \"first\": 0.01, \"nights\": [], \"wantsWalk\": true}");
        SelfCheck c = check();
        assertThat(c.state().wantsWalk()).isTrue();
        assertThat(c.wantsWalk()).as("said of the older places").isFalse();
        SelfCheck.Night n = night(c);
        assertThat(c.state().first()).isEqualTo(n.all()).isGreaterThan(0.01);
        assertThat(check().state().of(placements.state())).isTrue();
    }

    @Test
    void twoPeopleInDifferentRoomsAreNotTakenForOne() {
        SelfCheck c = check();
        double alone = night(c).all();
        guest = new double[] {7.5, 2.0};
        SelfCheck.Night n = night(c);
        // Each sensor that holds both holds two people, and says nothing; one that holds only the guest while another
        // holds only the walker puts "the same person" metres apart, and that is left out too.
        assertThat(n.all()).as("%s", n).isLessThan(alone + 0.15);
        assertThat(n.corrected()).isFalse();
        for (int i = 0; i < 3; i++) {
            night(c);
            assertThat(c.wantsWalk()).as("two at home every evening is nothing to walk for: %s", c.state()).isFalse();
        }
    }

    @Test
    void aFrozenGhostBeyondASensorsReachCorrectsNothingAndAsksForNoWalk() {
        SelfCheck c = check();
        double first = night(c).all();
        // Someone stands for two hours where only the other two reach, and it holds a ghost the better part of a metre
        // nearer, close enough to be taken for them.
        stays = new double[] {4.6, 3.0};
        double[] v = WALKED.get(3).sees(stays[0], stays[1]);
        double far = Math.hypot(v[0], v[1]);
        ghost = new double[] {v[0] / far * 6.2, v[1] / far * 6.2};
        for (int i = 0; i < 4; i++) {
            SelfCheck.Night n = night(c);
            assertThat(n.corrected()).as("night %d, %s", i, n).isFalse();
            assertThat(n.all()).as("night %d, %s", i, n).isLessThan(first + 0.05);
        }
        assertThat(c.wantsWalk()).isFalse();
        assertThat(placements.all(1)).isEqualTo(WALKED);
    }

    @Test
    void doesNothingBeforeAWalk() {
        Placements fresh = new Placements(new ObjectMapper(), "");
        SelfCheck c = new SelfCheck(fresh, this::recorded, 1, dir.resolve("none.json"), () -> now);
        assertThat(c.check()).isNull();
        assertThat(c.wantsWalk()).isFalse();
    }
}
