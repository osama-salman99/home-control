package work.osmosis.homecontrol.reflex;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.placement.Placement;
import work.osmosis.homecontrol.placement.Placements;
import work.osmosis.homecontrol.reflex.Labels.Label;
import work.osmosis.homecontrol.reflex.Labels.Strength;
import work.osmosis.homecontrol.sensor.History;
import work.osmosis.homecontrol.sensor.MoreSensors;
import work.osmosis.homecontrol.sensor.Reading;
import work.osmosis.homecontrol.sensor.Recordings;

/**
 * A small model of the sensors that guesses, from each reading alone, whether someone is in the living room, in the
 * kitchen and in the bedroom, running beside the lights rule and switching nothing. Each room goes by the sensor that
 * hangs in it; a room with none, or whose own has seen too few labelled moments yet, goes by the followed one. It learns
 * from the {@link Labels} once an hour: for each label, that sensor's reading of the moment (the followed one's as kept
 * with an answer, else from the recording) and its placement. Each room has its own weights over the same few numbers: who the
 * tracker puts in the room and elsewhere, the two radars' flags and energies, and the range radar's energy per
 * distance band. Every change of its mind is kept in a file, so it can be scored against the rule.
 */
@Service
public class Occupancy {

    private static final Logger log = LoggerFactory.getLogger(Occupancy.class);

    /** One change of the model's mind about a room, and how sure it was. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Guess(long at, String room, boolean present, double chance) {
    }

    /**
     * What the model is for a room: how many labels it learned from and how many of those it now gets right; then the
     * score that counts, on the labels where the rule's view is known too: how many the model gets right when
     * tested on moments it did not learn from, against how many the rule got right; and its guess now. Then how many
     * labels say someone was in the room (too few, and a model that always says "empty" scores well), and the same
     * score on the answers to the phone's question at random moments alone, the fair sample.
     */
    public record RoomState(int learnedFrom, int right, int scored, int modelRight, int ruleRight, Double chance,
                            Boolean present, int saidIn, int fairScored, int fairModelRight, int fairRuleRight) {
    }

    /** When it last learned, and each room as it stands; empty rooms map while it has too little to go on. */
    public record State(Long trainedAt, Map<String, RoomState> rooms) {
    }

    /** The range radar's distance bands. */
    static final int GATES = 14;
    /** Each room needs this many labels of each kind before it guesses at all. */
    static final int MIN_EACH = 3;
    /** How strongly the weights are pulled to nought, so a few labels can't make it sure of anything. */
    static final double PULL = 0.02;
    /** It changes its mind about someone being there above this chance, and about nobody below one minus it. */
    static final double SURE = 0.6;
    /** The labels are cut into this many stretches of time; each is guessed by a model learned from the others. */
    static final int FOLDS = 5;
    /** A stretch being scored is guessed by a model that learned nothing from this close to it, either side. */
    static final long FOLD_GAP = 5 * 60_000;
    static final Map<Strength, Double> WEIGHT = Map.of(Strength.SAID, 1.0, Strength.STRONG, 1.0, Strength.WEAK, 0.3);
    static final Map<String, FloorPlan.Room> AREA = Map.of(Reflex.ROOM, FloorPlan.Room.LIVING_ROOM,
            Reflex.KITCHEN, FloorPlan.Room.KITCHEN, Labels.BEDROOM, FloorPlan.Room.BEDROOM);

    /** One sensor as the model reads it: now, at a past moment (null when nothing was recorded), and where it hung. */
    interface Eye {
        Reading now();

        Reading then(long at);

        /** Null while it has no place. */
        Placement place(long at);
    }

    /** What a room is guessed with: its weights, and the sensor they were learned from. */
    private record Model(double[] weights, Eye eye) {
    }

    /** The moments a room's model learns from, as one sensor saw them, oldest first. */
    private static final class Lessons {
        final List<double[]> x = new ArrayList<>();
        final List<Boolean> y = new ArrayList<>(), rule = new ArrayList<>(), asked = new ArrayList<>();
        final List<Double> w = new ArrayList<>();
        final List<Long> at = new ArrayList<>();
        int yes, no;

        boolean enough() {
            return yes >= MIN_EACH && no >= MIN_EACH;
        }
    }

    private final Labels labels;
    /** The sensor the living room goes by, and by room the ones that hang in the others. */
    private final Eye followed;
    private final Map<String, Eye> own;
    private final Path file;
    private final Supplier<Instant> clock;
    private final ObjectMapper json = new ObjectMapper();
    private Standby standby = Standby.alone();

    private final Map<String, Model> models = new HashMap<>();
    private final Map<String, int[]> fit = new HashMap<>();
    private final Map<String, Double> chance = new HashMap<>();
    private final Map<String, Boolean> present = new HashMap<>();
    private Long trainedAt;

    @Autowired
    public Occupancy(Labels labels, History history, Placements placements, MoreSensors sensors, Recordings recordings, Standby standby,
                     @Value("${home.occupancy.file:data/occupancy-guesses.jsonl}") String file) {
        this(labels, eye(history, placements::at, () -> sensors.reading(sensors.followed())),
                own(sensors, recordings, placements), file.isBlank() ? null : Path.of(file), Instant::now);
        this.standby = standby;
        sensors.watch(this::onReading);
    }

    Occupancy(Labels labels, History history, Function<Long, Placement> placement, Supplier<Reading> reading, Path file,
              Supplier<Instant> clock) {
        this(labels, eye(history, placement, reading), Map.of(), file, clock);
    }

    Occupancy(Labels labels, Eye followed, Map<String, Eye> own, Path file, Supplier<Instant> clock) {
        this.labels = labels;
        this.followed = followed;
        this.own = own;
        this.file = file;
        this.clock = clock;
    }

    /** The followed sensor. */
    private static Eye eye(History history, Function<Long, Placement> placement, Supplier<Reading> reading) {
        return new Eye() {
            @Override
            public Reading now() {
                return reading.get();
            }

            @Override
            public Reading then(long at) {
                List<History.Frame> f = history.frames(at, 0);
                return f.isEmpty() ? null : f.get(0).reading();
            }

            @Override
            public Placement place(long at) {
                return placement.apply(at);
            }
        };
    }

    /** By room, the sensor that hangs in it, for the rooms the followed one does not hang in. */
    static Map<String, Eye> own(MoreSensors sensors, Recordings recordings, Placements placements) {
        Map<String, Eye> own = new HashMap<>();
        List<MoreSensors.Entry> all = sensors.all();
        AREA.forEach((room, area) -> {
            if (all.stream().noneMatch(e -> e.followed() && e.room() == area)) {
                all.stream().filter(e -> !e.followed() && e.room() == area).findFirst()
                        .ifPresent(e -> own.put(room, further(e.number(), sensors, recordings, placements)));
            }
        });
        return own;
    }

    /** Another sensor. Its past is kept once read, as every label is looked up again each hour and the past stays as it was. */
    private static Eye further(int number, MoreSensors sensors, Recordings recordings, Placements placements) {
        Map<Long, Reading> read = new ConcurrentHashMap<>();
        return new Eye() {
            @Override
            public Reading now() {
                return sensors.reading(number);
            }

            @Override
            public Reading then(long at) {
                return read.computeIfAbsent(at, t -> recordings.at(number, t));
            }

            /** Only where it hangs now is known. */
            @Override
            public Placement place(long at) {
                return placements.others().get(number);
            }
        };
    }

    /** Learns again from every label, a couple of minutes after start-up and then hourly. */
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 120_000)
    public void train() {
        List<Label> all = labels.all();
        Map<String, Model> learned = new HashMap<>();
        Map<String, int[]> scored = new HashMap<>();
        for (String room : Labels.ROOMS) {
            Eye eye = own.get(room);
            Lessons l = eye == null ? null : lessons(all, room, eye);
            if (l == null || !l.enough()) {
                eye = followed;
                l = lessons(all, room, eye);
            }
            if (!l.enough()) {
                continue;
            }
            double[] wt = fit(l.x, l.y, l.w, PULL);
            int right = 0;
            for (int i = 0; i < l.x.size(); i++) {
                if (chance(wt, l.x.get(i)) >= 0.5 == l.y.get(i)) {
                    right++;
                }
            }
            learned.put(room, new Model(wt, eye));
            int[] vs = score(l.x, l.y, l.w, l.rule, l.asked, l.at);
            scored.put(room, new int[] {l.x.size(), right, vs[0], vs[1], vs[2], l.yes, vs[3], vs[4], vs[5]});
        }
        synchronized (this) {
            models.clear();
            models.putAll(learned);
            fit.clear();
            fit.putAll(scored);
            trainedAt = clock.get().toEpochMilli();
        }
        log.info("The shadow model learned again: {}", scored.entrySet().stream()
                .map(e -> e.getKey() + (learned.get(e.getKey()).eye() == followed ? "" : " (its own sensor)") + ": model " + e.getValue()[3] + ", rule " + e.getValue()[4] + " of "
                        + e.getValue()[2] + " right on moments the model did not learn from").toList());
        onReading();
    }

    /**
     * The model against the rule, on the labels where the rule's view is known: {how many, the model right, the rule
     * right}. The labels, oldest first, are cut into {@link #FOLDS} stretches of time and each stretch is guessed by a
     * model that learned only from the others, so it is never scored on what it learned from, nor on moments just
     * beside them. Then the same three for the answers to the phone's question at random moments alone, which are a
     * fair sample of the day where the others come mostly when the lights were wrong.
     */
    static int[] score(List<double[]> x, List<Boolean> y, List<Double> w, List<Boolean> rule) {
        return score(x, y, w, rule, java.util.Collections.nCopies(x.size(), false));
    }

    static int[] score(List<double[]> x, List<Boolean> y, List<Double> w, List<Boolean> rule, List<Boolean> asked) {
        List<Long> apart = new ArrayList<>();
        for (int i = 0; i < x.size(); i++) {
            apart.add(i * 2 * FOLD_GAP);
        }
        return score(x, y, w, rule, asked, apart);
    }

    /** As above, {@code at} saying when each label is from (oldest first), to keep {@link #FOLD_GAP} around each stretch. */
    static int[] score(List<double[]> x, List<Boolean> y, List<Double> w, List<Boolean> rule, List<Boolean> asked,
                       List<Long> at) {
        int n = x.size(), scored = 0, model = 0, ruled = 0, fair = 0, fairModel = 0, fairRule = 0;
        for (int k = 0; k < FOLDS; k++) {
            int from = k * n / FOLDS, to = (k + 1) * n / FOLDS;
            if (from == to) {
                continue;
            }
            List<double[]> tx = new ArrayList<>();
            List<Boolean> ty = new ArrayList<>();
            List<Double> tw = new ArrayList<>();
            long first = at.get(from) - FOLD_GAP, last = at.get(to - 1) + FOLD_GAP;
            for (int i = 0; i < n; i++) {
                if ((i < from || i >= to) && (at.get(i) <= first || at.get(i) >= last)) {
                    tx.add(x.get(i));
                    ty.add(y.get(i));
                    tw.add(w.get(i));
                }
            }
            double[] wt = tx.isEmpty() ? null : fit(tx, ty, tw, PULL);
            for (int i = from; i < to; i++) {
                if (rule.get(i) == null || wt == null) {
                    continue;
                }
                boolean m = chance(wt, x.get(i)) >= 0.5 == y.get(i), r = rule.get(i).equals(y.get(i));
                scored++;
                model += m ? 1 : 0;
                ruled += r ? 1 : 0;
                if (asked.get(i)) {
                    fair++;
                    fairModel += m ? 1 : 0;
                    fairRule += r ? 1 : 0;
                }
            }
        }
        return new int[] {scored, model, ruled, fair, fairModel, fairRule};
    }

    /** What is known of a room, with what this sensor said at each of those moments. */
    private Lessons lessons(List<Label> all, String room, Eye eye) {
        Lessons out = new Lessons();
        for (Label l : all) {
            if (!l.room().equals(room)) {
                continue;
            }
            Reading r = eye == followed && l.reading() != null ? l.reading() : recorded(eye, l.at());
            Placement p = r == null || !r.online() ? null : eye.place(l.at());
            if (p == null) {
                continue;
            }
            out.x.add(features(r, p, AREA.get(room)));
            out.y.add(l.present());
            out.w.add(WEIGHT.get(l.strength()));
            // Only what a person said is scored: a correction is found only where the rule was wrong, so it
            // would count against the rule by how it is found. It still teaches the model.
            out.rule.add(l.strength() == Strength.SAID ? l.rule() : null);
            out.asked.add(l.asked());
            out.at.add(l.at());
            if (l.present()) {
                out.yes++;
            } else {
                out.no++;
            }
        }
        return out;
    }

    private static Reading recorded(Eye eye, long at) {
        try {
            return eye.then(at);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Guesses each room from its sensor's newest reading, and keeps every change of mind. */
    void onReading() {
        long now = clock.get().toEpochMilli();
        List<Guess> changed = new ArrayList<>();
        synchronized (this) {
            for (Map.Entry<String, Model> e : models.entrySet()) {
                String room = e.getKey();
                Eye eye = e.getValue().eye();
                Reading r = eye.now();
                Placement p = r == null || !r.online() ? null : eye.place(now);
                if (p == null) {
                    continue;
                }
                double c = chance(e.getValue().weights(), features(r, p, AREA.get(room)));
                chance.put(room, c);
                Boolean was = present.get(room);
                boolean is = was == null ? c >= 0.5 : was ? c > 1 - SURE : c >= SURE;
                if (!Boolean.valueOf(is).equals(was)) {
                    present.put(room, is);
                    changed.add(new Guess(now, room, is, Math.round(c * 1000) / 1000.0));
                }
            }
        }
        changed.forEach(this::write);
    }

    public synchronized State state() {
        Map<String, RoomState> rooms = new LinkedHashMap<>();
        for (String room : Labels.ROOMS) {
            int[] f = fit.get(room);
            if (f != null) {
                Double c = chance.get(room);
                rooms.put(room, new RoomState(f[0], f[1], f[2], f[3], f[4], c == null ? null : Math.round(c * 100) / 100.0, present.get(room),
                        f[5], f[6], f[7], f[8]));
            }
        }
        return new State(trainedAt, rooms);
    }

    private void write(Guess g) {
        if (file == null || !standby.active()) {
            return;
        }
        try {
            if (file.toAbsolutePath().getParent() != null) {
                Files.createDirectories(file.toAbsolutePath().getParent());
            }
            Files.writeString(file, json.writeValueAsString(g) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not keep the shadow model's guess in {}: {}", file, e.getMessage());
        }
    }

    /** The numbers the model weighs for {@code room}: a constant one first, then each between nought and one. */
    static double[] features(Reading r, Placement p, FloorPlan.Room room) {
        double[] f = new double[1 + 4 + 3 + 5 + 2 * GATES];
        int i = 0;
        f[i++] = 1;
        int in = 0, clearly = 0, elsewhere = 0;
        boolean moving = false;
        if (r.tracker() != null && r.tracker().targets() != null) {
            for (Reading.Target t : r.tracker().targets()) {
                double[] spot = p.floor(t.x(), t.y());
                FloorPlan.Room a = FloorPlan.room(spot);
                if (a == room) {
                    in++;
                    moving |= t.speed() != 0;
                } else if (a != FloorPlan.Room.NONE) {
                    elsewhere++;
                }
                if (FloorPlan.clearlyIn(spot) == room) {
                    clearly++;
                }
            }
        }
        f[i++] = Math.min(in, 3) / 3.0;
        f[i++] = Math.min(clearly, 3) / 3.0;
        f[i++] = Math.min(elsewhere, 3) / 3.0;
        f[i++] = moving ? 1 : 0;
        Reading.Tracker t = r.tracker();
        f[i++] = t != null && t.presence() ? 1 : 0;
        f[i++] = t != null && t.moving() ? 1 : 0;
        f[i++] = t != null && t.still() ? 1 : 0;
        Reading.Range g = r.range();
        f[i++] = g != null && g.presence() ? 1 : 0;
        f[i++] = g != null && g.moving() ? 1 : 0;
        f[i++] = g != null && g.still() ? 1 : 0;
        f[i++] = g == null || g.moveEnergy() == null ? 0 : g.moveEnergy() / 100.0;
        f[i++] = g == null || g.stillEnergy() == null ? 0 : g.stillEnergy() / 100.0;
        for (List<Integer> gates : g == null ? List.<List<Integer>>of(List.of(), List.of())
                : java.util.Arrays.asList(g.moveGates(), g.stillGates())) {
            for (int k = 0; k < GATES; k++) {
                Integer e = gates == null || k >= gates.size() ? null : gates.get(k);
                f[i++] = e == null ? 0 : Math.min(100, Math.max(0, e)) / 100.0;
            }
        }
        return f;
    }

    /** The chance someone is there, given the weights and the numbers. */
    static double chance(double[] w, double[] f) {
        double z = 0;
        for (int i = 0; i < w.length; i++) {
            z += w[i] * f[i];
        }
        return 1 / (1 + Math.exp(-z));
    }

    /**
     * Weights that best tell the yeses from the noes (logistic regression), each label counting by its weight, all
     * but the constant pulled toward nought by {@code pull}. Plain gradient descent: a few hundred labels at most.
     */
    static double[] fit(List<double[]> x, List<Boolean> y, List<Double> weight, double pull) {
        int n = x.size(), d = x.get(0).length;
        double total = weight.stream().mapToDouble(Double::doubleValue).sum();
        double[] w = new double[d];
        double step = 0.5;
        for (int it = 0; it < 3000; it++) {
            double[] grad = new double[d];
            for (int j = 0; j < n; j++) {
                double[] f = x.get(j);
                double err = (chance(w, f) - (y.get(j) ? 1 : 0)) * weight.get(j);
                for (int k = 0; k < d; k++) {
                    grad[k] += err * f[k];
                }
            }
            for (int k = 0; k < d; k++) {
                double g = grad[k] / total + (k == 0 ? 0 : pull * w[k]);
                w[k] -= step * g;
            }
        }
        return w;
    }
}
