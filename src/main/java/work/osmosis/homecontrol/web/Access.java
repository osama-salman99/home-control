package work.osmosis.homecontrol.web;

/**
 * What the person asking may do here. Every privilege check in the app's own code goes through this, so where the
 * answer comes from is decided in one place: the login service's privileges, where the owner holds everything and a
 * guest the lights alone.
 */
public interface Access {

    /** See and switch the lights, and pick scenes: what a guest gets. */
    String LIGHTS = "home-control:lights";
    /** See everything else: the sensor, the air, the speaker, the history, the settings. */
    String VIEW = "home-control:view";
    /** Change the settings and the speaker, and tell the sensor things. */
    String EDIT = "home-control:edit";
    /** Any privilege here at all: the page itself and its form token. */
    String ANY = "home-control:*";

    /** Whether the person making the request now holds {@code privilege}. */
    boolean has(String privilege);

    /** The person making the request now, kept so a stream that stays open can ask about them again later. */
    Holder holder();

    /** What {@link #guest()} answers for a guest whose sign-in came without an account id. */
    String NO_ID = "unknown";

    /**
     * The account id of the guest making the request now; null for the owner, and for nobody signed in. The id and
     * not the sign-in name: whatever is kept for a person is kept under this, since a name is free again once its
     * account is removed.
     */
    String guest();

    /** One person, asked about again while their stream is open. */
    interface Holder {

        /** Whether they still hold {@code privilege}: false once the owner has taken it away. */
        boolean stillHas(String privilege);
    }
}
