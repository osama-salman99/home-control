package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.AccessRecheck;
import eu.osmosis.auth.core.OsmosisAuthentication;
import eu.osmosis.auth.core.Privileges;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * The login service's answer: the owner holds every privilege, a guest what the owner gave them. A stream asks
 * again through {@link AccessRecheck}, which hears of a guest losing the lights within about 15 seconds.
 */
@Component
class PrivilegeAccess implements Access {

    private final AccessRecheck recheck;

    PrivilegeAccess(AccessRecheck recheck) {
        this.recheck = recheck;
    }

    @Override
    public boolean has(String privilege) {
        return Privileges.has(privilege);
    }

    @Override
    public Holder holder() {
        Authentication who = SecurityContextHolder.getContext().getAuthentication();
        return privilege -> who != null && recheck.stillHas(who, privilege);
    }

    @Override
    public String guest() {
        Authentication who = SecurityContextHolder.getContext().getAuthentication();
        if (who == null || !who.isAuthenticated() || who instanceof AnonymousAuthenticationToken) {
            return null;
        }
        // Only the owner holds everything.
        if (Privileges.has(who, Privileges.ALL)) {
            return null;
        }
        return who instanceof OsmosisAuthentication signedIn ? signedIn.id().orElse(NO_ID) : NO_ID;
    }
}
