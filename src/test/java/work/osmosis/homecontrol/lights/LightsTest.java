package work.osmosis.homecontrol.lights;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LightsTest {

    /** A house with one room of two bulbs and a bulb in no room. */
    static class Fake implements LightGateway {
        Link link = Link.CONNECTED;
        final List<String> sent = new ArrayList<>();
        final List<Change> changes = new ArrayList<>();

        @Override
        public House house() {
            Light a = light("Kitchen 1"), b = light("Kitchen 2"), c = light("Desk", 154, 455);
            return new House(link, Instant.EPOCH, List.of(new Room("Kitchen", List.of("Kitchen 1", "Kitchen 2"))), List.of(a, b, c));
        }

        static Light light(String name) {
            return light(name, 153, 556);
        }

        static Light light(String name, int warmthMin, int warmthMax) {
            return new Light(name, "", "", true, true, true, warmthMin, warmthMax, false, 100, 370, "color_temp", "#ffffff", null, null, true);
        }

        @Override
        public void send(String name, Change change) {
            sent.add(name);
            changes.add(change);
        }

        @Override
        public void listen(Runnable onChange) {
        }
    }

    static final LightLog.Source PAGE = LightLog.Source.page(null);

    static Lights.Request off(String target, String kind) {
        return new Lights.Request(target, kind, false, null, null, null, null);
    }

    @Test
    void allIsEveryRoomAndEveryBulbInNoRoom() {
        Fake f = new Fake();
        new Lights(f, 30, 10).apply(off("all", "all"), PAGE);
        assertThat(f.sent).containsExactly("Kitchen", "Desk");
    }

    @Test
    void eachRoomGetsTheWarmthItsBulbsCanDo() {
        // Some bulbs go to 556 (1800 K); a fixed 150-500 limit refused that from the page.
        Fake f = new Fake();
        Lights lights = new Lights(f, 30, 10);
        lights.apply(new Lights.Request("Kitchen", "room", null, null, 556, null, null), PAGE);
        lights.apply(new Lights.Request("all", "all", null, null, 556, null, null), PAGE);
        assertThat(f.changes).extracting(Change::warmth).containsExactly(556, 556, 455);
        assertThatThrownBy(() -> lights.apply(new Lights.Request("Kitchen", "room", null, null, 50, null, null), PAGE))
                .isInstanceOf(Lights.Refused.class);
    }

    @Test
    void aColourSceneSpreadsOverTheBulbsStillThere() {
        // Five bulbs, one taken out of its lamp: the palette spreads end to end over the four left.
        List<String> names = List.of("Kitchen 1", "Kitchen 2", "Kitchen 3", "Kitchen 4", "Kitchen 5");
        Fake f = new Fake() {
            @Override
            public House house() {
                List<Light> ls = new ArrayList<>();
                for (String n : names) {
                    Light l = light(n);
                    ls.add(n.equals("Kitchen 3") ? new Light(n, "", "", true, true, true, 153, 556, null, null, null,
                            null, null, null, null, false) : l);
                }
                return new House(Link.CONNECTED, Instant.EPOCH, List.of(new Room("Kitchen", names)), ls);
            }
        };
        Scenes.Scene nebula = Scenes.find("nebula");
        new Lights(f, 30, 10).scene(new Lights.SceneRequest("Kitchen", "room", "nebula"), PAGE);
        assertThat(f.sent).containsExactly("Kitchen 1", "Kitchen 2", "Kitchen 4", "Kitchen 5");
        assertThat(f.changes).extracting(Change::colour).containsExactly(nebula.colourFor(0, 4), nebula.colourFor(1, 4),
                nebula.colourFor(2, 4), nebula.colourFor(3, 4));
        assertThat(f.changes.get(0).colour()).isEqualTo(nebula.colours().get(0));
        assertThat(f.changes.get(3).colour()).isEqualTo(nebula.colours().get(4));
    }

    @Test
    void everyChangeFadesOverHalfASecondAtLeast() {
        // Lights never change abruptly: always over half a second at least.
        Fake f = new Fake();
        Lights lights = new Lights(f, 30, 10);
        lights.apply(off("Kitchen", "room"), PAGE);
        lights.apply(new Lights.Request("Kitchen", "room", true, 120, null, null, 0.0), PAGE);
        lights.apply(new Lights.Request("Kitchen", "room", null, 60, null, null, 2.0), PAGE);
        assertThat(f.changes).extracting(Change::transition).containsExactly(0.5, 0.5, 2.0);
    }

    @Test
    void theEveningsSlowDimIsNotRefused() {
        // Daylight dims the living room over 30 s at the end of the day; a 10 s limit refused it.
        Fake f = new Fake();
        new Lights(f, 30, 10).apply(new Lights.Request("Kitchen", "room", null, 60, null, null, 30.0),
                LightLog.Source.sensorRule("Living room lamps to 50% for the evening"));
        assertThat(f.changes).extracting(Change::transition).containsExactly(30.0);
    }

    @Test
    void nothingGoesOutWhileTheHouseIsAway() {
        Fake f = new Fake();
        f.link = Link.UNREACHABLE;
        assertThatThrownBy(() -> new Lights(f, 30, 10).apply(off("Kitchen", "room"), PAGE))
                .isInstanceOf(Lights.Refused.class);
        assertThat(f.sent).isEmpty();
    }

    @Test
    void aRunawayIsStopped() {
        Fake f = new Fake();
        Lights lights = new Lights(f, 5, 0.001);
        for (int i = 0; i < 5; i++) {
            lights.apply(off("Kitchen", "room"), PAGE);
        }
        assertThatThrownBy(() -> lights.apply(off("Kitchen", "room"), PAGE))
                .isInstanceOfSatisfying(Lights.Refused.class, e -> assertThat(e.tooFast()).isTrue());
        assertThat(f.sent).hasSize(5);
    }

    @Test
    void allCountsEachMessage() {
        Fake f = new Fake();
        Lights lights = new Lights(f, 3, 0.001);
        lights.apply(off("all", "all"), PAGE);
        // Two messages used, one left: another "all" needs two.
        assertThatThrownBy(() -> lights.apply(off("all", "all"), PAGE)).isInstanceOf(Lights.Refused.class);
        assertThat(f.sent).hasSize(2);
    }

    @Test
    void aGuestUsesUpOnlyTheirOwnAllowance() {
        Fake f = new Fake();
        Lights lights = new Lights(f, 3, 0.001);
        LightLog.Source alice = LightLog.Source.page(null, "alice");
        for (int i = 0; i < 3; i++) {
            lights.apply(off("Kitchen", "room"), alice);
        }
        assertThatThrownBy(() -> lights.apply(off("Kitchen", "room"), alice))
                .isInstanceOfSatisfying(Lights.Refused.class, e -> assertThat(e.tooFast()).isTrue());
        // The owner, the sensor rule and another guest are not held up by her.
        lights.apply(off("Kitchen", "room"), PAGE);
        lights.apply(off("Kitchen", "room"), LightLog.Source.sensorRule("nobody seen"));
        LightLog.Source bob = LightLog.Source.page(null, "bob");
        for (int i = 0; i < 3; i++) {
            lights.apply(off("Kitchen", "room"), bob);
        }
        assertThat(f.sent).hasSize(3 + 2 + 3);
    }

    @Test
    void theOwnerAndTheRulesStillShareOneAllowance() {
        Fake f = new Fake();
        Lights lights = new Lights(f, 3, 0.001);
        lights.apply(off("Kitchen", "room"), PAGE);
        lights.apply(off("Kitchen", "room"), LightLog.Source.sensorRule("evening"));
        lights.apply(off("Kitchen", "room"), PAGE);
        assertThatThrownBy(() -> lights.apply(off("Kitchen", "room"), LightLog.Source.sensorRule("nobody seen")))
                .isInstanceOfSatisfying(Lights.Refused.class, e -> assertThat(e.tooFast()).isTrue());
        // A guest's allowance is their own, so it is still whole.
        lights.apply(off("Kitchen", "room"), LightLog.Source.page(null, "alice"));
        assertThat(f.sent).hasSize(4);
    }

    /**
     * A kitchen of five colour bulbs on slow links: each message waits in {@code queue} until the test lets it land,
     * in whatever order the test picks, as weak links do.
     */
    static class SlowKitchen implements LightGateway {
        static final List<String> NAMES = List.of("Kitchen 1", "Kitchen 2", "Kitchen 3", "Kitchen 4", "Kitchen 5");
        final Map<String, Light> bulbs = new LinkedHashMap<>();
        final List<Map.Entry<String, Change>> queue = new ArrayList<>();

        SlowKitchen() {
            for (String n : NAMES) {
                bulbs.put(n, new Light(n, "", "", true, true, true, 153, 556, true, 254, 233, "color_temp", "#ffffff",
                        null, null, true));
            }
        }

        @Override
        public House house() {
            return new House(Link.CONNECTED, Instant.EPOCH, List.of(new Room("Kitchen", NAMES)), List.copyOf(bulbs.values()));
        }

        @Override
        public void send(String name, Change change) {
            queue.add(Map.entry(name, change));
        }

        @Override
        public void listen(Runnable onChange) {
        }

        /** Lets the {@code i}th message still on its way land. */
        void land(int i) {
            Map.Entry<String, Change> m = queue.remove(i);
            for (String n : m.getKey().equals("Kitchen") ? NAMES : List.of(m.getKey())) {
                Light l = bulbs.get(n);
                Change c = m.getValue();
                boolean on = c.on() != null ? c.on() : l.on();
                int level = c.brightness() != null ? c.brightness() : l.brightness();
                String mode = c.colour() != null ? "xy" : c.warmth() != null ? "color_temp" : l.mode();
                double[] xy = c.colour() != null ? Colours.toBulb(c.colour(), Colours.gamut("")) : new double[]{0, 0};
                bulbs.put(n, new Light(n, "", "", true, true, true, 153, 556, on, level,
                        c.warmth() != null ? c.warmth() : l.warmth(), mode, "#ffffff",
                        c.colour() != null ? (Double) xy[0] : "xy".equals(mode) ? l.x() : null,
                        c.colour() != null ? (Double) xy[1] : "xy".equals(mode) ? l.y() : null, true));
            }
        }

        void landAll() {
            while (!queue.isEmpty()) {
                land(0);
            }
        }

        String showing() {
            return Scenes.showing(house(), NAMES);
        }
    }

    @Test
    void theLastThemePickedWinsOverColoursStillOnTheirWay() {
        // Tropical twilight, then Relax a second later. Tropical goes bulb by bulb and is still on its way to four
        // bulbs when Relax reaches the whole room in one message; without this they land after it, and the room is
        // left on a mix of both.
        SlowKitchen k = new SlowKitchen();
        Lights lights = new Lights(k, 30, 10);
        long t = System.currentTimeMillis();
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "tropical"), PAGE);
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "relax"), PAGE);
        assertThat(k.queue).extracting(Map.Entry::getKey).containsExactly("Kitchen 1", "Kitchen 2", "Kitchen 3",
                "Kitchen 4", "Kitchen 5", "Kitchen");
        k.land(0);
        k.land(4);
        k.landAll();
        assertThat(k.showing()).isNull();

        // Too soon to tell what is still on its way: nothing goes out again.
        assertThat(lights.settle(t + 2000)).isEmpty();
        assertThat(lights.settle(t + 5000)).containsExactlyInAnyOrder("Kitchen 2", "Kitchen 3", "Kitchen 4", "Kitchen 5");
        k.landAll();
        assertThat(k.showing()).isEqualTo("relax");
        // Every bulb shows it now, so nothing more goes out.
        assertThat(lights.settle(t + 9000)).isEmpty();
    }

    /** What was told counts from that moment on, whatever the bulbs said before; once they answered, they are as they say. */
    @Test
    void theHouseIsAsItWasLastTold() {
        SlowKitchen k = new SlowKitchen();
        long[] now = {1_000_000};
        Lights lights = new Lights(k, 30, 10).by(() -> now[0]);
        lights.apply(off("Kitchen", "room"), PAGE);
        assertThat(lights.house().lights()).as("not a word from them yet").allMatch(l -> !l.on());
        assertThat(lights.view().lights()).allMatch(l -> !l.on());
        lights.apply(new Lights.Request("Kitchen", "room", true, 60, null, null, null), PAGE);
        assertThat(lights.house().lights()).allMatch(l -> l.on() && l.brightness() == 60);
        k.landAll();
        assertThat(lights.house().lights()).allMatch(l -> l.on() && l.brightness() == 60);
        // They answered: switched off at the wall the next moment, they are off.
        k.send("Kitchen", new Change(false, null, null, null, 0.5));
        k.landAll();
        assertThat(lights.house().lights()).allMatch(l -> !l.on());
        // One that never answers is as it says once it has had its time.
        lights.apply(new Lights.Request("Kitchen", "room", true, 60, null, null, null), PAGE);
        k.queue.clear();
        assertThat(lights.house().lights()).allMatch(l -> l.on());
        now[0] += 500 + Lights.SETTLE_UNTIL + 1;
        assertThat(lights.house().lights()).allMatch(l -> !l.on());
    }

    @Test
    void aBulbThatNeverTakesItIsToldTwiceMoreThenLeftAlone() {
        SlowKitchen k = new SlowKitchen();
        Lights lights = new Lights(k, 30, 10);
        long t = System.currentTimeMillis();
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "blossom"), PAGE);
        k.queue.removeIf(m -> m.getKey().equals("Kitchen 3"));
        k.landAll();
        assertThat(lights.settle(t + 4600)).containsExactly("Kitchen 3");
        assertThat(lights.settle(t + 5600)).isEmpty();
        assertThat(lights.settle(t + 7600)).containsExactly("Kitchen 3");
        assertThat(lights.settle(t + 10_400)).isEmpty();
        assertThat(k.queue).hasSize(2).allSatisfy(m -> assertThat(m.getValue().colour())
                .isEqualTo(Scenes.find("blossom").colourFor(2, 5)));
    }

    @Test
    void aSlowFadeIsLeftToFinish() {
        // The evening's dim takes half a minute: halfway through, the bulbs are not yet where they are going.
        SlowKitchen k = new SlowKitchen();
        Lights lights = new Lights(k, 30, 10);
        long t = System.currentTimeMillis();
        lights.apply(new Lights.Request("Kitchen", "room", null, 60, null, null, 30.0), LightLog.Source.sensorRule("evening"));
        k.queue.clear();
        assertThat(lights.settle(t + 15_000)).isEmpty();
        assertThat(lights.settle(t + 34_600)).containsExactlyInAnyOrderElementsOf(SlowKitchen.NAMES);
    }

    @Test
    void aChangeFromASwitchLaterOnIsNotFought() {
        SlowKitchen k = new SlowKitchen();
        Lights lights = new Lights(k, 30, 10);
        long t = System.currentTimeMillis();
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "relax"), PAGE);
        k.landAll();
        k.send("Kitchen", new Change(false, null, null, null, 0.5));
        k.landAll();
        assertThat(lights.settle(t + 11_000)).isEmpty();
    }

    @Test
    void aBulbLitAgainByALateOrderRightAfterTheRoomWentOffIsToldOffAtOnce() {
        // The room is switched off; an older order still on its way to Light 3 lands after it and lights it again.
        // It used to be told off again only four seconds on; now one second after the fade.
        SlowKitchen k = new SlowKitchen();
        Lights lights = new Lights(k, 30, 10);
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "relax"), PAGE);
        k.landAll();
        long t = System.currentTimeMillis();
        lights.apply(off("Kitchen", "room"), PAGE);
        k.landAll();
        k.send("Kitchen 3", new Change(true, null, null, null, 0.5));
        k.landAll();
        assertThat(lights.settle(t + 1700)).containsExactly("Kitchen 3");
        assertThat(k.queue).singleElement().satisfies(m -> assertThat(m.getValue().on()).isFalse());
    }

    @Test
    void aBulbTheGatewayHoldsOrdersForIsNotToldAgain() {
        // Its newest order goes from the gateway once it answers; telling it again only adds to its pile.
        SlowKitchen k = new SlowKitchen() {
            @Override
            public boolean busy(String name) {
                return name.equals("Kitchen 3");
            }
        };
        Lights lights = new Lights(k, 30, 10);
        long t = System.currentTimeMillis();
        lights.scene(new Lights.SceneRequest("Kitchen", "room", "blossom"), PAGE);
        k.queue.removeIf(m -> m.getKey().equals("Kitchen 3"));
        k.landAll();
        assertThat(lights.settle(t + 4600)).isEmpty();
        assertThat(lights.settle(t + 7600)).isEmpty();
    }

    /** The room goes off as one message, and a bulb that missed it is told again: also by the copy that takes over. */
    @Test
    void aBulbThatMissedAnOrderIsToldAgainByTheNextCopy(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        SlowKitchen k = new SlowKitchen();
        String file = dir.resolve("state.json").toString();
        Lights old = new Lights(k, 30, 10);
        old.setStateFile(file);
        long t = System.currentTimeMillis();
        old.scene(new Lights.SceneRequest("Kitchen", "room", "blossom"), PAGE);
        k.queue.removeIf(m -> m.getKey().equals("Kitchen 3"));
        k.landAll();
        old.release();
        Lights next = new Lights(k, 30, 10);
        next.setStateFile(file);
        next.take();
        assertThat(old.settle(t + 4600)).isEmpty();
        assertThat(next.settle(t + 4600)).containsExactly("Kitchen 3");
        k.landAll();
        assertThat(next.settle(t + 8000)).isEmpty();
    }

    /**
     * The app stopped with no other copy beside it (a crash, a reboot): the one that starts next reads what the lights
     * should be by itself, with nobody handing it the house, and goes on telling the bulb that missed its order.
     */
    @Test
    void aCopyThatStartsAloneGoesOnFromTheState(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        SlowKitchen k = new SlowKitchen();
        String file = dir.resolve("state.json").toString();
        Lights old = new Lights(k, 30, 10);
        old.setStateFile(file);
        long t = System.currentTimeMillis();
        old.scene(new Lights.SceneRequest("Kitchen", "room", "blossom"), PAGE);
        k.queue.removeIf(m -> m.getKey().equals("Kitchen 3"));
        k.landAll();
        // Gone, without a word.
        Lights next = new Lights(k, 30, 10);
        next.setStateFile(file);
        assertThat(next.settle(t + 4600)).containsExactly("Kitchen 3");
        k.landAll();
        assertThat(next.settle(t + 8000)).isEmpty();
    }

    /** A copy that starts while another has the house changes nothing in that copy's file, until it takes the house. */
    @Test
    void aCopyThatWaitsLeavesTheStateFileAlone(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path file = dir.resolve("state.json");
        Lights has = new Lights(new SlowKitchen(), 30, 10);
        has.setStateFile(file.toString());
        has.apply(off("Kitchen 1", "light"), PAGE);
        String kept = java.nio.file.Files.readString(file);
        assertThat(kept).contains("Kitchen 1");

        work.osmosis.homecontrol.handover.Standby standby = org.mockito.Mockito.mock(work.osmosis.homecontrol.handover.Standby.class);
        org.mockito.Mockito.when(standby.active()).thenReturn(false);
        Lights waits = new Lights(new SlowKitchen(), 30, 10);
        waits.setStandby(standby);
        waits.setStateFile(file.toString());
        waits.apply(off("Kitchen 2", "light"), PAGE);
        assertThat(java.nio.file.Files.readString(file)).isEqualTo(kept);

        // Its own once it takes the house: it goes on from the file, and writes it.
        waits.take();
        waits.apply(off("Kitchen 2", "light"), PAGE);
        assertThat(java.nio.file.Files.readString(file)).contains("Kitchen 1").contains("Kitchen 2");
    }

    /**
     * A copy that waits has not taken the State: it tells no bulb anything again, whichever way round it was given the
     * file and told it waits. (With made-up lights, which are always there, a waiting copy sent its own bulbs the
     * other copy's last orders.)
     */
    @Test
    void aCopyThatWaitsSendsNothingFromTheState(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        SlowKitchen k = new SlowKitchen();
        String file = dir.resolve("state.json").toString();
        Lights has = new Lights(k, 30, 10);
        has.setStateFile(file);
        long t = System.currentTimeMillis();
        has.scene(new Lights.SceneRequest("Kitchen", "room", "blossom"), PAGE);
        k.queue.removeIf(m -> m.getKey().equals("Kitchen 3"));
        k.landAll();
        work.osmosis.homecontrol.handover.Standby standby = org.mockito.Mockito.mock(work.osmosis.homecontrol.handover.Standby.class);
        org.mockito.Mockito.when(standby.active()).thenReturn(false);

        Lights waits = new Lights(k, 30, 10);
        waits.setStateFile(file);
        waits.setStandby(standby);
        assertThat(waits.settle(t + 4600)).isEmpty();
        Lights other = new Lights(k, 30, 10);
        other.setStandby(standby);
        other.setStateFile(file);
        assertThat(other.settle(t + 4600)).isEmpty();

        // Until it takes the house.
        other.take();
        assertThat(other.settle(t + 4600)).containsExactly("Kitchen 3");
    }

    /**
     * Switched off and, a moment later, its dimmer dragged: the level lights the bulb again, as the page means it to.
     * The off from before used to count still, so the bulb was told off again a second later.
     */
    @Test
    void aLevelRightAfterAnOffIsNotUndone() {
        SlowKitchen k = new SlowKitchen();
        Lights lights = new Lights(k, 30, 10);
        long t = System.currentTimeMillis();
        lights.apply(off("Kitchen 1", "light"), PAGE);
        k.landAll();
        lights.apply(new Lights.Request("Kitchen 1", "light", null, 120, null, null, null), PAGE);
        // The bulb comes on with the level, as bulbs do.
        k.queue.clear();
        k.queue.add(Map.entry("Kitchen 1", new Change(true, 120, null, null, 0.5)));
        k.landAll();
        assertThat(lights.settle(t + 1700)).isEmpty();
        assertThat(lights.settle(t + 5000)).isEmpty();
        assertThat(k.queue).isEmpty();
    }

    /** Two changes decided at the same moment, from two threads: the bulbs are sent them in the order they were decided. */
    @Test
    void ordersGoOutInTheOrderTheyWereDecided() throws Exception {
        List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
        LightState state = new LightState();
        state.listen(step -> {
            String name = step.orders().keySet().iterator().next();
            order.add("decided " + name + " " + state.of(name).brightness());
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            order.add("sent " + name + " " + step.orders().get(name).brightness());
        });
        Thread a = new Thread(() -> state.change(Map.of("Desk", new Change(null, 10, null, null, 0.5)), List::of, 1000));
        Thread b = new Thread(() -> state.change(Map.of("Desk", new Change(null, 20, null, null, 0.5)), List::of, 1000));
        a.start();
        b.start();
        a.join();
        b.join();
        assertThat(order).hasSize(4);
        // Whichever came first was sent before the other was decided, and the last one sent is what the State holds.
        assertThat(order.get(0)).startsWith("decided");
        assertThat(order.get(1)).isEqualTo(order.get(0).replace("decided", "sent"));
        assertThat(order.get(3)).isEqualTo("sent Desk " + state.of("Desk").brightness());
    }

}
