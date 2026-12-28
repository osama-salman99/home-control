package work.osmosis.homecontrol.laundry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.lights.MqttGateway;
import work.osmosis.homecontrol.notify.Ntfy;
import work.osmosis.homecontrol.notify.WebPush;

class LaundryTest {

    static Machine read(String json) {
        return Machine.parse("washer", json.getBytes(StandardCharsets.UTF_8), 1_000_000L);
    }

    static class Fake implements LaundryGateway {
        final Map<String, Machine> machines = new LinkedHashMap<>();
        final List<String> sent = new ArrayList<>();
        Runnable listener = () -> { };

        @Override
        public List<Machine> machines() {
            return List.copyOf(machines.values());
        }

        @Override
        public void tellMachine(String id, String json) {
            sent.add(id + " " + json);
        }

        @Override
        public void listenLaundry(Runnable onChange) {
            listener = onChange;
        }

        void report(String id, String state, boolean remoteStart) {
            machines.put(id, new Machine(id, true, state, null, null, null, remoteStart, null, null));
            listener.run();
        }

        /** A full report, as the bridge words it. */
        void say(String id, String json) {
            machines.put(id, Machine.parse(id, json.getBytes(StandardCharsets.UTF_8), 1_000_000L));
            listener.run();
        }

        void lost(String id) {
            machines.put(id, Machine.unreachable(id));
            listener.run();
        }
    }

    private static Laundry laundry(Fake f, WebPush push, Ntfy ntfy) {
        Laundry l = new Laundry(f, push, ntfy);
        l.start();
        return l;
    }

    @Test
    void readsTheBridgesReport() {
        Machine m = read("{\"available\":true,\"state\":\"running\",\"phase\":\"rinse\",\"program\":\"Eco 40-60\","
                + "\"minutesLeft\":42,\"remoteStart\":true,\"error\":null}");
        assertThat(m).isEqualTo(new Machine("washer", true, "running", "rinse", "Eco 40-60", 42, true, null,
                1_000_000L + 42 * 60_000L));
        assertThat(m.busy()).isTrue();
        // The bridge's last will, said by the hub when the Pi goes away, and anything unreadable.
        assertThat(read("{\"available\":false}")).isEqualTo(Machine.unreachable("washer"));
        assertThat(read("not json").available()).isFalse();
        // A state it doesn't know is taken as on and idle; a silly time left is held to a day; no countdown when idle.
        Machine odd = read("{\"available\":true,\"state\":\"exploding\",\"minutesLeft\":99999}");
        assertThat(odd.state()).isEqualTo("ready");
        assertThat(odd.minutesLeft()).isEqualTo(24 * 60);
        assertThat(odd.finishAt()).isNull();
        assertThat(odd.busy()).isFalse();
    }

    @Test
    void aWashsEndIsNotSentToThePhone() {
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        laundry(f, push, mock(Ntfy.class));

        f.report("washer", "running", false);
        f.report("washer", "paused", false);
        f.report("washer", "running", false);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        f.report("washer", "finished", false);
        f.report("washer", "finished", false);
        // A program ending, even one whose Rinse+Spin could not follow (Smart Control was off), shows in the app only.
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aFinishedMachineHeardAtStartIsNotNews() {
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        laundry(f, push, mock(Ntfy.class));
        f.report("dryer", "finished", false);
        f.report("dryer", "ready", false);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aCycleThatFinishedWhileThePiWasAwayStillCounts() {
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        Ntfy ntfy = mock(Ntfy.class);
        laundry(f, push, ntfy);
        f.report("dryer", "running", false);
        f.lost("dryer");
        f.report("dryer", "finished", false);
        // The filter wants a clean. No phone signed up for pushes: the alert goes out by ntfy instead.
        verify(push).send("Dryer: clean the filter", "Rinse the lint filter before the next load.", "/", "laundry-filter");
        // ntfy topics can be read by anyone who guesses the name: only a plain pointer to the app goes there.
        verify(ntfy).send(eq("Home Control"), eq("Open the app to see an alert."), anyString());
    }

    @Test
    void sendsOnlyStartPauseOrStopAndOnlyWhenItMakesSense() {
        Fake f = new Fake();
        Laundry l = laundry(f, mock(WebPush.class), mock(Ntfy.class));
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("start"))).isInstanceOf(IllegalStateException.class);

        f.report("washer", "ready", false);
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("start")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("Smart Control");
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("pause"))).isInstanceOf(Laundry.Refused.class);
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("stop"))).isInstanceOf(Laundry.Refused.class);
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("start\",\"x\":\"")))
                .isInstanceOf(Laundry.Refused.class);
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request(null))).isInstanceOf(Laundry.Refused.class);
        assertThatThrownBy(() -> l.apply("../speaker", new Laundry.Request("stop"))).isInstanceOf(IllegalStateException.class);

        f.report("washer", "ready", true);
        l.apply("washer", new Laundry.Request("start"));
        f.report("washer", "running", true);
        l.apply("washer", new Laundry.Request("pause"));
        f.report("washer", "paused", true);
        l.apply("washer", new Laundry.Request("stop"));
        assertThat(f.sent).containsExactly("washer {\"action\":\"start\"}", "washer {\"action\":\"pause\"}",
                "washer {\"action\":\"stop\"}");
    }

    private static final String WASHER = "\"course\":\"Table_02_Course_1B\",\"progress\":24,\"kidsLock\":false,"
            + "\"options\":[\"SeamlessControl_Disable\",\"LaundryOutTime_0\",\"BubbleSoak_Off\",\"PreWashSetting_Off\","
            + "\"IntensiveSetting_On\",\"DrumCleanProposal_40\",\"WashingTimes_3\"],\"sound\":\"Volume_High\","
            + "\"melody\":\"FinishSound_3\","
            + "\"settings\":{\"waterTemperature\":\"90\",\"supportedWaterTemperature\":[\"None\",\"Cold\",\"20\",\"30\",\"40\",\"60\",\"90\"],"
            + "\"spinLevel\":\"1200\",\"supportedSpinLevel\":[\"RinseHold\",\"NoSpin\",\"400\",\"800\",\"1000\",\"1200\",\"1400\"],"
            + "\"rinseCycles\":\"3\",\"supportedRinseCycles\":[\"0\",\"1\",\"2\",\"3\",\"4\",\"5\"]}";

    private static String washer(String state, boolean smartControl, int wh, int millilitres) {
        return "{\"available\":true,\"state\":\"" + state + "\",\"remoteStart\":" + smartControl + ",\"energyWh\":" + wh
                + ",\"water\":" + millilitres + "," + WASHER + "}";
    }

    @Test
    void readsWhatTheMachineSaysAboutItsProgram() {
        Machine m = read(washer("running", false, 2000, 82700));
        assertThat(m.detail().course()).isEqualTo("1B");
        assertThat(m.detail().progress()).isEqualTo(24);
        assertThat(m.detail().energyWh()).isEqualTo(2000);
        // The machine counts water in thousandths of a litre.
        assertThat(m.detail().waterLitres()).isEqualTo(83);
        // "None" is never a choice to offer.
        assertThat(m.setting("temperature")).isEqualTo(new Machine.Setting("temperature", "90",
                List.of("Cold", "20", "30", "40", "60", "90")));
        assertThat(m.setting("rinses").value()).isEqualTo("3");
        assertThat(m.setting("dryLevel")).isNull();
        // A bridge that sends none of this (an older one) leaves the details out.
        assertThat(read("{\"available\":true,\"state\":\"ready\"}").detail()).isNull();
    }

    @Test
    void namesTheProgramAndListsTheOnesToPick() {
        Fake f = new Fake();
        Laundry l = laundry(f, mock(WebPush.class), mock(Ntfy.class));
        f.say("washer", washer("ready", false, 0, 0));
        Machine m = l.machines().get(0);
        assertThat(m.program()).isEqualTo("Cotton");
        assertThat(m.programs()).extracting(Programs.Program::name).contains("Eco 40-60", "Cotton", "Quick Wash 15'");
        f.say("dryer", "{\"available\":true,\"state\":\"ready\",\"course\":\"Table_03_Course_51\"}");
        assertThat(l.machines().get(1).program()).isEqualTo("Eco Cotton");
        // A code nobody has named stays without a name rather than getting a wrong one.
        f.say("dryer", "{\"available\":true,\"state\":\"ready\",\"course\":\"Table_03_Course_ZZ\"}");
        assertThat(l.machines().get(1).program()).isNull();
    }

    @Test
    void putsAProgramOrASettingOnOnlyBetweenCycles() {
        Fake f = new Fake();
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Laundry l = new Laundry(f, mock(WebPush.class), mock(Ntfy.class), null, () -> now[0]);
        l.start();
        f.say("washer", washer("running", true, 0, 0));
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("program", "1C", null, null)))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("middle of a cycle");
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("set", null, "temperature", "40")))
                .isInstanceOf(Laundry.Refused.class);
        f.say("washer", washer("off", false, 0, 0));
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("program", "1C", null, null)))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("Switch the washer on");

        // Between cycles it needs no Smart Control: the machine takes a program and its settings as from its own dial.
        f.say("washer", washer("ready", false, 0, 0));
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("program", "51", null, null)))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("no such program");
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("program", "1C\"]},\"x\":{\"y\":[\"", null, null)))
                .isInstanceOf(Laundry.Refused.class);
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("set", null, "dryLevel", "More")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("no such setting");
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("set", null, "temperature", "95")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("can't be set to that");
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("set", null, "temperature", "None")))
                .isInstanceOf(Laundry.Refused.class);
        l.apply("washer", new Laundry.Request("program", "1C", null, null));
        l.apply("washer", new Laundry.Request("set", null, "temperature", "40"));
        l.apply("washer", new Laundry.Request("set", null, "spin", "NoSpin"));
        // One thing at a time, a few seconds apart: the machine needs a moment with each.
        assertThat(f.sent).hasSize(1);
        l.next("washer", true);
        assertThat(f.sent).hasSize(1);
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        l.next("washer", true);
        assertThat(f.sent).hasSize(2);
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        l.next("washer", true);
        l.next("washer", true);
        assertThat(f.sent).containsExactly(
                "washer {\"action\":\"set\",\"path\":\"course/vs/0\",\"body\":{\"x.com.samsung.da.options\":[\"Course_1C\"]}}",
                "washer {\"action\":\"set\",\"path\":\"washer/vs/0\",\"body\":{\"x.com.samsung.da.waterTemperature\":\"40\"}}",
                "washer {\"action\":\"set\",\"path\":\"washer/vs/0\",\"body\":{\"x.com.samsung.da.spinLevel\":\"NoSpin\"}}");
    }

    @Test
    void pauseAndStopNeedSmartControlToo() {
        Fake f = new Fake();
        Laundry l = laundry(f, mock(WebPush.class), mock(Ntfy.class));
        f.report("washer", "running", false);
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("pause")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("Smart Control");
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("stop")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("Smart Control");
        assertThat(f.sent).isEmpty();
    }

    @Test
    void keepsWhatACycleUsedAndRemembersItAcrossARestart(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("laundry.json");
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        Laundry l = new Laundry(f, push, mock(Ntfy.class), file, () -> now[0]);
        l.start();

        f.say("washer", washer("ready", false, 1500, 82_700));
        assertThat(l.machines().get(0).cycle()).isNull();
        f.say("washer", washer("running", false, 1500, 82_700));
        now[0] = now[0].plusSeconds(3600);
        f.say("washer", washer("running", false, 2300, 120_200));
        assertThat(l.machines().get(0).cycle()).isEqualTo(new Machine.Cycle(
                Instant.parse("2026-12-06T14:00:00Z").toEpochMilli(), null, 800, 37));
        assertThat(Files.readString(file)).contains("\"startWh\":1500");

        // A new copy of the app, started in the middle of the cycle: it knows the cycle began, so its end still
        // counts, with what it used.
        Fake f2 = new Fake();
        Laundry l2 = new Laundry(f2, push, mock(Ntfy.class), file, () -> now[0]);
        l2.start();
        f2.say("washer", washer("finished", false, 2500, 130_200));
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        Machine.Cycle done = l2.machines().get(0).cycle();
        assertThat(done.endedAt()).isEqualTo(now[0].toEpochMilli());
        assertThat(done.energyWh()).isEqualTo(1000);
        assertThat(done.waterLitres()).isEqualTo(47);

        // A cycle that was already under way when the app first looked has no start to count from.
        Fake f3 = new Fake();
        Laundry l3 = new Laundry(f3, push, mock(Ntfy.class), dir.resolve("other.json"), () -> now[0]);
        l3.start();
        f3.say("washer", washer("running", false, 2000, 100_000));
        assertThat(l3.machines().get(0).cycle()).isNull();
    }

    /** A washer's report with a program of its own choosing and Smart Control on or off. */
    private static String wash(String state, String course, boolean smartControl) {
        return "{\"available\":true,\"state\":\"" + state + "\",\"remoteStart\":" + smartControl
                + ",\"course\":\"Table_02_Course_" + course + "\"}";
    }

    private static Machine.Care care(Laundry l, int at) {
        return l.machines().get(at).care();
    }

    @Test
    void aWasherThatSwitchesItselfOffInItsLastMinuteHasFinished(@TempDir Path dir) {
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        Laundry l = new Laundry(f, push, mock(Ntfy.class), dir.resolve("laundry.json"), Instant::now);
        l.start();
        l.apply("washer", new Laundry.Request("rinseAfter", null, null, "off"));

        // As a real washer does: one minute left, then straight to off.
        f.say("washer", "{\"available\":true,\"state\":\"running\",\"minutesLeft\":20,\"course\":\"Table_02_Course_1B\"}");
        f.say("washer", "{\"available\":true,\"state\":\"running\",\"minutesLeft\":1,\"course\":\"Table_02_Course_1B\"}");
        f.say("washer", "{\"available\":true,\"state\":\"off\",\"minutesLeft\":163,\"course\":\"Table_02_Course_1C\"}");
        assertThat(care(l, 0).total()).isEqualTo(1);

        // Switched off by hand half way through: not a finished wash.
        f.say("washer", "{\"available\":true,\"state\":\"running\",\"minutesLeft\":60,\"course\":\"Table_02_Course_1B\"}");
        f.say("washer", "{\"available\":true,\"state\":\"off\",\"minutesLeft\":163,\"course\":\"Table_02_Course_1B\"}");
        assertThat(care(l, 0).total()).isEqualTo(1);
    }

    /** A report as the bridge words the last stretch of a cycle: the stage, the minutes left and how far it is. */
    private static String stretch(String state, String phase, int left, int progress, String course, boolean smartControl) {
        return "{\"available\":true,\"state\":\"" + state + "\",\"phase\":" + (phase == null ? "null" : "\"" + phase + "\"")
                + ",\"minutesLeft\":" + left + ",\"progress\":" + progress + ",\"remoteStart\":" + smartControl
                + ",\"course\":\"Table_02_Course_" + course + "\"}";
    }

    @Test
    void aMachineThatSitsAtTheEndOfItsCycleStillCallingItselfRunningHasFinished(@TempDir Path dir) {
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        Laundry l = new Laundry(f, push, mock(Ntfy.class), dir.resolve("laundry.json"), Instant::now);
        l.start();

        // As a real washer does: its Rinse+Spin ran out, and until its door was opened, for over half an hour, it
        // went on saying "running, one minute left", at 100% and with no stage.
        f.say("washer", stretch("running", "spin", 1, 98, "08", true));
        assertThat(l.machines().get(0).state()).isEqualTo("running");
        f.say("washer", stretch("running", null, 1, 100, "08", true));
        Machine shown = l.machines().get(0);
        assertThat(shown.state()).isEqualTo("finished");
        assertThat(shown.minutesLeft()).isNull();
        assertThat(shown.finishAt()).isNull();
        assertThat(care(l, 0).total()).isEqualTo(1);
        // It has not let go of its cycle: it can't be started or set until it does.
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("start")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("still wrapping up");
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("set", null, "spin", "800")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("still wrapping up");
        assertThat(f.sent).isEmpty();
        // The same words again, even with the percentage gone back, and then the door: still that one cycle.
        f.say("washer", stretch("running", null, 1, 100, "08", true));
        f.say("washer", stretch("running", null, 1, 1, "08", true));
        assertThat(l.machines().get(0).state()).isEqualTo("finished");
        f.say("washer", stretch("off", null, 163, 1, "1C", false));
        assertThat(care(l, 0).total()).isEqualTo(1);
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());

        // The dryer did the same at 21:00, after cooling.
        f.say("dryer", stretch("running", "cool", 1, 100, "51", true));
        assertThat(l.machines().get(1).state()).isEqualTo("running");
        f.say("dryer", stretch("running", null, 1, 100, "51", true));
        assertThat(l.machines().get(1).state()).isEqualTo("finished");
        assertThat(care(l, 1)).isEqualTo(new Machine.Care(null, null, true, 1));
        verify(push, times(1)).send("Dryer: clean the filter", "Rinse the lint filter before the next load.", "/", "laundry-filter");

        // A cycle started right after one that ran out still carries the old 100% for a moment: it is running.
        f.say("washer", stretch("running", null, 20, 100, "08", true));
        assertThat(l.machines().get(0).state()).isEqualTo("running");
        assertThat(l.machines().get(0).minutesLeft()).isEqualTo(20);
    }

    @Test
    void aDryerInItsWrinklePreventHasFinishedAndSaysSo(@TempDir Path dir) {
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        Laundry l = new Laundry(f, push, mock(Ntfy.class), dir.resolve("laundry.json"), Instant::now);
        l.start();

        // As the real dryer did on 2026-12-12: cooling, then "Finish" still calling itself running, then its loose words
        // say Wrinkle Prevent has begun.
        f.say("dryer", "{\"available\":true,\"state\":\"running\",\"phase\":\"cool\",\"minutesLeft\":1,\"progress\":100,"
                + "\"course\":\"Table_03_Course_1F\",\"options\":[\"WrinklePreventRunning_Off\"]}");
        assertThat(l.machines().get(0).detail().wrinklePrevent()).isFalse();
        f.say("dryer", "{\"available\":true,\"state\":\"running\",\"phase\":null,\"minutesLeft\":5,\"progress\":40,"
                + "\"course\":\"Table_03_Course_1F\",\"options\":[\"WrinklePreventRunning_On\"]}");
        Machine shown = l.machines().get(0);
        // Ended, whatever its clock and percentage say, and the page is told it is tumbling the load.
        assertThat(shown.state()).isEqualTo("finished");
        assertThat(shown.minutesLeft()).isNull();
        assertThat(shown.detail().wrinklePrevent()).isTrue();
        assertThat(care(l, 0)).isEqualTo(new Machine.Care(null, null, true, 1));
        verify(push, times(1)).send("Dryer: clean the filter", "Rinse the lint filter before the next load.", "/", "laundry-filter");
        // The door opens: Wrinkle Prevent is over, and the same cycle is not counted again.
        f.say("dryer", "{\"available\":true,\"state\":\"ready\",\"minutesLeft\":90,\"progress\":1,"
                + "\"course\":\"Table_03_Course_1F\",\"options\":[\"WrinklePreventRunning_Off\"]}");
        assertThat(l.machines().get(0).detail().wrinklePrevent()).isFalse();
        assertThat(care(l, 0).total()).isEqualTo(1);
    }

    private static final String TUMBLING = "{\"available\":true,\"state\":\"running\",\"phase\":null,\"minutesLeft\":1,"
            + "\"progress\":100,\"remoteStart\":%s,\"course\":\"Table_03_Course_51\",\"options\":[\"WrinklePreventRunning_On\"]}";
    private static final String LET_GO = "{\"available\":true,\"state\":\"ready\",\"minutesLeft\":200,\"progress\":1,"
            + "\"remoteStart\":true,\"course\":\"Table_03_Course_51\",\"options\":[\"WrinklePreventRunning_Off\"]}";
    private static final String STOP = "dryer {\"action\":\"stop\"}";
    private static final String OFF =
            "dryer {\"action\":\"set\",\"path\":\"power/vs/0\",\"body\":{\"x.com.samsung.da.power\":\"Off\"}}";

    @Test
    void aDryerOnWrinklePreventCanBeStoppedAndSwitchedOff() {
        Instant[] now = {Instant.parse("2026-12-26T19:24:00Z")};
        Fake f = new Fake();
        Laundry l = new Laundry(f, mock(WebPush.class), mock(Ntfy.class), null, () -> now[0]);
        l.start();
        f.say("dryer", TUMBLING.formatted("true"));

        // Stop is all it takes to end the tumbling, and nothing else is sent.
        l.apply("dryer", new Laundry.Request("stop"));
        now[0] = now[0].plusSeconds(5);
        l.next("dryer", true);
        assertThat(f.sent).containsExactly(STOP);
        f.say("dryer", LET_GO);

        // Off, on another day: it is stopped first, and switched off once it has let go. A second tap adds nothing.
        now[0] = now[0].plusSeconds(86_400);
        f.sent.clear();
        f.say("dryer", TUMBLING.formatted("true"));
        l.apply("dryer", new Laundry.Request("power", null, null, "off"));
        l.apply("dryer", new Laundry.Request("power", null, null, "off"));
        now[0] = now[0].plusSeconds(3);
        l.next("dryer", true);
        assertThat(f.sent).containsExactly(STOP);
        f.say("dryer", LET_GO);
        now[0] = now[0].plusSeconds(1);
        l.next("dryer", true);
        l.next("dryer", true);
        assertThat(f.sent).containsExactly(STOP, OFF);
    }

    @Test
    void whatWasToFollowIsDroppedWhenTheDryerNeverLetsGo() {
        Instant[] now = {Instant.parse("2026-12-26T19:24:00Z")};
        Fake f = new Fake();
        Laundry l = new Laundry(f, mock(WebPush.class), mock(Ntfy.class), null, () -> now[0]);
        l.start();
        // Without Smart Control it listens to nothing: the page is told what to do.
        f.say("dryer", TUMBLING.formatted("false"));
        assertThatThrownBy(() -> l.apply("dryer", new Laundry.Request("power", null, null, "off")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("Press Smart Control");
        f.say("dryer", TUMBLING.formatted("true"));
        l.apply("dryer", new Laundry.Request("power", null, null, "off"));
        now[0] = now[0].plusMillis(Laundry.RELEASE_MS);
        l.next("dryer", true);
        // The door is opened much later: the old tap must not switch it off then.
        f.say("dryer", LET_GO);
        now[0] = now[0].plusSeconds(1);
        l.next("dryer", true);
        assertThat(f.sent).containsExactly(STOP);
    }

    @Test
    void theRinseAndSpinWaitsForAWasherThatSitsAtTheEndOfItsWash(@TempDir Path dir) {
        Instant[] now = {Instant.parse("2026-12-06T22:35:00Z")};
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        Laundry l = new Laundry(f, push, mock(Ntfy.class), dir.resolve("laundry.json"), () -> now[0]);
        l.start();

        // As a real washer does: the wash runs out, it sits for half a minute, then it is ready.
        f.say("washer", stretch("running", "spin", 1, 100, "06", true));
        f.say("washer", stretch("running", null, 1, 100, "06", true));
        assertThat(care(l, 0)).isEqualTo(new Machine.Care(1, 30, false, 1));
        // Nothing goes to a washer that still calls itself running, and the laundry isn't ready to move yet.
        assertThat(f.sent).isEmpty();
        now[0] = now[0].plusSeconds(38);
        l.tick();
        assertThat(f.sent).isEmpty();
        f.say("washer", stretch("ready", null, 100, 1, "06", true));
        assertThat(f.sent).containsExactly(
                "washer {\"action\":\"set\",\"path\":\"course/vs/0\",\"body\":{\"x.com.samsung.da.options\":[\"Course_08\"]}}");
        f.say("washer", stretch("ready", null, 20, 1, "08", true));
        assertThat(f.sent).hasSize(2).last().isEqualTo("washer {\"action\":\"start\"}");
        f.say("washer", stretch("running", null, 20, 1, "08", true));
        f.say("washer", stretch("running", "spin", 1, 98, "08", true));
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        // The Rinse+Spin runs out and the washer sits again: it has ended, at once.
        f.say("washer", stretch("running", null, 1, 100, "08", true));
        assertThat(care(l, 0)).isEqualTo(new Machine.Care(1, 30, false, 2));
        assertThat(f.sent).hasSize(2);

        // As a real washer does after a wash nobody came to: it held its end for an hour and took no program
        // or start. After a minute and a half it is told to stop, which lets go of the ended wash, and the Rinse+Spin
        // follows as usual.
        f.say("washer", stretch("off", null, 163, 1, "1C", false));
        f.say("washer", stretch("running", "spin", 1, 98, "1B", true));
        f.say("washer", stretch("running", null, 1, 100, "1B", true));
        now[0] = now[0].plusSeconds(80);
        l.tick();
        assertThat(f.sent).hasSize(2);
        now[0] = now[0].plusSeconds(15);
        l.tick();
        assertThat(f.sent).hasSize(3).last().isEqualTo("washer {\"action\":\"stop\"}");
        f.say("washer", stretch("ready", null, 87, 1, "1B", true));
        assertThat(f.sent).hasSize(4).last().isEqualTo(
                "washer {\"action\":\"set\",\"path\":\"course/vs/0\",\"body\":{\"x.com.samsung.da.options\":[\"Course_08\"]}}");
        f.say("washer", stretch("ready", null, 20, 1, "08", true));
        assertThat(f.sent).hasSize(5).last().isEqualTo("washer {\"action\":\"start\"}");
        f.say("washer", stretch("running", "rinse", 20, 5, "08", true));
        f.say("washer", stretch("running", null, 1, 100, "08", true));
        assertThat(care(l, 0).total()).isEqualTo(4);

        // One that will not let go even then is left alone.
        f.say("washer", stretch("off", null, 163, 1, "1C", false));
        f.say("washer", stretch("running", "spin", 1, 98, "1B", true));
        f.say("washer", stretch("running", null, 1, 100, "1B", true));
        now[0] = now[0].plusSeconds(95);
        l.tick();
        assertThat(f.sent).hasSize(6).last().isEqualTo("washer {\"action\":\"stop\"}");
        now[0] = now[0].plusSeconds(95);
        l.tick();
        f.say("washer", stretch("ready", null, 100, 1, "1B", true));
        assertThat(f.sent).hasSize(6);
        // None of it, the ends or the Rinse+Spin that didn't follow, went to the phone.
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void countsTheWashesAndAsksForADrumCleanWhenItIsTime(@TempDir Path dir) {
        Path file = dir.resolve("laundry.json");
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        Laundry l = new Laundry(f, push, mock(Ntfy.class), file, Instant::now);
        l.drumCleanEvery = 3;
        l.start();
        l.apply("washer", new Laundry.Request("rinseAfter", null, null, "off"));

        for (int i = 1; i <= 2; i++) {
            f.say("washer", wash("running", "1B", false));
            f.say("washer", wash("finished", "1B", false));
        }
        assertThat(care(l, 0)).isEqualTo(new Machine.Care(2, 3, false, 2));
        verify(push, never()).send(anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.eq("laundry-care"));
        // A cycle stopped by hand never reached its end, and a Rinse+Spin is no wash: neither counts towards it.
        f.say("washer", wash("running", "1B", false));
        f.say("washer", wash("ready", "1B", false));
        f.say("washer", wash("running", "08", false));
        f.say("washer", wash("finished", "08", false));
        assertThat(care(l, 0)).isEqualTo(new Machine.Care(2, 3, false, 3));

        f.say("washer", wash("running", "1C", false));
        f.say("washer", wash("finished", "1C", false));
        assertThat(care(l, 0)).isEqualTo(new Machine.Care(3, 3, true, 4));
        verify(push, times(1)).send("Washer: Drum Clean due", "3 washes since the last one. Run Drum Clean with the drum empty.",
                "/", "laundry-care");

        // Still not run a wash later: the phone is reminded at that wash's end, and the end itself is not sent.
        f.say("washer", wash("running", "1C", false));
        f.say("washer", wash("finished", "1C", false));
        verify(push).send("Washer: Drum Clean due", "4 washes since the last one. Run Drum Clean with the drum empty.",
                "/", "laundry-care");
        verify(push, times(2)).send(anyString(), anyString(), anyString(), anyString());

        // A new copy of the app knows the count; running the Drum Clean itself starts it again.
        Fake f2 = new Fake();
        Laundry l2 = new Laundry(f2, push, mock(Ntfy.class), file, Instant::now);
        l2.drumCleanEvery = 3;
        l2.start();
        f2.say("washer", wash("ready", "74", false));
        assertThat(care(l2, 0)).isEqualTo(new Machine.Care(4, 3, true, 5));
        f2.say("washer", wash("running", "74", false));
        f2.say("washer", wash("finished", "74", false));
        assertThat(care(l2, 0)).isEqualTo(new Machine.Care(0, 3, false, 6));

        // Or the owner says it has been done.
        f2.say("washer", wash("running", "1B", false));
        f2.say("washer", wash("finished", "1B", false));
        assertThat(care(l2, 0).count()).isEqualTo(1);
        l2.apply("washer", new Laundry.Request("cleaned"));
        assertThat(care(l2, 0).count()).isZero();
        assertThatThrownBy(() -> l2.apply("oven", new Laundry.Request("cleaned"))).isInstanceOf(Laundry.Refused.class);
    }

    @Test
    void theDryersFilterIsDueFromACyclesEndUntilItIsCleanedOrTheNextLoad() {
        Fake f = new Fake();
        Laundry l = laundry(f, mock(WebPush.class), mock(Ntfy.class));
        f.report("dryer", "ready", false);
        assertThat(care(l, 0)).isEqualTo(new Machine.Care(null, null, false, 0));
        f.report("dryer", "running", false);
        f.report("dryer", "finished", false);
        assertThat(care(l, 0)).isEqualTo(new Machine.Care(null, null, true, 1));
        // Still due once the door has been opened and the dryer is idle again.
        f.report("dryer", "ready", false);
        assertThat(care(l, 0).due()).isTrue();
        l.apply("dryer", new Laundry.Request("cleaned"));
        assertThat(care(l, 0)).isEqualTo(new Machine.Care(null, null, false, 1));

        f.report("dryer", "running", false);
        f.report("dryer", "finished", false);
        assertThat(care(l, 0).due()).isTrue();
        f.report("dryer", "running", false);
        assertThat(care(l, 0)).isEqualTo(new Machine.Care(null, null, false, 2));
    }

    @Test
    void aRinseAndSpinFollowsEachWashWhileSmartControlIsOn(@TempDir Path dir) {
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        Laundry l = new Laundry(f, push, mock(Ntfy.class), dir.resolve("laundry.json"), () -> now[0]);
        l.start();
        assertThat(l.machines()).isEmpty();

        f.say("washer", wash("running", "1B", true));
        assertThat(l.machines().get(0).rinseAfter()).isTrue();
        assertThat(f.sent).isEmpty();
        f.say("washer", wash("finished", "1B", true));
        // First the program, and nothing to the phone yet: the laundry isn't ready to move.
        assertThat(f.sent).containsExactly(
                "washer {\"action\":\"set\",\"path\":\"course/vs/0\",\"body\":{\"x.com.samsung.da.options\":[\"Course_08\"]}}");
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        // The washer still shows the old program: no start yet.
        f.say("washer", wash("finished", "1B", true));
        assertThat(f.sent).hasSize(1);
        // It has taken the program: now the start, once.
        f.say("washer", wash("ready", "08", true));
        f.say("washer", wash("ready", "08", true));
        assertThat(f.sent).hasSize(2).last().isEqualTo("washer {\"action\":\"start\"}");
        f.say("washer", wash("running", "08", true));
        now[0] = now[0].plusSeconds(1200);
        l.tick();
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        f.say("washer", wash("finished", "08", true));
        // The Rinse+Spin ends, gets no Rinse+Spin of its own, and it was one wash, not two; the phone hears none of it.
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        assertThat(f.sent).hasSize(2);
        assertThat(care(l, 0)).isEqualTo(new Machine.Care(1, 30, false, 2));
        // What there is to run again is the wash, not the Rinse+Spin that followed it.
        assertThat(l.machines().get(0).again().code()).isEqualTo("1B");
    }

    private static String spun(String state, String course, String spin) {
        return "{\"available\":true,\"state\":\"" + state + "\",\"remoteStart\":true,\"course\":\"Table_02_Course_" + course
                + "\",\"settings\":{\"spinLevel\":\"" + spin + "\",\"supportedSpinLevel\":[\"RinseHold\",\"NoSpin\","
                + "\"400\",\"800\",\"1000\",\"1200\",\"1400\"]}}";
    }

    private static final String SPIN_400 =
            "washer {\"action\":\"set\",\"path\":\"washer/vs/0\",\"body\":{\"x.com.samsung.da.spinLevel\":\"400\"}}";

    @Test
    void theRinseAndSpinAfterAGentleWashNeverSpinsFasterThanTheWash(@TempDir Path dir) {
        Path file = dir.resolve("laundry.json");
        Instant[] now = {Instant.parse("2026-12-21T14:00:00Z")};
        Fake f = new Fake();
        Laundry l = new Laundry(f, mock(WebPush.class), mock(Ntfy.class), file, () -> now[0]);
        l.start();

        // Shoes on Wool at 400: the Rinse+Spin comes up with the machine's own 1400, and is turned down before its start.
        f.say("washer", spun("running", "7F", "400"));
        f.say("washer", spun("finished", "7F", "400"));
        assertThat(f.sent).hasSize(1).allMatch(s -> s.contains("Course_08"));
        f.say("washer", spun("ready", "08", "1400"));
        assertThat(f.sent).hasSize(2).last().isEqualTo(SPIN_400);
        // Until the washer shows the gentler spin, nothing more: no start at 1400, and the spin isn't sent twice.
        f.say("washer", spun("ready", "08", "1400"));
        assertThat(f.sent).hasSize(2);
        // A copy of the app that takes over in the middle carries on with the same spin.
        Fake f2 = new Fake();
        Laundry l2 = new Laundry(f2, mock(WebPush.class), mock(Ntfy.class), file, () -> now[0]);
        l2.start();
        f2.say("washer", spun("ready", "08", "1400"));
        assertThat(f2.sent).isEmpty();
        f2.say("washer", spun("ready", "08", "400"));
        assertThat(f2.sent).containsExactly("washer {\"action\":\"start\"}");
        f2.say("washer", spun("running", "08", "400"));
        f2.say("washer", spun("finished", "08", "400"));

        // A wash that didn't spin at all: the gentlest spin there is, never holding the water.
        f2.sent.clear();
        f2.say("washer", spun("running", "1B", "NoSpin"));
        f2.say("washer", spun("finished", "1B", "NoSpin"));
        f2.say("washer", spun("ready", "08", "1400"));
        assertThat(f2.sent).hasSize(2).last().isEqualTo(SPIN_400);
        f2.say("washer", spun("ready", "08", "400"));
        assertThat(f2.sent).hasSize(3).last().isEqualTo("washer {\"action\":\"start\"}");
        f2.say("washer", spun("running", "08", "400"));
        f2.say("washer", spun("finished", "08", "400"));

        // A wash at full speed, or one already gentler than the Rinse+Spin: started as it is.
        f2.sent.clear();
        f2.say("washer", spun("running", "1B", "1400"));
        f2.say("washer", spun("finished", "1B", "1400"));
        f2.say("washer", spun("ready", "08", "1400"));
        assertThat(f2.sent).hasSize(2).last().isEqualTo("washer {\"action\":\"start\"}");
        f2.say("washer", spun("running", "08", "1400"));
        f2.say("washer", spun("finished", "08", "1400"));
        f2.sent.clear();
        f2.say("washer", spun("running", "1B", "1200"));
        f2.say("washer", spun("finished", "1B", "1200"));
        f2.say("washer", spun("ready", "08", "800"));
        assertThat(f2.sent).hasSize(2).last().isEqualTo("washer {\"action\":\"start\"}");
        f2.say("washer", spun("running", "08", "800"));
        f2.say("washer", spun("finished", "08", "800"));

        // A washer that never shows the gentler spin is never started: after a minute and a half it is left alone.
        f2.sent.clear();
        f2.say("washer", spun("running", "7F", "400"));
        f2.say("washer", spun("finished", "7F", "400"));
        f2.say("washer", spun("ready", "08", "1400"));
        now[0] = now[0].plusSeconds(91);
        l2.tick();
        f2.say("washer", spun("ready", "08", "1400"));
        assertThat(f2.sent).hasSize(2).noneMatch(s -> s.contains("start"));
    }

    @Test
    void noRinseAndSpinWithoutSmartControlOrWithTheRuleOff() {
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        Laundry l = laundry(f, push, mock(Ntfy.class));
        f.say("washer", wash("running", "1B", false));
        f.say("washer", wash("finished", "1B", false));
        assertThat(care(l, 0).total()).isEqualTo(1);

        l.apply("washer", new Laundry.Request("rinseAfter", null, null, "off"));
        assertThat(l.machines().get(0).rinseAfter()).isFalse();
        f.say("washer", wash("running", "1B", true));
        f.say("washer", wash("finished", "1B", true));
        assertThat(care(l, 0).total()).isEqualTo(2);
        assertThat(f.sent).isEmpty();
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        assertThatThrownBy(() -> l.apply("dryer", new Laundry.Request("rinseAfter", null, null, "on")))
                .isInstanceOf(Laundry.Refused.class);
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("rinseAfter", null, null, "maybe")))
                .isInstanceOf(Laundry.Refused.class);
    }

    @Test
    void aWasherThatWillNotTakeTheRinseAndSpinIsLeftAlone(@TempDir Path dir) {
        Path file = dir.resolve("laundry.json");
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Fake f = new Fake();
        WebPush push = mock(WebPush.class);
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        Laundry l = new Laundry(f, push, mock(Ntfy.class), file, () -> now[0]);
        l.start();

        // It never shows the program: after a minute and a half the wash is simply done, and no start is ever sent.
        f.say("washer", wash("running", "1B", true));
        f.say("washer", wash("finished", "1B", true));
        now[0] = now[0].plusSeconds(60);
        l.tick();
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
        // A copy of the app that takes over in the middle carries the errand on.
        Fake f2 = new Fake();
        Laundry l2 = new Laundry(f2, push, mock(Ntfy.class), file, () -> now[0]);
        l2.start();
        f2.say("washer", wash("finished", "1B", true));
        now[0] = now[0].plusSeconds(31);
        l2.tick();
        f2.say("washer", wash("ready", "08", true));
        l2.tick();
        assertThat(f2.sent).isEmpty();
        assertThat(f.sent).hasSize(1);

        // Smart Control going off (the door was opened) ends it at once.
        f2.say("washer", wash("running", "1C", true));
        f2.say("washer", wash("finished", "1C", true));
        f2.say("washer", wash("finished", "08", false));
        assertThat(f2.sent).hasSize(1);

        // Someone starts another program at the washer while the Rinse+Spin is being put on: nothing is sent to it.
        f2.say("washer", wash("running", "1C", true));
        f2.say("washer", wash("finished", "1C", true));
        f2.say("washer", wash("running", "25", true));
        f2.say("washer", wash("running", "08", true));
        assertThat(f2.sent).hasSize(2).allMatch(s -> s.contains("Course_08"));
        // The Rinse+Spin that didn't follow shows in the app only.
        verify(push, never()).send(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void theHubGatewayHearsOnlyTheTwoMachines() {
        MqttGateway gw = new MqttGateway("tcp://127.0.0.1:1", "hub", "", "zigbee2mqtt", "sensor/", List.of(), 1, mock(Standby.class));
        List<Integer> heard = new ArrayList<>();
        gw.listenLaundry(() -> heard.add(gw.machines().size()));
        gw.messageArrived("laundry/dryer/state", message("{\"available\":true,\"state\":\"running\"}"));
        gw.messageArrived("laundry/washer/state", message("{\"available\":true,\"state\":\"ready\"}"));
        gw.messageArrived("laundry/oven/state", message("{\"available\":true,\"state\":\"running\"}"));
        assertThat(gw.machines()).extracting(Machine::id).containsExactly("washer", "dryer");
        assertThat(heard).containsExactly(1, 2);
        assertThat(gw.machines().get(1).busy()).isTrue();
    }

    private static final String DRYER = "{\"available\":true,\"state\":\"%s\",\"remoteStart\":false,"
            + "\"course\":\"Table_00_Course_51\",\"options\":[\"SeamlessControl_Enable\",\"LaundryOutTime_30\","
            + "\"MixedLoadBell_Disable\",\"DrumLight_On\",\"WelcomeLighting_1\"],\"sound\":\"Volume_Low\","
            + "\"melody\":\"FinishSound_2\",\"settings\":{\"dryLevel\":\"Normal\","
            + "\"supportedDryLevel\":[\"None\",\"Less\",\"Normal\",\"More\"]}}";

    @Test
    void readsTheSwitchesAMachineKeepsWhateverItsProgram() {
        Machine m = Machine.parse("dryer", DRYER.formatted("ready").getBytes(StandardCharsets.UTF_8), 1_000_000L);
        assertThat(m.detail().options()).containsExactly(
                new Machine.Setting("stayConnect", "On", List.of("Off", "On")),
                new Machine.Setting("takeOut", "30", List.of("0", "30", "60", "90")),
                new Machine.Setting("sound", "Low", List.of("Off", "Low", "Med", "High")),
                new Machine.Setting("melody", "2", List.of("1", "2", "3")),
                new Machine.Setting("dampAlert", "Off", List.of("Off", "On")),
                new Machine.Setting("drumLight", "On", List.of("Off", "On")));
        // Only what was seen to take on that machine is offered: a word the washer lists but was never tried with
        // (the dryer's drum light here) is left out.
        Machine w = read("{\"available\":true,\"state\":\"ready\",\"course\":\"Table_02_Course_1B\","
                + "\"options\":[\"DrumLight_On\",\"MixedLoadBell_Enable\",\"SeamlessControl_Disable\"]}");
        assertThat(w.detail().options()).containsExactly(new Machine.Setting("stayConnect", "Off", List.of("Off", "On")));
        // The dryer's welcome lighting: off, or the style Samsung's app calls Dynamic.
        Machine lit = Machine.parse("dryer", DRYER.formatted("ready").replace("WelcomeLighting_1", "WelcomeLighting_2")
                .getBytes(StandardCharsets.UTF_8), 1_000_000L);
        assertThat(lit.option("welcome")).isEqualTo(new Machine.Setting("welcome", "Dynamic", List.of("Off", "Dynamic")));
        assertThat(Options.write("welcome", "Off")).isEqualTo(
                Map.entry("course/vs/0", Map.of("x.com.samsung.da.options", List.of("WelcomeLighting_0"))));
    }

    @Test
    void setsAMachinesOwnSwitchWithTheMachinesOwnWordAndOnlyBetweenCycles() {
        Fake f = new Fake();
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Laundry l = new Laundry(f, mock(WebPush.class), mock(Ntfy.class), null, () -> now[0]);
        l.start();
        f.say("dryer", DRYER.formatted("running"));
        assertThatThrownBy(() -> l.apply("dryer", new Laundry.Request("set", null, "stayConnect", "Off")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("middle of a cycle");
        f.say("dryer", DRYER.formatted("ready"));
        assertThatThrownBy(() -> l.apply("dryer", new Laundry.Request("set", null, "takeOut", "45")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("can't be set to that");
        // The washer has its own, and none of the dryer's; its drum-clean reminder is not one it takes.
        f.say("washer", washer("ready", false, 0, 0));
        assertThat(l.machines().stream().filter(m -> m.id().equals("washer")).findFirst().orElseThrow().detail().options())
                .extracting(Machine.Setting::key, Machine.Setting::value)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("stayConnect", "Off"),
                        org.assertj.core.groups.Tuple.tuple("takeOut", "0"),
                        org.assertj.core.groups.Tuple.tuple("sound", "High"),
                        org.assertj.core.groups.Tuple.tuple("melody", "3"),
                        org.assertj.core.groups.Tuple.tuple("bubbleSoak", "Off"),
                        org.assertj.core.groups.Tuple.tuple("preWash", "Off"),
                        org.assertj.core.groups.Tuple.tuple("intensive", "On"));
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("set", null, "drumLight", "On")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("no such setting");
        assertThat(f.sent).isEmpty();
        // Switched off, the washer takes them too (tried on the machine), though it can't be switched on from afar.
        f.say("washer", washer("off", false, 0, 0));
        l.apply("washer", new Laundry.Request("set", null, "preWash", "On"));
        assertThat(f.sent).containsExactly(
                "washer {\"action\":\"set\",\"path\":\"course/vs/0\",\"body\":{\"x.com.samsung.da.options\":[\"PreWashSetting_On\"]}}");
        f.sent.clear();
        now[0] = now[0].plusMillis(Laundry.GAP_MS);

        l.apply("dryer", new Laundry.Request("set", null, "stayConnect", "Off"));
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        l.apply("dryer", new Laundry.Request("set", null, "sound", "High"));
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        // Switched off, the dryer still takes them.
        f.say("dryer", DRYER.formatted("off"));
        l.apply("dryer", new Laundry.Request("set", null, "takeOut", "0"));
        assertThat(f.sent).containsExactly(
                "dryer {\"action\":\"set\",\"path\":\"course/vs/0\",\"body\":{\"x.com.samsung.da.options\":[\"SeamlessControl_Disable\"]}}",
                "dryer {\"action\":\"set\",\"path\":\"buzzersound/vs/0\",\"body\":{\"setBuzzerSound\":\"Volume_High\"}}",
                "dryer {\"action\":\"set\",\"path\":\"course/vs/0\",\"body\":{\"x.com.samsung.da.options\":[\"LaundryOutTime_0\"]}}");
    }

    @Test
    void switchesTheDryerOnAndOffFromAfarButNeverInACycleAndNeverTheWasher() {
        Fake f = new Fake();
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Laundry l = new Laundry(f, mock(WebPush.class), mock(Ntfy.class), null, () -> now[0]);
        l.start();
        f.say("washer", washer("ready", false, 0, 0));
        f.say("dryer", DRYER.formatted("running"));
        assertThat(l.machines()).extracting(Machine::id, Machine::power)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("washer", false),
                        org.assertj.core.groups.Tuple.tuple("dryer", true));
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("power", null, null, "off")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("own button");
        assertThatThrownBy(() -> l.apply("dryer", new Laundry.Request("power", null, null, "off")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("middle of a cycle");
        f.say("dryer", DRYER.formatted("ready"));
        assertThatThrownBy(() -> l.apply("dryer", new Laundry.Request("power", null, null, "standby")))
                .isInstanceOf(Laundry.Refused.class);
        assertThat(f.sent).isEmpty();

        l.apply("dryer", new Laundry.Request("power", null, null, "off"));
        f.say("dryer", DRYER.formatted("off"));
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        // A program for a dryer that is off: it is switched on first, and given the program a moment later.
        l.apply("dryer", new Laundry.Request("program", "1D", null, null));
        assertThat(f.sent).containsExactly(
                "dryer {\"action\":\"set\",\"path\":\"power/vs/0\",\"body\":{\"x.com.samsung.da.power\":\"Off\"}}",
                "dryer {\"action\":\"set\",\"path\":\"power/vs/0\",\"body\":{\"x.com.samsung.da.power\":\"On\"}}");
        f.say("dryer", DRYER.formatted("ready"));
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        l.next("dryer", true);
        assertThat(f.sent).hasSize(3).last()
                .isEqualTo("dryer {\"action\":\"set\",\"path\":\"course/vs/0\",\"body\":{\"x.com.samsung.da.options\":[\"Course_1D\"]}}");
        // The washer is switched on at its own button, so nothing can be put on it while it is off.
        f.say("washer", washer("off", false, 0, 0));
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("program", "1C", null, null)))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("at its button");
    }

    private static final String CREASED = "{\"available\":true,\"state\":\"%s\",\"remoteStart\":true,"
            + "\"course\":\"Table_03_Course_%s\",\"progress\":%d,\"minutesLeft\":%d,"
            + "\"settings\":{\"wrinklePrevent\":\"%s\",\"dryLevel\":\"Normal\","
            + "\"supportedDryLevel\":[\"None\",\"Less\",\"Normal\",\"More\"]}}";
    private static final String CREASE_ON =
            "dryer {\"action\":\"set\",\"path\":\"washer/vs/0\",\"body\":{\"x.com.samsung.da.wrinklePrevent\":\"On\"}}";

    @Test
    void theDryersAntiCreaseIsPutBackOnAfterEveryLoadButNeverInACycle() {
        Fake f = new Fake();
        Instant[] now = {Instant.parse("2026-12-07T09:00:00Z")};
        Laundry l = new Laundry(f, mock(WebPush.class), mock(Ntfy.class), null, () -> now[0]);
        l.start();
        // Drying, and holding its end (the anti-crease tumbling), with the setting off: nothing is sent.
        f.say("dryer", CREASED.formatted("running", "1F", 40, 50, "Off"));
        f.say("dryer", CREASED.formatted("running", "1F", 100, 1, "Off"));
        assertThat(f.sent).isEmpty();
        // The door opens; the dryer has cleared its anti-crease, as it does after each load: it is put back on once.
        f.say("dryer", CREASED.formatted("ready", "1F", 0, 50, "Off"));
        f.say("dryer", CREASED.formatted("ready", "1F", 0, 50, "Off"));
        assertThat(f.sent).containsExactly(CREASE_ON);
        // A program that won't take it is asked again only after a while; another program at once.
        now[0] = now[0].plusSeconds(60);
        f.say("dryer", CREASED.formatted("ready", "1F", 0, 50, "Off"));
        assertThat(f.sent).hasSize(1);
        f.say("dryer", CREASED.formatted("ready", "23", 0, 35, "Off"));
        assertThat(f.sent).hasSize(2);
        now[0] = now[0].plusMillis(Laundry.CREASE_AGAIN_MS);
        f.say("dryer", CREASED.formatted("ready", "1F", 0, 50, "Off"));
        assertThat(f.sent).hasSize(3);
        f.say("dryer", CREASED.formatted("ready", "1F", 0, 50, "On"));
        assertThat(f.sent).hasSize(3);
        // It can't be switched off from the page, and every program sent to the dryer ends with it.
        assertThatThrownBy(() -> l.apply("dryer", new Laundry.Request("set", null, "wrinklePrevent", "Off")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("stays on");
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        l.apply("dryer", new Laundry.Request("program", "51", null, null));
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        l.next("dryer", true);
        assertThat(f.sent).hasSize(5).last().isEqualTo(CREASE_ON);
        // The washer has none, and is left alone.
        f.say("washer", washer("ready", false, 0, 0));
        assertThat(f.sent).hasSize(5);
    }

    @Test
    void aStartCanBeToldWhenToFinish() {
        Fake f = new Fake();
        // 10:00 at home.
        Instant[] now = {Instant.parse("2026-12-07T09:00:00Z")};
        Laundry l = new Laundry(f, mock(WebPush.class), mock(Ntfy.class), null, () -> now[0]);
        l.start();
        f.say("dryer", CREASED.formatted("ready", "1F", 0, 50, "On"));
        // Done at 18:30: the machine is told the cycle ends in 8.5 hours, then started.
        l.apply("dryer", new Laundry.Request("start", null, null, "18:30"));
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        l.next("dryer", true);
        assertThat(f.sent).containsExactly(
                "dryer {\"action\":\"set\",\"path\":\"operational/state/vs/0\",\"body\":{\"x.com.samsung.da.delayEndTime\":\"08:30:00\"}}",
                "dryer {\"action\":\"start\"}");
        // A time already gone today is tomorrow's; one sooner than the program takes is refused.
        Machine m = Machine.parse("dryer", CREASED.formatted("ready", "1F", 0, 50, "On").getBytes(StandardCharsets.UTF_8), 0L);
        assertThat(l.finishIn(m, "09:00")).isEqualTo("23:00:00");
        assertThatThrownBy(() -> l.finishIn(m, "10:30")).isInstanceOf(Laundry.Refused.class).hasMessageContaining("10:50");
        assertThatThrownBy(() -> l.finishIn(m, "soon")).isInstanceOf(Laundry.Refused.class);
    }

    @Test
    void whatWasStillToBeSentIsDroppedOnceTheMachineStartsACycle() {
        Fake f = new Fake();
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Laundry l = new Laundry(f, mock(WebPush.class), mock(Ntfy.class), null, () -> now[0]);
        l.start();
        f.say("washer", washer("ready", false, 0, 0));
        l.apply("washer", new Laundry.Request("program", "1C", null, null));
        l.apply("washer", new Laundry.Request("set", null, "temperature", "40"));
        assertThat(f.sent).hasSize(1);
        // Someone presses start at the machine before the setting's turn comes.
        f.say("washer", washer("running", false, 0, 0));
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        l.next("washer", true);
        assertThat(f.sent).hasSize(1);
        // And it is not sent late either, when that cycle is over.
        f.say("washer", washer("ready", false, 0, 0));
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        l.next("washer", true);
        assertThat(f.sent).hasSize(1);
    }

    @Test
    void aPresetPutsItsProgramOnAndThenItsSettingsTogetherAndNeverInACycle() {
        Fake f = new Fake();
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Laundry l = new Laundry(f, mock(WebPush.class), mock(Ntfy.class), null, () -> now[0]);
        l.start();
        f.say("washer", washer("running", true, 0, 0));
        f.say("dryer", DRYER.formatted("off"));
        // The home's shortcuts (the example home's presets file) come with each machine, in the file's order.
        assertThat(l.machines().get(0).presets()).filteredOn(p -> !p.more()).extracting(Presets.Preset::name)
                .containsExactly("Everyday", "Hot wash", "Delicates");
        assertThat(l.machines().get(0).presets()).filteredOn(Presets.Preset::more).extracting(Presets.Preset::name)
                .containsExactly("Duvet", "Trainers");
        assertThat(l.machines().get(1).presets()).filteredOn(p -> !p.more()).extracting(Presets.Preset::name)
                .containsExactly("Hot wash", "Everyday");
        assertThat(l.machines().get(1).presets()).filteredOn(Presets.Preset::more).extracting(Presets.Preset::name)
                .containsExactly("Duvet", "Airing");
        // The ones folded away come last, so the page can cut the list in two.
        assertThat(l.machines().get(0).presets()).extracting(Presets.Preset::more).isSorted();
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("preset", "hot", null, null)))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("middle of a cycle");
        f.say("washer", washer("ready", false, 0, 0));
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("preset", "airing", null, null)))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("no such preset");
        assertThat(f.sent).isEmpty();

        l.apply("washer", new Laundry.Request("preset", "hot", null, null));
        assertThat(f.sent).hasSize(1);
        for (int i = 0; i < 3; i++) {
            now[0] = now[0].plusMillis(Laundry.GAP_MS);
            l.next("washer", true);
        }
        assertThat(f.sent).containsExactly(
                "washer {\"action\":\"set\",\"path\":\"course/vs/0\",\"body\":{\"x.com.samsung.da.options\":[\"Course_1B\"]}}",
                "washer {\"action\":\"set\",\"path\":\"washer/vs/0\",\"body\":{\"x.com.samsung.da.waterTemperature\":\"90\",\"x.com.samsung.da.spinLevel\":\"1200\"}}");

        // A dryer that is off is switched on first; a cycle started at the machine meanwhile stops the rest.
        f.sent.clear();
        l.apply("dryer", new Laundry.Request("preset", "hot", null, null));
        f.say("dryer", DRYER.formatted("ready"));
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        l.next("dryer", true);
        f.say("dryer", DRYER.formatted("running"));
        now[0] = now[0].plusMillis(Laundry.GAP_MS);
        l.next("dryer", true);
        assertThat(f.sent).containsExactly(
                "dryer {\"action\":\"set\",\"path\":\"power/vs/0\",\"body\":{\"x.com.samsung.da.power\":\"On\"}}",
                "dryer {\"action\":\"set\",\"path\":\"course/vs/0\",\"body\":{\"x.com.samsung.da.options\":[\"Course_1D\"]}}");
    }

    @Test
    void everyPresetNamesAProgramOnTheDialAndChoicesTheMachineHas() {
        // The choices both machines list, the same whatever program is on.
        java.util.Map<String, List<String>> has = java.util.Map.of(
                "temperature", List.of("Cold", "20", "30", "40", "60", "90"),
                "spin", List.of("RinseHold", "NoSpin", "400", "800", "1000", "1200", "1400"),
                "dryLevel", List.of("Less", "Normal", "More"),
                "dryTime", List.of("00:00:00", "00:30:00", "01:00:00", "01:30:00", "02:00:00", "02:30:00", "03:00:00"));
        for (String id : List.of("washer", "dryer")) {
            assertThat(Presets.of(id)).extracting(Presets.Preset::id).doesNotHaveDuplicates();
            for (Presets.Preset p : Presets.of(id)) {
                assertThat(Programs.has(id, p.code())).as(p.name()).isTrue();
                assertThat(p.program()).as(p.name()).isNotNull();
                assertThat(p.icon()).as(p.name()).isNotBlank();
                for (Presets.Use u : p.uses()) {
                    assertThat(has.get(u.key())).as(p.name() + " " + u.key()).contains(u.value());
                }
                // The washer's say how much to put in; the dryer's have nothing to put in.
                assertThat(p.detergent() != null).as(p.name()).isEqualTo(id.equals("washer"));
                assertThat(p.softener() != null).as(p.name()).isEqualTo(id.equals("washer"));
            }
        }
        // No two presets of one machine are the same program with the same settings: the page marks the one that is on.
        for (String id : List.of("washer", "dryer")) {
            assertThat(Presets.of(id)).extracting(p -> p.code() + p.uses()).doesNotHaveDuplicates();
        }
    }

    @Test
    void keepsWhatAMachineLastRanAndPutsItOnAgainWithEverySetting(@TempDir Path dir) {
        Path file = dir.resolve("laundry.json");
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Fake f = new Fake();
        Laundry l = new Laundry(f, mock(WebPush.class), mock(Ntfy.class), file, () -> now[0]);
        l.start();
        f.say("washer", washer("ready", false, 0, 0));
        // Nothing has run yet: what is merely on the dial is not something it ran.
        assertThat(l.machines().get(0).again()).isNull();
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("again")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("nothing to repeat");

        // Cotton at 90 and 1200 is the presets' Hot wash: it is named and drawn so, with the third setting it ran on.
        f.say("washer", washer("running", false, 0, 0));
        Presets.Preset again = l.machines().get(0).again();
        assertThat(again.id()).isEqualTo("again");
        assertThat(again.name()).isEqualTo("Hot wash");
        assertThat(again.icon()).isEqualTo("towel");
        assertThat(again.uses()).containsExactly(new Presets.Use("temperature", "90"), new Presets.Use("spin", "1200"),
                new Presets.Use("rinses", "3"));
        assertThatThrownBy(() -> l.apply("washer", new Laundry.Request("again")))
                .isInstanceOf(Laundry.Refused.class).hasMessageContaining("middle of a cycle");

        // A new copy of the app still knows it, also once the washer has gone back to another program.
        Fake f2 = new Fake();
        Laundry l2 = new Laundry(f2, mock(WebPush.class), mock(Ntfy.class), file, () -> now[0]);
        l2.start();
        f2.say("washer", wash("ready", "1C", false));
        assertThat(l2.machines().get(0).again().name()).isEqualTo("Hot wash");
        l2.apply("washer", new Laundry.Request("again"));
        for (int i = 0; i < 4; i++) {
            now[0] = now[0].plusMillis(Laundry.GAP_MS);
            l2.next("washer", true);
        }
        assertThat(f2.sent).containsExactly(
                "washer {\"action\":\"set\",\"path\":\"course/vs/0\",\"body\":{\"x.com.samsung.da.options\":[\"Course_1B\"]}}",
                "washer {\"action\":\"set\",\"path\":\"washer/vs/0\",\"body\":{\"x.com.samsung.da.waterTemperature\":\"90\",\"x.com.samsung.da.spinLevel\":\"1200\",\"x.com.samsung.da.rinseCycles\":\"3\"}}");

        // A program that is no preset goes by its own name; one that can't be picked from afar is not offered.
        f2.say("washer", wash("running", "1C", false));
        assertThat(l2.machines().get(0).again().name()).isEqualTo("Eco 40-60");
        assertThat(l2.machines().get(0).again().icon()).isEqualTo("again");
        f2.say("washer", wash("ready", "1C", false));
        f2.say("washer", wash("running", "87", false));
        assertThat(l2.machines().get(0).again()).isNull();
    }

    private static MqttMessage message(String json) {
        return new MqttMessage(json.getBytes(StandardCharsets.UTF_8));
    }

    /** The app stopping and starting again on the same file, with its own view of the machines. */
    private static Laundry restarted(Fake f, WebPush push, Path file, Instant[] now) {
        Laundry l = new Laundry(f, push, mock(Ntfy.class), file, () -> now[0]);
        l.start();
        return l;
    }

    private static final String PUT_ON = "washer {\"action\":\"set\",\"path\":\"course/vs/0\"";
    private static final String SETTINGS = "washer {\"action\":\"set\",\"path\":\"washer/vs/0\"";

    @Test
    void aPresetsSettingsStillFollowItsProgramAfterARestart(@TempDir Path dir) {
        Path file = dir.resolve("laundry.json");
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Fake f = new Fake();
        Laundry l = restarted(f, mock(WebPush.class), file, now);
        f.say("washer", washer("ready", false, 0, 0));
        l.apply("washer", new Laundry.Request("preset", "hot", null, null));
        assertThat(f.sent).singleElement().asString().startsWith(PUT_ON);

        // Stopped before the settings' turn came. The next one sends them once it hears the washer, and only once.
        now[0] = now[0].plusSeconds(20);
        Fake f2 = new Fake();
        restarted(f2, mock(WebPush.class), file, now);
        assertThat(f2.sent).isEmpty();
        f2.say("washer", washer("ready", false, 0, 0));
        assertThat(f2.sent).singleElement().asString().startsWith(SETTINGS).contains("\"90\"", "\"1200\"");
        now[0] = now[0].plusSeconds(5);
        Fake f3 = new Fake();
        restarted(f3, mock(WebPush.class), file, now);
        f3.say("washer", washer("ready", false, 0, 0));
        assertThat(f3.sent).isEmpty();
    }

    @Test
    void whatWasAskedTooLongAgoOrOfAMachineThatRunsByNowIsNotSentAfterARestart(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("laundry.json");
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Fake f = new Fake();
        Laundry l = restarted(f, mock(WebPush.class), file, now);
        f.say("washer", washer("ready", false, 0, 0));
        l.apply("washer", new Laundry.Request("preset", "hot", null, null));
        String left = Files.readString(file);
        assertThat(left).contains("\"waiting\"");

        Fake running = new Fake();
        restarted(running, mock(WebPush.class), file, now);
        running.say("washer", washer("running", true, 0, 0));
        running.say("washer", washer("ready", true, 0, 0));
        assertThat(running.sent).isEmpty();

        Files.writeString(file, left);
        now[0] = now[0].plusSeconds(50);
        Fake late = new Fake();
        restarted(late, mock(WebPush.class), file, now);
        late.say("washer", washer("ready", false, 0, 0));
        assertThat(late.sent).isEmpty();
    }

    /** A washer switches itself off in its last minute: an app that was gone just then must still count the wash. */
    @Test
    void aCycleThatEndedWhileTheAppWasGoneStillCounts(@TempDir Path dir) {
        Path file = dir.resolve("laundry.json");
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        String off = "{\"available\":true,\"state\":\"off\",\"minutesLeft\":163,\"course\":\"Table_02_Course_1C\"}";
        // Its last minute was seen.
        Fake f = new Fake();
        restarted(f, mock(WebPush.class), file, now).apply("washer", new Laundry.Request("rinseAfter", null, null, "off"));
        f.say("washer", stretch("running", null, 1, 99, "1B", false));
        Fake f2 = new Fake();
        Laundry l2 = restarted(f2, mock(WebPush.class), file, now);
        f2.say("washer", off);
        assertThat(care(l2, 0).total()).isEqualTo(1);

        // Four minutes to go when the app stopped, for five.
        f2.machines.put("washer", Machine.parse("washer", stretch("running", "spin", 4, 90, "1B", false).getBytes(StandardCharsets.UTF_8),
                now[0].toEpochMilli()));
        f2.listener.run();
        now[0] = now[0].plusSeconds(300);
        Fake f3 = new Fake();
        Laundry l3 = restarted(f3, mock(WebPush.class), file, now);
        f3.say("washer", off);
        assertThat(care(l3, 0).total()).isEqualTo(2);

        // An hour to go: off by now means someone stopped it.
        f3.machines.put("washer", Machine.parse("washer", stretch("running", "wash", 60, 20, "1B", false).getBytes(StandardCharsets.UTF_8),
                now[0].toEpochMilli()));
        f3.listener.run();
        now[0] = now[0].plusSeconds(300);
        Fake f4 = new Fake();
        Laundry l4 = restarted(f4, mock(WebPush.class), file, now);
        f4.say("washer", off);
        assertThat(care(l4, 0).total()).isEqualTo(2);
    }

    @Test
    void aWashThatEndedLongBeforeTheAppWasBackGetsNoRinseAndSpin(@TempDir Path dir) {
        for (int minutes : new int[] {5, 120}) {
            Path file = dir.resolve("laundry-" + minutes + ".json");
            Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
            Fake f = new Fake();
            Laundry l = restarted(f, mock(WebPush.class), file, now);
            f.machines.put("washer", Machine.parse("washer", stretch("running", "spin", 4, 90, "1B", true).getBytes(StandardCharsets.UTF_8),
                    now[0].toEpochMilli()));
            f.listener.run();
            now[0] = now[0].plusSeconds(minutes * 60L);
            Fake f2 = new Fake();
            Laundry l2 = restarted(f2, mock(WebPush.class), file, now);
            f2.say("washer", wash("ready", "1B", true));
            assertThat(care(l2, 0).total()).isEqualTo(1);
            assertThat(f2.sent).as("back after %s minutes", minutes).hasSize(minutes == 5 ? 1 : 0);

            // The same for one that had its program and only waited for the start.
            if (minutes == 5) {
                now[0] = now[0].plusSeconds(7200);
                Fake f3 = new Fake();
                restarted(f3, mock(WebPush.class), file, now);
                f3.say("washer", wash("ready", Laundry.RINSE_SPIN, true));
                assertThat(f3.sent).isEmpty();
            }
        }
    }

    /** It says "running, two minutes left" for half an hour after its end, without the 100% on some programs. */
    @Test
    void aMachineAtTheEndOfItsCycleIsNotCountedAgainAfterARestart(@TempDir Path dir) {
        Path file = dir.resolve("laundry.json");
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Fake f = new Fake();
        Laundry l = restarted(f, mock(WebPush.class), file, now);
        f.say("dryer", stretch("running", "dry", 20, 80, "51", false));
        f.say("dryer", stretch("running", null, 1, 100, "51", false));
        f.say("dryer", stretch("running", null, 1, 99, "51", false));
        assertThat(care(l, 0).total()).isEqualTo(1);
        l.release();
        Fake f2 = new Fake();
        Laundry l2 = restarted(f2, mock(WebPush.class), file, now);
        f2.say("dryer", stretch("running", null, 1, 99, "51", false));
        f2.say("dryer", stretch("finished", null, 1, 100, "51", false));
        assertThat(care(l2, 0).total()).isEqualTo(1);
    }

    @Test
    void aCycleThatBeganDuringARestartHasItsStart(@TempDir Path dir) {
        Path file = dir.resolve("laundry.json");
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        Fake f = new Fake();
        Laundry l = restarted(f, mock(WebPush.class), file, now);
        f.say("washer", washer("running", false, 1000, 1000));
        f.say("washer", washer("finished", false, 1500, 2000));
        l.release();
        now[0] = now[0].plusSeconds(20);
        Fake f2 = new Fake();
        Laundry l2 = restarted(f2, mock(WebPush.class), file, now);
        f2.say("washer", washer("running", false, 1500, 2000));
        assertThat(l2.machines().get(0).cycle().startedAt()).isEqualTo(now[0].toEpochMilli());

        // Gone for an hour: when it began is not known, so nothing is made up.
        f2.say("washer", washer("finished", false, 1500, 2000));
        l2.release();
        now[0] = now[0].plusSeconds(3600);
        Fake f3 = new Fake();
        Laundry l3 = restarted(f3, mock(WebPush.class), file, now);
        f3.say("washer", washer("running", false, 1900, 2000));
        assertThat(l3.machines().get(0).cycle()).isNull();
    }

    @Test
    void aDryerThatWontKeepItsAntiCreaseIsNotAskedAgainAfterEveryRestart(@TempDir Path dir) {
        Path file = dir.resolve("laundry.json");
        Instant[] now = {Instant.parse("2026-12-06T14:00:00Z")};
        String off = "{\"available\":true,\"state\":\"ready\",\"course\":\"Table_03_Course_51\",\"settings\":{\"wrinklePrevent\":\"Off\"}}";
        Fake f = new Fake();
        restarted(f, mock(WebPush.class), file, now);
        f.say("dryer", off);
        assertThat(f.sent).hasSize(1);
        now[0] = now[0].plusSeconds(60);
        Fake f2 = new Fake();
        restarted(f2, mock(WebPush.class), file, now);
        f2.say("dryer", off);
        assertThat(f2.sent).isEmpty();
    }
}
