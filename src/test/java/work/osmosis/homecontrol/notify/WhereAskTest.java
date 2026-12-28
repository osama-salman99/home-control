package work.osmosis.homecontrol.notify;

import work.osmosis.homecontrol.home.Home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.HomePresence;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Sensors;

/** "Where are you?" at random moments: 8 a day, apart, in waking hours, only while someone is home, and the answer marked. */
class WhereAskTest {

    @TempDir
    Path dir;

    final MoreSensors sensors = mock(MoreSensors.class);
    final WebPush push = mock(WebPush.class);
    final List<Instant> asked = new ArrayList<>();
    /** Midnight in the home's time zone (UTC+1). */
    Instant now = Instant.parse("2026-11-04T23:00:00Z");
    /** The draws, in turn, round and round: with nothing recorded, each the first minute left, 09:00 then GAP on. */
    double[] rolls = {0, 0};
    /** The day the moments are planned for (8 of them, 45 minutes apart) when every draw is 0. */
    static final String[] EIGHT = {"09:00", "09:45", "10:30", "11:15", "12:00", "12:45", "13:30", "14:15"};
    /** Whether the sensor saw anyone in the last two hours; null: no recording at all. */
    Boolean someone;
    int roll;
    boolean delivered = true;

    @BeforeEach
    void setUp() {
        online(true);
        when(push.send(anyString(), anyString(), anyString(), anyString())).thenAnswer(i -> {
            asked.add(now);
            return delivered;
        });
    }

    void online(boolean on) {
        online(on, on);
    }

    /** The living room's sensor, the one the lights follow, and the bedroom's; a third has never said anything. */
    void online(boolean living, boolean bedroom) {
        when(sensors.all()).thenReturn(List.of(entry(1, true, living), entry(2, false, bedroom), new MoreSensors.Entry(3, false, null, null, null)));
    }

    static MoreSensors.Entry entry(int number, boolean followed, boolean on) {
        return new MoreSensors.Entry(number, followed, null, new Sensors.Summary(on, false, 0, false, null, null, null, null, null), null);
    }

    WhereAsk ask() {
        Random r = new Random() {
            @Override
            public double nextDouble() {
                return rolls[roll++ % rolls.length];
            }
        };
        return new WhereAsk(new HomePresence(sensors), push, dir.resolve("where-ask.json"), () -> now, r, this::recent, Runnable::run);
    }

    History.Outline recent() {
        return someone == null ? null : new History.Outline(now.minus(Duration.ofHours(2)).toEpochMilli(), 60_000,
                "0".repeat(119) + (someone ? "1" : "0"));
    }

    /** Each minute for this long, as the timer does. */
    void minutes(WhereAsk a, Duration d) {
        for (long m = 0; m < d.toMinutes(); m++) {
            a.look();
            now = now.plusSeconds(60);
        }
    }

    static String local(Instant i) {
        return ZonedDateTime.ofInstant(i, Home.zoneId()).toLocalTime().toString();
    }

    @Test
    void eightADayApartAndOnlyWhileAwake() {
        WhereAsk a = ask();
        minutes(a, Duration.ofHours(24));
        assertThat(asked).extracting(WhereAskTest::local).containsExactly(EIGHT);
        // The next day starts again.
        minutes(a, Duration.ofHours(10));
        assertThat(asked).hasSize(10);
    }

    /** Out, or asleep where the sensor cannot see: that moment is drawn again later, so the day still gets eight. */
    @Test
    void notAskedWhileNobodyIsHomeButDrawnAgainLater() {
        someone = false;
        WhereAsk a = ask();
        minutes(a, Duration.ofHours(9).plusMinutes(1));
        assertThat(asked).isEmpty();
        someone = true;
        minutes(a, Duration.ofHours(15));
        assertThat(asked).extracting(WhereAskTest::local)
                .containsExactly("09:45", "10:30", "11:15", "12:00", "12:45", "13:30", "14:15", "15:00");
    }

    @Test
    void someoneSeenWithinTheHourCountsAsHome() {
        WhereAsk a = ask();
        assertThat(a.seenWithin(now, WhereAsk.AWAY_AFTER)).as("nothing recorded: can't tell, so ask").isTrue();
        someone = true;
        assertThat(a.seenWithin(now, WhereAsk.AWAY_AFTER)).isTrue();
        someone = false;
        assertThat(a.seenWithin(now, WhereAsk.AWAY_AFTER)).isFalse();
    }

    /** Eight a day, never two too close, all in the window. */
    @Test
    void theDaysMomentsAreEightAndApart() {
        Random r = new Random(7);
        LocalDate day = LocalDate.of(2026, 11, 5);
        Instant midnight = day.atStartOfDay(Home.zoneId()).toInstant();
        for (int i = 0; i < 1_000; i++) {
            List<Instant> p = WhereAsk.plan(day, midnight, r);
            assertThat(p).hasSize(WhereAsk.PER_DAY);
            for (int k = 0; k < p.size(); k++) {
                assertThat(p.get(k).atZone(Home.zoneId()).toLocalTime()).isBetween(WhereAsk.FROM, WhereAsk.UNTIL.minusMinutes(1));
                if (k > 0) {
                    assertThat(Duration.between(p.get(k - 1), p.get(k))).isGreaterThanOrEqualTo(WhereAsk.GAP);
                }
            }
        }
    }

    @Test
    void aMomentAlreadyGoneIsNotPlanned() {
        LocalDate day = LocalDate.of(2026, 11, 5);
        Instant noon = day.atTime(12, 0).atZone(Home.zoneId()).toInstant();
        List<Instant> p = WhereAsk.plan(day, noon, new Random(1));
        assertThat(p).hasSize(WhereAsk.PER_DAY).allMatch(i -> i.isAfter(noon));
    }

    /** Answers come mostly when the lights were wrong: skipping the time after them would lean the sample. */
    @Test
    void anAnswerGivenAnywayDoesNotMoveTheQuestion() {
        WhereAsk a = ask();
        now = now.plus(Duration.ofHours(9)).minus(Duration.ofMinutes(5));
        assertThat(a.answered()).as("an answer nobody asked for").isNull();
        minutes(a, Duration.ofMinutes(30));
        assertThat(asked).extracting(WhereAskTest::local).containsExactly("09:00");
    }

    @Test
    void notWhenSwitchedOffOrTheSensorIsAwayOrTheMomentWentByUnseen() {
        WhereAsk a = ask();
        a.set(new WhereAsk.Request(false));
        minutes(a, Duration.ofHours(24));
        assertThat(asked).isEmpty();

        a.set(new WhereAsk.Request(true));
        online(false);
        minutes(a, Duration.ofHours(24));
        assertThat(asked).isEmpty();

        online(true);
        // The day is planned at midnight, and nothing runs from then till after its first moment.
        minutes(a, Duration.ofMinutes(1));
        now = now.plus(Duration.ofHours(9)).plus(Duration.ofMinutes(9));
        minutes(a, Duration.ofMinutes(30));
        assertThat(asked).as("09:00 passed while nothing was running: skipped, not moved").isEmpty();
        minutes(a, Duration.ofMinutes(10));
        assertThat(asked).extracting(WhereAskTest::local).containsExactly("09:45");
    }

    /** The bedroom's sensor alone still says whether anyone is home. */
    @Test
    void askedWhileOnlyAnotherRoomsSensorAnswers() {
        online(false, true);
        WhereAsk a = ask();
        minutes(a, Duration.ofHours(24));
        assertThat(asked).extracting(WhereAskTest::local).containsExactly(EIGHT);
    }

    @Test
    void anAnswerSoonAfterTheQuestionIsMarkedWithIt() {
        WhereAsk a = ask();
        minutes(a, Duration.ofHours(9).plusMinutes(5));
        Instant q = asked.get(0);
        assertThat(a.answered()).isEqualTo(q);
        assertThat(a.answered()).as("answered already").isNull();

        minutes(a, Duration.ofMinutes(41));
        Instant q2 = asked.get(1);
        now = q2.plus(WhereAsk.ANSWER_WITHIN).plusSeconds(1);
        assertThat(a.answered()).as("too late to be an answer to it").isNull();
    }

    @Test
    void aQuestionThePhoneNeverGotIsNotAnswered() {
        delivered = false;
        WhereAsk a = ask();
        minutes(a, Duration.ofHours(9).plusMinutes(2));
        assertThat(asked).hasSize(1);
        assertThat(a.answered()).isNull();
    }

    /** During a deploy the other copy may ask: an answer here still finds its question. */
    @Test
    void anAnswerFindsTheOtherCopysQuestion() {
        WhereAsk handing = ask(), taking = ask();
        minutes(handing, Duration.ofHours(9).plusMinutes(2));
        assertThat(asked).hasSize(1);
        assertThat(taking.answered()).isEqualTo(asked.get(0));
    }

    @Test
    void aRestartNeitherForgetsTheSettingNorAsksAgain() {
        WhereAsk a = ask();
        minutes(a, Duration.ofHours(9).plusMinutes(1));
        assertThat(asked).hasSize(1);
        rolls = new double[] {0.5, 0.5};
        WhereAsk again = ask();
        assertThat(again.answered()).isEqualTo(asked.get(0));
        minutes(again, Duration.ofHours(15));
        assertThat(asked).as("the moments drawn before the restart").extracting(WhereAskTest::local)
                .containsExactly(EIGHT);
        minutes(again, Duration.ofHours(8));
        assertThat(asked).hasSize(8);

        again.set(new WhereAsk.Request(false));
        assertThat(ask().settings().on()).isFalse();
    }

    @Test
    void aDayKeptBeforeTheMomentsWereDrawnIsDrawnNow() throws Exception {
        Files.writeString(dir.resolve("where-ask.json"), "{\"on\":true,\"day\":\"2026-11-05\",\"asked\":0,"
                + "\"lastAsked\":\"\",\"lastAnswer\":\"\",\"pending\":\"\"}");
        now = Instant.parse("2026-11-05T01:30:00Z");
        minutes(ask(), Duration.ofHours(12));
        assertThat(asked).extracting(WhereAskTest::local).containsExactly(EIGHT);
    }

    /** A day planned with two a day, before there were eight: the rest of it is planned again. */
    @Test
    void aDayPlannedForTwoIsPlannedAgainForEight() throws Exception {
        Files.writeString(dir.resolve("where-ask.json"), "{\"on\":true,\"day\":\"2026-11-05\",\"planned\":"
                + "[\"2026-11-05T15:00:00Z\"],\"lastAsked\":\"\",\"lastAnswer\":\"\",\"pending\":\"\"}");
        now = Instant.parse("2026-11-05T09:00:00Z");
        minutes(ask(), Duration.ofHours(12));
        assertThat(asked).extracting(WhereAskTest::local).containsExactly(
                "10:01", "10:46", "11:31", "12:16", "13:01", "13:46", "14:31", "15:16");
    }

    /** The app takes the house a second before its sensors speak: the question of that minute is asked, not skipped. */
    @Test
    void aQuestionDueWhileTheAppStartsIsAskedOnceTheSensorsSpeak() {
        minutes(ask(), Duration.ofHours(9).minusMinutes(1));
        online(false);
        WhereAsk again = ask();
        minutes(again, Duration.ofMinutes(2));
        assertThat(asked).isEmpty();
        online(true);
        minutes(again, Duration.ofMinutes(2));
        assertThat(asked).hasSize(1);
    }
}
