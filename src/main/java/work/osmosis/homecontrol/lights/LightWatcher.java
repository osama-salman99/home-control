package work.osmosis.homecontrol.lights;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import work.osmosis.homecontrol.lights.LightState.Wanted;

/**
 * Makes the bulbs match the {@link LightState}, and is the only part of the app that sends a light an order. It sends
 * each change of the State as it is made, and then keeps at it until the bulbs have taken it:
 * <ul>
 * <li>A bulb that shows something else a few seconds on is sent its order again, twice at most, and only for ten
 * seconds after its fade: a switch or the bulb maker's app used later is never fought. (A colour scene goes bulb by
 * bulb and can take seconds to land over weak links, after a newer order that went to the room as one message.)
 * <li>A bulb a message could not reach is sent it again once it is heard from: by this copy, by the next one, or after
 * the connection to the house came back.
 * </ul>
 * Until a bulb has answered an order, the house is shown, and decided on, as that order leaves it.
 */
final class LightWatcher implements LightGateway.Reach {

    private static final Logger log = LoggerFactory.getLogger(LightWatcher.class);

    /**
     * How recent a bulb's last order must be to count as missed when it then cannot be reached. A room's order goes out
     * as one broadcast that a bulb off the network misses without a word; only the check after it fails. A bulb that
     * drops off the network for a while as its room is switched off would otherwise come back on and stay on.
     */
    static final long MISSED_MS = 60_000;
    /**
     * How long an order owed since before the app last connected still goes to a bulb, and then only to one that was
     * silent all along: any other was heard while nobody listened, and may have been set since by someone. Never a
     * light that switches by itself for something asked hours ago.
     */
    static final long LEFT_MS = Held.KEEP.toMillis();

    private final LightGateway gateway;
    private final LightState state;
    private final LongSupplier clock;
    /** The order each bulb last showed it had taken. */
    private final Map<String, Wanted> answered = new ConcurrentHashMap<>();
    /** Bulbs owed something from before, that Zigbee2MQTT called offline or could not reach on this connection. */
    private final Set<String> silent = ConcurrentHashMap.newKeySet();
    /** Told which bulbs were just sent what they should be once more: what they say next is the app's doing, nobody's hand. */
    private volatile Consumer<List<String>> resent = bulbs -> {
    };

    LightWatcher(LightGateway gateway, LightState state, LongSupplier clock) {
        this.gateway = gateway;
        this.state = state;
        this.clock = clock;
        state.listen(this::changed);
        gateway.reach(this);
        gateway.listen(() -> answers(gateway.house()));
    }

    /** {@code resent} hears of every bulb sent what it should be once more. */
    void onResend(Consumer<List<String>> resent) {
        this.resent = resent;
    }

    /** The State changed: its orders go out, in the order they were decided. */
    private void changed(LightState.Step step) {
        step.orders().forEach((target, change) -> {
            gateway.send(target, change);
            for (String n : step.bulbs().get(target)) {
                answered.remove(n);
                if (gateway.unreachable(n)) {
                    // Nothing goes to it for now: it gets this once it answers.
                    Wanted w = state.of(n);
                    if (w != null && !w.owed()) {
                        state.note(n, w, w.owing(true, false));
                    }
                }
            }
        });
    }

    /** The house taken again, or read again from the disk: nothing heard before counts as an answer. */
    void fresh() {
        answered.clear();
        silent.clear();
    }

    /**
     * {@code house} with every bulb that has not answered its last order yet as that order leaves it. A bulb takes up to a
     * second to answer, and whoever goes by what it said before decides on the past: a kitchen walked into 0.1 s after its
     * "off" was taken to be lit still, and stayed dark (2026-12-29). Once a bulb has answered, or has not for
     * {@link Lights#SETTLE_UNTIL}, or is away, it is as it says.
     */
    House asTold(House house, long now) {
        answers(house);
        List<Light> all = house.lights(), told = null;
        for (int i = 0; i < all.size(); i++) {
            Light l = all.get(i);
            Wanted w = open(l.name(), now);
            if (w != null && !Boolean.FALSE.equals(l.online())) {
                if (told == null) {
                    told = new ArrayList<>(all);
                }
                told.set(i, w.on(l));
            }
        }
        return told == null ? house : new House(house.link(), house.linkSince(), house.rooms(), List.copyOf(told));
    }

    /** Whether {@code bulb} is lit: as it was last told until it has answered, then as it says. */
    boolean lit(House house, String bulb, long now) {
        answers(house);
        Wanted w = open(bulb, now);
        if (w != null && w.on() != null) {
            return w.on();
        }
        Light l = house.light(bulb);
        return l != null && Boolean.TRUE.equals(l.on());
    }

    /** What {@code bulb} was told and has not answered yet; null when there is nothing. */
    private Wanted open(String bulb, long now) {
        Wanted w = state.of(bulb);
        return w == null || now - w.at() > Lights.SETTLE_UNTIL || w.equals(answered.get(bulb)) ? null : w;
    }

    /** Notes which bulbs show what they were last told: from then on they are as they say, whoever changes them. */
    private void answers(House house) {
        long now = clock.getAsLong();
        for (Light l : house.lights()) {
            Wanted w = state.of(l.name());
            if (w != null && now - w.at() <= Lights.SETTLE_UNTIL && l.on() != null && w.shownBy(l)) {
                answered.put(l.name(), w);
            }
        }
    }

    /** Sends each bulb its order again if, a few seconds on, it still shows something else. Returns their names. */
    List<String> settle(long now) {
        synchronized (state) {
            return settling(now);
        }
    }

    private List<String> settling(long now) {
        List<String> again = new ArrayList<>();
        House house = null;
        for (Map.Entry<String, Wanted> e : state.all().entrySet()) {
            Wanted w = e.getValue();
            long age = now - w.at();
            if (age > Lights.SETTLE_UNTIL) {
                continue;
            }
            if (house == null) {
                house = gateway.house();
            }
            if (house.link() != Link.CONNECTED || age < Lights.SETTLE_SWITCH_FROM || w.tries() >= Lights.SETTLE_TRIES
                    || (w.tries() > 0 && now - w.tried() < Lights.SETTLE_GAP)) {
                continue;
            }
            Light l = house.light(e.getKey());
            if (l == null || Boolean.FALSE.equals(l.online()) || w.shownBy(l)) {
                continue;
            }
            boolean switchedWrong = w.on() != null && l.on() != null && !w.on().equals(l.on());
            // A bulb a message could not reach gets its order once it answers.
            if ((age < Lights.SETTLE_FROM && !switchedWrong) || gateway.busy(e.getKey())
                    || !state.note(e.getKey(), w, w.triedAt(now))) {
                continue;
            }
            gateway.send(e.getKey(), w.change());
            again.add(e.getKey());
        }
        if (!again.isEmpty()) {
            resent.accept(again);
        }
        return again;
    }

    /** A message could not reach {@code bulb}: what it was last told may be what it missed. */
    @Override
    public void unreachable(String bulb) {
        Wanted w = state.of(bulb);
        if (w == null) {
            return;
        }
        if (w.owed()) {
            if (w.left()) {
                silent.add(bulb);
            }
        } else if (clock.getAsLong() - w.at() <= MISSED_MS && state.note(bulb, w, w.owing(true, false))) {
            log.info("{} may have missed its last order: it gets it again once it answers", bulb);
        }
    }

    /** Zigbee2MQTT calls {@code bulb} offline. */
    @Override
    public void away(String bulb) {
        Wanted w = state.of(bulb);
        if (w != null && w.owed() && w.left()) {
            silent.add(bulb);
        }
    }

    /** {@code bulb} said how it is: it can be reached, so what it is owed goes now. */
    @Override
    public void heard(String bulb) {
        // In one step with the State, as every send is: an order owed never lands after a newer decision.
        synchronized (state) {
            Wanted w = state.of(bulb);
            if (w == null || !w.owed()) {
                return;
            }
            long age = clock.getAsLong() - w.at();
            boolean all = silent.remove(bulb);
            state.note(bulb, w, w.owing(false, false));
            if (w.left() && age > MISSED_MS && !(all && age <= LEFT_MS)) {
                log.info("Dropping an order {} never took: it was heard since", bulb);
                return;
            }
            log.info("{} answers again: sending what it should be", bulb);
            again(bulb, w.change());
        }
    }

    /** {@code bulb} was sent nothing for a while and still says nothing: its order goes anyway, and again once it is heard from. */
    @Override
    public void stillSilent(String bulb) {
        synchronized (state) {
            Wanted w = state.of(bulb);
            if (w == null || !w.owed() || w.left()) {
                return;
            }
            log.info("{} still silent: sending what it should be", bulb);
            again(bulb, w.change());
        }
    }

    /** The connection to the house dropped: whatever is still owed is from before whatever happens there meanwhile. */
    @Override
    public void lost() {
        silent.clear();
        state.sinceBefore();
    }

    private void again(String bulb, Change change) {
        try {
            gateway.send(bulb, change);
            resent.accept(List.of(bulb));
        } catch (RuntimeException e) {
            log.debug("Could not send {} what it should be: {}", bulb, e.getMessage());
        }
    }
}
