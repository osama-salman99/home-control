package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.AccessRecheck;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;

/** The login service's privileges, read through the seam: everything for the owner, the lights for a guest. */
class PrivilegeAccessTest {

    private final PrivilegeAccess access = new PrivilegeAccess(new AccessRecheck());

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private static void signIn(String user, String... held) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                user, null, java.util.Arrays.stream(held).map(SimpleGrantedAuthority::new).toList()));
    }

    @Test
    void theOwnerMayDoEverythingAndIsNoGuest() {
        signIn("owner", "*");
        assertThat(access.has(Access.LIGHTS)).isTrue();
        assertThat(access.has(Access.VIEW)).isTrue();
        assertThat(access.has(Access.EDIT)).isTrue();
        assertThat(access.guest()).isNull();
    }

    @Test
    void aGuestMaySwitchTheLightsAndIsNeverKnownByTheirSignInName() {
        signIn("alice", "home-control:lights");
        assertThat(access.has(Access.LIGHTS)).isTrue();
        assertThat(access.has(Access.VIEW)).isFalse();
        assertThat(access.has(Access.EDIT)).isFalse();
        // This sign-in carries no account id (the real ones do: GuestAccessTest). The name is no stand-in for it.
        assertThat(access.guest()).isEqualTo(Access.NO_ID);
    }

    @Test
    void nobodySignedInMayDoNothing() {
        assertThat(access.has(Access.LIGHTS)).isFalse();
        assertThat(access.guest()).isNull();
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken("key", "anonymousUser",
                List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
        assertThat(access.has(Access.LIGHTS)).isFalse();
        assertThat(access.guest()).isNull();
        assertThat(access.holder().stillHas(Access.LIGHTS)).isFalse();
    }

    @Test
    void aStreamsHolderIsStillKnownAfterTheRequestHasEnded() {
        signIn("alice", "home-control:lights");
        Access.Holder guest = access.holder();
        SecurityContextHolder.clearContext();
        assertThat(guest.stillHas(Access.LIGHTS)).isTrue();
        assertThat(guest.stillHas(Access.VIEW)).isFalse();
    }
}
