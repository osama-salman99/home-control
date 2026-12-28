package work.osmosis.homecontrol.handover;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class StandbyTest {

    private final List<String> said = new ArrayList<>();
    private HttpServer other;
    private volatile String otherSays;

    /** A part that notes what it was told; the link says so in its name. */
    private Handover part(String name, boolean link) {
        return new Handover() {
            @Override
            public void release() {
                said.add("release " + name);
            }

            @Override
            public void take() {
                said.add("take " + name);
            }

            @Override
            public boolean link() {
                return link;
            }
        };
    }

    private List<Handover> parts() {
        return List.of(part("link", true), part("energy", false));
    }

    /** The other copy's handover address, answering whatever {@link #otherSays} holds. */
    private String other() throws IOException {
        other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        other.createContext("/actuator/handover", x -> {
            byte[] body = otherSays.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        other.start();
        return "http://127.0.0.1:" + other.getAddress().getPort() + "/actuator/handover";
    }

    @AfterEach
    void stopOther() {
        if (other != null) {
            other.stop(0);
        }
    }

    /** Letting go of the link fires whatever listens to it: nothing may act on that as the copy with the house. */
    @Test
    void aCopyHandingOverNoLongerActsWhileItsPartsLetGo() {
        java.util.concurrent.atomic.AtomicReference<Standby> s = new java.util.concurrent.atomic.AtomicReference<>();
        Handover link = new Handover() {
            @Override
            public void release() {
                said.add("acting " + s.get().active());
            }

            @Override
            public boolean link() {
                return true;
            }
        };
        s.set(new Standby(() -> List.of(link), ""));
        s.get().release();
        assertThat(said).containsExactly("acting false");
    }

    @Test
    void theOnlyCopyHasTheHouse() {
        assertThat(new Standby(this::parts, "").active()).isTrue();
    }

    @Test
    void aCopyWhoseOtherIsDownHasTheHouse() {
        assertThat(new Standby(this::parts, "http://127.0.0.1:9/actuator/handover").active()).isTrue();
    }

    @Test
    void aCopyStartedBesideTheOneWithTheHouseWaits() throws IOException {
        otherSays = "{\"active\":true}";
        Standby s = new Standby(this::parts, other());
        assertThat(s.active()).isFalse();
        assertThat(said).isEmpty();
    }

    @Test
    void theLinkIsLetGoOfFirstAndTakenLast() {
        Standby s = new Standby(this::parts, "");
        s.release();
        assertThat(s.active()).isFalse();
        s.take("a test");
        assertThat(s.active()).isTrue();
        assertThat(said).containsExactly("release link", "release energy", "take energy", "take link");
    }

    @Test
    void handingOverTwiceDoesNothingMore() {
        Standby s = new Standby(this::parts, "");
        s.handover("take");
        s.handover("release");
        s.handover("release");
        assertThat(said).containsExactly("release link", "release energy");
    }

    @Test
    void aWaitingCopyTakesTheHouseOnlyAfterTheOtherHasLetGoForAWhile() throws IOException {
        otherSays = "{\"active\":true}";
        Standby s = new Standby(this::parts, other());
        for (int i = 0; i < Standby.GIVE_UP + 2; i++) {
            s.look();
        }
        assertThat(s.active()).isFalse();
        otherSays = "{\"active\":false}";
        for (int i = 1; i < Standby.GIVE_UP; i++) {
            s.look();
        }
        assertThat(s.active()).isFalse();
        s.look();
        assertThat(s.active()).isTrue();
        assertThat(said).containsExactly("take energy", "take link");
    }

    @Test
    void aWaitingCopyTakesTheHouseWhenTheOtherStopsAnswering() throws IOException {
        otherSays = "{\"active\":true}";
        Standby s = new Standby(this::parts, other());
        other.stop(0);
        other = null;
        for (int i = 0; i < Standby.GIVE_UP; i++) {
            s.look();
        }
        assertThat(s.active()).isTrue();
    }

    /** A plain stop (a restart, a reboot) says nothing beforehand: what was only in memory used to be lost. */
    @Test
    void aCopyThatIsStoppedLetsGoBeforeAnythingIsTakenDown() {
        try (var app = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            app.registerBean("link", Handover.class, () -> part("link", true));
            app.registerBean("energy", Handover.class, () -> part("energy", false));
            app.registerBean("last", AutoCloseable.class, () -> () -> said.add("taken down"));
            app.register(Standby.class);
            app.refresh();
        }
        assertThat(said).containsExactly("release link", "release energy", "taken down");
    }

    /** It answers for up to half a minute more, with nobody else there: it must not take the house back meanwhile. */
    @Test
    void aCopyThatIsStoppingNeverTakesTheHouseAgain() {
        Standby s = new Standby(this::parts, "http://127.0.0.1:9/actuator/handover");
        s.closing();
        for (int i = 0; i < Standby.GIVE_UP + 1; i++) {
            s.look();
        }
        s.handover("take");
        assertThat(s.active()).isFalse();
        assertThat(said).containsExactly("release link", "release energy");
    }

    @Test
    void aPartThatFailsKeepsNoOtherFromLettingGo() {
        Handover broken = new Handover() {
            @Override
            public void release() {
                throw new IllegalStateException("a test");
            }
        };
        Standby s = new Standby(() -> List.of(broken, part("energy", false)), "");
        s.release();
        assertThat(said).containsExactly("release energy");
    }
}
