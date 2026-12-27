package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import work.osmosis.homecontrol.lights.LightGateway;
import work.osmosis.homecontrol.lights.Lights;
import work.osmosis.homecontrol.lights.SceneUse;
import work.osmosis.homecontrol.notify.AirAlert;
import work.osmosis.homecontrol.reflex.Daylight;
import work.osmosis.homecontrol.notify.LeftOnAlert;
import work.osmosis.homecontrol.reflex.People;
import work.osmosis.homecontrol.reflex.Reflex;
import work.osmosis.homecontrol.sensor.HomeAir;
import work.osmosis.homecontrol.sensor.HomePresence;
import work.osmosis.homecontrol.sensor.Sensors;
import work.osmosis.homecontrol.laundry.Laundry;
import work.osmosis.homecontrol.laundry.Machine;
import work.osmosis.homecontrol.speaker.Speaker;
import work.osmosis.homecontrol.speaker.SpeakerGateway;

/**
 * The house as a live stream: the whole house at once when a page connects, then again shortly after
 * anything changes. A slider sweep changes the bulbs many times a second, so changes are gathered for a
 * moment and sent as one. The speaker, once the Pi has reported one, comes alongside as its own event, and so do the washer and dryer, and so
 * does a short summary of the radar sensor, sent only when it changes (its full readings have their own stream),
 * and the lights rule that follows it, and which area of the floor plan each person the sensor sees is in, for
 * the card's small map of the home.
 *
 * <p>A guest, who may only see and switch the lights, gets a stream of the house, of whether the rooms follow
 * the sensor, and of the five favourite scenes its hold ring offers (a guest may set scenes): nothing of the speaker, the sensor, the air or the rest of the rules, and each only when it has
 * changed, so not even the moment of a change elsewhere reaches them. Every stream is asked about again every few seconds and ends once its person no
 * longer holds what it was opened with; the page then reconnects and is told no.
 */
@RestController
public class Events {

    /** More open pages than one household could have; past it something is wrong. */
    static final int MAX_STREAMS = 20;
    /** Guests' pages have an allowance of their own, so they can never use up the owner's. */
    static final int MAX_GUEST_STREAMS = 10;
    private static final long GATHER_MS = 120;
    /** Cloudflare closes a connection that is quiet for 100 seconds. */
    private static final long HEARTBEAT_SECONDS = 20;

    private final Lights lights;
    private final SpeakerGateway speaker;
    private final Laundry laundry;
    private final Sensors sensors;
    private final HomeAir homeAir;
    private final Reflex reflex;
    private final People people;
    private final HomePresence presence;
    private final AirAlert air;
    private final LeftOnAlert leftOn;
    private final Daylight daylight;
    private final Access access;
    private final SceneUse used;
    /** The summary last sent, so the sensor's many small changes go out only when the card would change. */
    private volatile Sensors.Summary sentSummary;
    /** The whole home's air and light last sent, likewise. */
    private volatile HomeAir.Now sentAir;
    /** The areas last sent, likewise. */
    private volatile List<String> sentWhere = List.of();
    private volatile List<HomePresence.Status> sentSensors = List.of();
    /** The brightest daytime minute last sent: it moves only when a brighter minute comes along. */
    private volatile Float sentBrightest;
    private final Set<Stream> streams = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "house-events");
        t.setDaemon(true);
        return t;
    });
    /** Its own thread, so asking the login service about someone never holds up the house's changes. */
    private final ScheduledExecutorService rechecker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "house-events-recheck");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> pending;

    /** One open page: the stream, whose it is, and whether it shows the whole house or the lights alone. */
    private static final class Stream {
        final SseEmitter emitter;
        final Access.Holder holder;
        final boolean whole;
        /** On a guest's page: the house it last got, so it hears again only when the lights change. */
        volatile Lights.View house;
        /** On a guest's page: whether the rooms followed the sensor when it was last told. */
        volatile Reflex.Following following;
        /** The round menu's five scenes as this page last got them, so it hears again only when they change. */
        volatile List<String> used;

        Stream(SseEmitter emitter, Access.Holder holder, boolean whole) {
            this.emitter = emitter;
            this.holder = holder;
            this.whole = whole;
        }

        /** What the stream was opened with, and must still be held for it to stay open. */
        String needs() {
            return whole ? Access.VIEW : Access.LIGHTS;
        }
    }

    public Events(LightGateway gateway, Lights lights, SpeakerGateway speaker, Sensors sensors, HomeAir homeAir, Reflex reflex, People people,
                  HomePresence presence, AirAlert air,
                  LeftOnAlert leftOn, Daylight daylight, Access access, Laundry laundry, SceneUse used,
                  @Value("${home.events.recheck-seconds:5}") long recheckSeconds) {
        this.access = access;
        this.used = used;
        this.daylight = daylight;
        this.lights = lights;
        this.speaker = speaker;
        this.laundry = laundry;
        this.sensors = sensors;
        this.homeAir = homeAir;
        this.reflex = reflex;
        this.people = people;
        this.presence = presence;
        this.air = air;
        this.leftOn = leftOn;
        gateway.listen(this::changed);
        // A look kept for a dark bulb changes nothing at the house, and the page shows it all the same.
        lights.listen(this::changed);
        if (speaker != gateway) {
            speaker.listen(this::changed);
        }
        homeAir.watch(this::sensorChanged);
        reflex.listen(this::changed);
        air.listen(this::changed);
        leftOn.listen(this::changed);
        daylight.listen(this::changed);
        laundry.listen(this::changed);
        used.listen(this::changed);
        timer.scheduleAtFixedRate(this::heartbeat, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        rechecker.scheduleWithFixedDelay(this::recheck, recheckSeconds, recheckSeconds, TimeUnit.SECONDS);
    }

    @RequiresPrivilege({Access.LIGHTS, Access.VIEW})
    @GetMapping(path = "/api/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events() {
        boolean whole = access.has(Access.VIEW);
        if (!whole && !access.has(Access.LIGHTS)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "no access");
        }
        if (open(whole) >= (whole ? MAX_STREAMS : MAX_GUEST_STREAMS)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Too many open pages");
        }
        SseEmitter emitter = new SseEmitter(0L);
        Stream stream = new Stream(emitter, access.holder(), whole);
        Lights.View house = lights.view();
        stream.house = house;
        streams.add(stream);
        emitter.onCompletion(() -> streams.remove(stream));
        emitter.onTimeout(() -> streams.remove(stream));
        emitter.onError(e -> streams.remove(stream));
        send(stream, SseEmitter.event().name("house").data(house, MediaType.APPLICATION_JSON));
        List<String> five = used.top();
        stream.used = five;
        send(stream, SseEmitter.event().name("used").data(five, MediaType.APPLICATION_JSON));
        if (!whole) {
            Reflex.Following following = reflex.following();
            stream.following = following;
            send(stream, SseEmitter.event().name("follow").data(following, MediaType.APPLICATION_JSON));
            return emitter;
        }
        Speaker s = speaker.speaker();
        if (s != null) {
            send(stream, SseEmitter.event().name("speaker").data(s, MediaType.APPLICATION_JSON));
        }
        List<Machine> machines = laundry.machines();
        if (!machines.isEmpty()) {
            send(stream, SseEmitter.event().name("laundry").data(machines, MediaType.APPLICATION_JSON));
        }
        Sensors.Summary summary = sensors.summary();
        // Before the sensor, whose word draws the two tiles.
        send(stream, SseEmitter.event().name("homeair").data(homeAir.now(), MediaType.APPLICATION_JSON));
        if (summary != null) {
            send(stream, SseEmitter.event().name("sensor").data(summary, MediaType.APPLICATION_JSON));
        }
        send(stream, SseEmitter.event().name("sensors").data(presence.sensors(), MediaType.APPLICATION_JSON));
        send(stream, SseEmitter.event().name("reflex").data(reflex.state(), MediaType.APPLICATION_JSON));
        send(stream, SseEmitter.event().name("where").data(where(), MediaType.APPLICATION_JSON));
        send(stream, SseEmitter.event().name("air").data(air.levels(), MediaType.APPLICATION_JSON));
        send(stream, SseEmitter.event().name("lefton").data(leftOn.settings(), MediaType.APPLICATION_JSON));
        // Before the daylight plan, which ends the opening: the light tile's bar is drawn against it from the start.
        send(stream, SseEmitter.event().name("brightest").data(new SensorHistory.Brightest(daylight.brightestDay()), MediaType.APPLICATION_JSON));
        send(stream, SseEmitter.event().name("daylight").data(daylight.plan(), MediaType.APPLICATION_JSON));
        return emitter;
    }

    /** How many pages are open: whole-house ones, or guests'. */
    int open(boolean whole) {
        return (int) streams.stream().filter(s -> s.whole == whole).count();
    }

    /**
     * Ends the open streams as soon as shutdown begins. The web server waits for every running request before
     * it stops, and a stream never finishes by itself, so ending them only when the beans are destroyed held
     * every restart for the server's full 30 seconds; the deploy gave up on it and rolled back. Pages reconnect
     * by themselves.
     */
    @EventListener(ContextClosedEvent.class)
    void stop() {
        timer.shutdownNow();
        rechecker.shutdownNow();
        streams.forEach(s -> s.emitter.complete());
    }

    /**
     * Ends every stream whose person no longer holds what it was opened with: a guest the owner has taken the lights
     * from, or someone who may no longer see the whole house. A question that fails counts as no; the page simply
     * reconnects and is asked afresh.
     */
    void recheck() {
        for (Stream s : streams) {
            boolean still;
            try {
                still = s.holder.stillHas(s.needs());
            } catch (RuntimeException e) {
                still = false;
            }
            if (!still) {
                streams.remove(s);
                s.emitter.complete();
            }
        }
    }

    private synchronized void changed() {
        if (pending == null || pending.isDone()) {
            pending = timer.schedule(this::broadcast, GATHER_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void sensorChanged() {
        Sensors.Summary next = sensors.summary();
        if ((next != null && !next.equals(sentSummary)) || !homeAir.now().equals(sentAir) || !where().equals(sentWhere)
                || !presence.sensors().equals(sentSensors)) {
            changed();
        }
    }

    /** The area each person any sensor sees is in, in a steady order so a reordering alone sends nothing. */
    private List<String> where() {
        return people.areas();
    }

    private void broadcast() {
        Lights.View house = lights.view();
        Speaker s = speaker.speaker();
        List<Machine> machines = laundry.machines();
        Sensors.Summary summary = sensors.summary();
        sentSummary = summary;
        HomeAir.Now whole = homeAir.now();
        sentAir = whole;
        Reflex.State rule = reflex.state();
        AirAlert.Levels levels = air.levels();
        LeftOnAlert.Settings left = leftOn.settings();
        Daylight.Plan plan = daylight.plan();
        Float brightest = daylight.brightestDay();
        boolean brighter = !Objects.equals(brightest, sentBrightest);
        sentBrightest = brightest;
        List<String> where = where();
        sentWhere = where;
        List<HomePresence.Status> each = presence.sensors();
        sentSensors = each;
        Reflex.Following following = reflex.following();
        List<String> five = used.top();
        for (Stream e : streams) {
            if (!five.equals(e.used)) {
                e.used = five;
                send(e, SseEmitter.event().name("used").data(five, MediaType.APPLICATION_JSON));
            }
            if (!e.whole) {
                if (!house.equals(e.house)) {
                    e.house = house;
                    send(e, SseEmitter.event().name("house").data(house, MediaType.APPLICATION_JSON));
                }
                if (!following.equals(e.following)) {
                    e.following = following;
                    send(e, SseEmitter.event().name("follow").data(following, MediaType.APPLICATION_JSON));
                }
                continue;
            }
            send(e, SseEmitter.event().name("house").data(house, MediaType.APPLICATION_JSON));
            if (s != null) {
                send(e, SseEmitter.event().name("speaker").data(s, MediaType.APPLICATION_JSON));
            }
            if (!machines.isEmpty()) {
                send(e, SseEmitter.event().name("laundry").data(machines, MediaType.APPLICATION_JSON));
            }
            send(e, SseEmitter.event().name("homeair").data(whole, MediaType.APPLICATION_JSON));
            if (summary != null) {
                send(e, SseEmitter.event().name("sensor").data(summary, MediaType.APPLICATION_JSON));
            }
            send(e, SseEmitter.event().name("sensors").data(each, MediaType.APPLICATION_JSON));
            send(e, SseEmitter.event().name("reflex").data(rule, MediaType.APPLICATION_JSON));
            send(e, SseEmitter.event().name("where").data(where, MediaType.APPLICATION_JSON));
            send(e, SseEmitter.event().name("air").data(levels, MediaType.APPLICATION_JSON));
            send(e, SseEmitter.event().name("lefton").data(left, MediaType.APPLICATION_JSON));
            if (brighter) {
                send(e, SseEmitter.event().name("brightest").data(new SensorHistory.Brightest(brightest), MediaType.APPLICATION_JSON));
            }
            send(e, SseEmitter.event().name("daylight").data(plan, MediaType.APPLICATION_JSON));
        }
    }

    private void heartbeat() {
        for (Stream e : streams) {
            send(e, SseEmitter.event().comment("still here"));
        }
    }

    private void send(Stream stream, SseEmitter.SseEventBuilder event) {
        try {
            stream.emitter.send(event);
        } catch (IOException | IllegalStateException e) {
            streams.remove(stream);
            stream.emitter.completeWithError(e);
        }
    }
}
