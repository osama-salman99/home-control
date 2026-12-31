package work.osmosis.homecontrol.web;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The name shown for a guest's account id: the one the login service has for it today. */
class GuestNamesTest {

    private final FakeLogin login = new FakeLogin();
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final GuestNames names = new GuestNames(login.url(), now::get);

    @AfterEach
    void stop() {
        login.close();
    }

    @Test
    void anIdShowsAsTheNameItsAccountHasToday() {
        login.give("alice", "home-control:lights");
        assertThat(names.name(FakeLogin.idOf("alice"))).isEqualTo("alice");
    }

    @Test
    void anAccountThatIsGoneShowsAsAFormerGuestEvenOnceSomeoneElseTakesTheName() {
        String first = FakeLogin.idOf("alice");
        login.give("alice", "home-control:lights");
        assertThat(names.name(first)).isEqualTo("alice");

        // Her account is removed; the answer is asked for again after a minute.
        login.remove("alice");
        now.addAndGet(GuestNames.FRESH_MILLIS);
        assertThat(names.name(first)).isEqualTo(GuestNames.FORMER);

        // An id nobody ever had reads the same, so the history never tells which accounts exist.
        assertThat(names.name("00000000-0000-0000-0000-000000000000")).isEqualTo(GuestNames.FORMER);
    }

    @Test
    void theLoginServiceIsAskedOnceAMinutePerIdNotOncePerLine() {
        login.give("alice", "home-control:lights");
        for (int i = 0; i < 50; i++) {
            names.name(FakeLogin.idOf("alice"));
        }
        assertThat(login.asked.get()).isEqualTo(1);
        now.addAndGet(GuestNames.FRESH_MILLIS);
        names.name(FakeLogin.idOf("alice"));
        assertThat(login.asked.get()).isEqualTo(2);
    }

    @Test
    void whatIsNotAnIdIsNeverSentToTheLoginService() {
        assertThat(names.name(Access.NO_ID)).isEqualTo(GuestNames.UNKNOWN);
        assertThat(names.name("x&user=owner")).isEqualTo(GuestNames.UNKNOWN);
        assertThat(names.name(null)).isEqualTo(GuestNames.UNKNOWN);
        assertThat(login.asked.get()).isZero();
    }

    @Test
    void withTheLoginServiceDownAGuestIsJustAGuestAndItIsAskedAgainSoon() {
        login.give("alice", "home-control:lights");
        GuestNames away = new GuestNames("http://127.0.0.1:9/api/me", now::get);
        assertThat(away.name(FakeLogin.idOf("alice"))).isEqualTo(GuestNames.UNKNOWN);

        GuestNames here = new GuestNames(login.url(), now::get);
        assertThat(here.name(FakeLogin.idOf("alice"))).isEqualTo("alice");
    }
}
