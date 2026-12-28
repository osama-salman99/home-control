package work.osmosis.homecontrol.energy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.lights.Change;
import work.osmosis.homecontrol.lights.House;
import work.osmosis.homecontrol.lights.Light;
import work.osmosis.homecontrol.lights.LightGateway;
import work.osmosis.homecontrol.lights.Link;
import work.osmosis.homecontrol.lights.Room;

class EnergyTest {

    static Light bulb(String name, String model, Boolean on, Integer brightness, String mode, Boolean online) {
        return new Light(name, "", model, true, true, true, 153, 500, on, brightness, 370, mode, "#ffffff", null, null, online);
    }

    static Light innr(String name, boolean on) {
        return bulb(name, "RB 287 C", on, 254, "color_temp", true);
    }

    /** A kitchen of two Innr bulbs and a Hue in no room. */
    static class Fake implements LightGateway {
        Link link = Link.CONNECTED;
        final Map<String, Light> lights = new LinkedHashMap<>();

        Fake() {
            lights.put("Kitchen 1", innr("Kitchen 1", true));
            lights.put("Kitchen 2", innr("Kitchen 2", false));
            lights.put("Desk", bulb("Desk", "9290038536H", false, 254, "color_temp", true));
        }

        @Override
        public House house() {
            return new House(link, Instant.EPOCH, List.of(new Room("Kitchen", List.of("Kitchen 1", "Kitchen 2"))),
                    new ArrayList<>(lights.values()));
        }

        @Override
        public void send(String name, Change change) {
        }

        @Override
        public void listen(Runnable onChange) {
        }
    }

    // Around midday in the home's time zone, so an hour or two never crosses into the next day.
    Instant now = Instant.parse("2026-10-20T10:00:00Z");

    Energy energy(Fake house, Path file) {
        return new Energy(house, file, 0.27, () -> now);
    }

    void pass(Duration d) {
        now = now.plus(d);
    }

    static double today(Energy.Report r) {
        return r.days().get(r.days().size() - 1).wh();
    }

    @Test
    void theFiguresOfEachModel() {
        assertThat(Wattage.of(bulb("a", "9290038536H", true, 254, "color_temp", true))).isCloseTo(8.1, within(0.01));
        assertThat(Wattage.of(bulb("a", "9290038536H", false, 254, "color_temp", true))).isEqualTo(0.1);
        assertThat(Wattage.of(innr("a", true))).isCloseTo(10.8, within(0.01));
        // Switched off at the wall: nothing at all.
        assertThat(Wattage.of(bulb("a", "RB 287 C", true, 254, "color_temp", false))).isZero();
        // Half brightness draws well under half; a colour draws less than white; a bulb not yet heard is treated as on.
        assertThat(Wattage.of(bulb("a", "RB 287 C", true, 127, "color_temp", true))).isLessThan(5.4);
        assertThat(Wattage.of(bulb("a", "RB 287 C", true, 254, "xy", true))).isLessThan(10.8);
        assertThat(Wattage.of(bulb("a", "someone else's", true, 254, null, null))).isEqualTo(Wattage.UNKNOWN.full());
    }

    @Test
    void addsUpEachBulbsDrawOverTime() {
        Fake house = new Fake();
        Energy e = energy(house, null);
        pass(Duration.ofMinutes(4));
        e.sample();
        pass(Duration.ofMinutes(4));
        e.sample();
        // 8 minutes of: one Innr on (10.8 W), one off (0.4 W), the Hue off (0.1 W).
        assertThat(today(e.report())).isCloseTo((10.8 + 0.4 + 0.1) * 8 / 60, within(0.01));
    }

    @Test
    void aChangeCountsFromWhenItHappened() {
        Fake house = new Fake();
        Energy e = energy(house, null);
        pass(Duration.ofMinutes(3));
        house.lights.put("Kitchen 1", innr("Kitchen 1", false));
        e.sample();
        pass(Duration.ofMinutes(3));
        Energy.Report r = e.report();
        assertThat(today(r)).isCloseTo((10.8 + 0.4 + 0.1) * 3 / 60 + (0.4 + 0.4 + 0.1) * 3 / 60, within(0.01));
        assertThat(r.watts()).isCloseTo(0.9, within(0.01));
    }

    @Test
    void whileTheHouseIsQuietTheBulbsCarryOnAsLastHeard() {
        Fake house = new Fake();
        Energy e = energy(house, null);
        house.link = Link.UNREACHABLE;
        house.lights.clear();
        pass(Duration.ofMinutes(2));
        e.sample();
        assertThat(today(e.report())).isCloseTo(11.3 * 2 / 60, within(0.01));
    }

    @Test
    void timeTheAppWasNotRunningIsNotGuessed() {
        Energy e = energy(new Fake(), null);
        pass(Duration.ofHours(2));
        assertThat(today(e.report())).isZero();
    }

    @Test
    void theTotalsSurviveARestart(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("data/energy.json");
        Fake house = new Fake();
        Energy first = energy(house, file);
        pass(Duration.ofMinutes(5));
        first.stop();
        assertThat(Files.exists(file)).isTrue();

        Energy second = energy(house, file);
        Energy.Report r = second.report();
        assertThat(today(r)).isCloseTo(11.3 * 5 / 60, within(0.01));
        assertThat(r.since()).isEqualTo("2026-10-20");
        assertThat(r.days()).hasSize(1);
    }

    @Test
    void aFileThatCannotBeReadIsKeptAside(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("energy.json");
        Files.writeString(file, "not json");
        Energy e = energy(new Fake(), file);
        assertThat(e.report().since()).isNull();
        try (var listing = Files.list(dir)) {
            assertThat(listing.map(p -> p.getFileName().toString())).anyMatch(n -> n.startsWith("energy.json.bad-"));
        }
    }

    @Test
    void eachRoomsShareAndEveryDaySinceTheFirst() {
        Fake house = new Fake();
        Energy e = energy(house, null);
        pass(Duration.ofMinutes(5));
        e.sample();
        // Two days later: the days between are shown as nothing used.
        pass(Duration.ofDays(2));
        e.sample();
        pass(Duration.ofMinutes(5));
        Energy.Report r = e.report();
        assertThat(r.days()).extracting(Energy.Day::date).containsExactly("2026-10-20", "2026-10-21", "2026-10-22");
        assertThat(r.days().get(1).wh()).isZero();
        assertThat(r.rooms()).extracting(Energy.Share::name).containsExactly("Kitchen", "Desk");
        assertThat(r.rooms().get(0).wh()).isCloseTo(11.2 * 10 / 60, within(0.01));
        assertThat(r.rooms().get(0).watts()).isCloseTo(11.2, within(0.01));
        assertThat(r.rooms().get(1).watts()).isCloseTo(0.1, within(0.01));
    }

    @Test
    void aBulbInNoRoomShowsOnlyWhileItUsesSomethingAndNeverByItsAddress() {
        Fake house = new Fake();
        // One never named (on standby, so it draws a little), one cut at the wall since it was paired.
        house.lights.put("0x0000000000a00001", bulb("0x0000000000a00001", "RB 287 C", false, 254, "color_temp", true));
        house.lights.put("0x0000000000a00003", bulb("0x0000000000a00003", "RB 287 C", false, 254, "color_temp", false));
        Energy e = energy(house, null);
        pass(Duration.ofMinutes(5));
        e.sample();
        pass(Duration.ofMinutes(5));
        assertThat(e.report().rooms()).extracting(Energy.Share::name).containsExactlyInAnyOrder("Kitchen", "Desk", "Unnamed bulb");
    }

    /** Saved once a minute: a crash lost what was used since, and every restart the time it took. */
    @Test
    void nothingIsMissingAfterACrashOrAShortRestart(@TempDir Path dir) {
        Path file = dir.resolve("energy.json");
        Fake house = new Fake();
        Energy first = energy(house, file);
        pass(Duration.ofMinutes(5));
        first.tick();
        // Gone fifty seconds later without a word, back twenty seconds after that, and the house not heard yet.
        pass(Duration.ofSeconds(70));
        house.link = Link.CONNECTING;
        Energy second = energy(house, file);
        house.link = Link.CONNECTED;
        pass(Duration.ofSeconds(50));
        assertThat(today(second.report())).isCloseTo(11.3 * 7 / 60, within(0.01));

        // Handed over, and taken by a copy that had been waiting beside it.
        Energy third = energy(house, file);
        second.release();
        pass(Duration.ofSeconds(60));
        third.take();
        assertThat(today(third.report())).isCloseTo(11.3 * 8 / 60, within(0.01));

        // An hour away says nothing about the lights meanwhile.
        third.release();
        pass(Duration.ofHours(1));
        assertThat(today(energy(house, file).report())).isCloseTo(11.3 * 8 / 60, within(0.01));
    }
}
