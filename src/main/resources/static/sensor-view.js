// What the radar sensors see, drawn in the home they hang in, each in its room's colour. Loaded only when the view is opened.
//
// A sensor hangs high up, looking across a room. Its tracker (LD2450) places up to three people on the floor while they
// move a little; its range radar (LD2412) has no sense of direction and only says how far away something still is. So
// the home is drawn to scale, the fan of floor each tracker can see is cut off by the walls and let through the door
// gaps, each person is drawn where each tracker puts them (two sensors seeing one person draw two figures, a step
// apart), a still echo is an arc at its distance, and the floor that has been walked on fills in over time. A strip
// along the bottom holds the last 24 hours of the recording: drag along it to look back, press play to watch it unfold.
import * as THREE from '/vendor/three-0.170.0.module.min.js';
// The floor plan, at the same version as this file (the page loads both as ?v=<release>), so a new release never
// mixes with an old cached copy and the page and this view share the one module.
const { WIDTH, DEPTH, INNER, WALLS, GLAZING, AREAS, OTHER_ROOMS, areaAt } = await import('/flat.js' + new URL(import.meta.url).search);
// The last days to look back through, as each sensor's own view has them.
const { timeline, CLOCK, REPLAY, STRIP } = await import('/timeline.js' + new URL(import.meta.url).search);

const TRACKER_HALF = Math.PI / 3;      // the tracker sees 60 degrees either side
const RANGE_HALF = Math.PI * 75 / 180; // the range radar 75
const REACH = 6;                       // metres the tracker reaches
const SAME_M = 1.2;                    // two sensors seeing someone this near each other see the same person
// Where a sensor is, in metres from the plan's top-left corner: +x to the right, +z down, y up, and the way it faces.
// Home Control keeps them all, as the calibration walk placed them (/api/sensor/placement), with how far each leans
// sideways, in degrees with its right side dipped, and what its tracker reads wrong (offset, bearing). Until that answers, the living room's is at the server's neutral first spot
// (Placement.FIRST): the top-left corner, two metres up, facing diagonally across the floor.
// The radars measure straight-line distance from up there; a body's middle is about a metre off the floor (drop).
function placed(p) {
  const facing = p.facing * Math.PI / 180;
  const ahead = { x: Math.cos(facing), z: Math.sin(facing) };
  return { x: p.x, z: p.z, height: p.height, facing, ahead, right: { x: -ahead.z, z: ahead.x }, drop: Math.max(0, p.height - 1), lean: (p.lean || 0) * Math.PI / 180, offset: p.offset || 0, bearing: p.bearing || 1 };
}
let placement = null;
// Every sensor with a known place: its number, its room's name and colour, where it hangs (place) and where it hung at
// the moment shown (shown): a moment from before the living room's was moved is drawn from where it was then.
let eyes = [];
const TONES = { LIVING_ROOM: ['--living', '#FF6F5E'], BEDROOM: ['--bedroom', '#A48BFF'], KITCHEN: ['--kitchen', '#3FD0B4'] };

// Where the living room's sensor stood at a moment: after the last move before it, or before the first one it knows.
function placedAt(t, now) {
  const moves = placement ? placement.recalibrations : [];
  const after = moves.find((m) => m.movedAt <= t);
  if (after) { return after === moves[0] ? now : placed(after.to); }
  return moves.length ? placed(moves[moves.length - 1].from) : now;
}

function usePlaces(p, list) {
  placement = p;
  const others = p && p.others || {};
  const order = AREAS.map((a) => a.id);
  const rank = (s) => (order.indexOf(s.room) + order.length + 1) % (order.length + 1);
  eyes = (list && list.length ? list : [{ number: 1, followed: true, room: 'LIVING_ROOM' }]).map((s) => {
    const at = s.followed ? (p ? p.placement : { x: 0.3, z: 0.3, height: 2, facing: 45 }) : others[s.number];
    const area = AREAS.find((a) => a.id === s.room);
    const place = at && placed(at);
    return place && { n: s.number, followed: s.followed, room: s.room, name: area ? area.name : 'Sensor ' + s.number, place, shown: place };
  }).filter(Boolean).sort((a, b) => rank(a) - rank(b) || a.n - b.n);
}

const ask = (url) => fetch(url, { credentials: 'same-origin' }).then((r) => (r.ok ? r.json() : null)).catch(() => null);
const loadPlaces = () => Promise.all([ask('/api/sensor/placement'), ask('/api/sensors')]);
// Someone near an outer wall is pulled onto it by the tracker (their echo and the wall's reflection
// of it merge), however far from it they stand. A body cannot be in a wall, so nobody is drawn closer than this.
const WALL_GAP = 0.6;
const WALL_H = 0.5;
const CONTROLS_PX = 54;                                // the strip along the top of the picture its controls float in                                      // walls drawn low, like a model, so every room shows
// What the tracker's view is cut off by: every wall, and the inside of the outer walls (windows are glass to the
// eye, not to the floor the sensor watches).
const CLIP = WALLS.concat([[INNER.x0, INNER.z0, INNER.x1, INNER.z0], [INNER.x1, INNER.z0, INNER.x1, INNER.z1],
  [INNER.x1, INNER.z1, INNER.x0, INNER.z1], [INNER.x0, INNER.z1, INNER.x0, INNER.z0]]);
const TRAIL_MS = 8000;
const HERE = '#ffd84a';                // the user's dot, where they say they are
const GRAB_M = 0.5;                    // a finger this near the dot moves it instead of turning the view
const TAP_PX = 8;                      // a finger that moves less than this is a tap
const TAP_MS = 600;                    // and lifts again within this
const SAVED_MS = 2000;                 // a saved dot stays this long, then goes
const TRAIL_POINTS = 80;               // five readings a second for eight seconds, with room to spare

let view = null;

// Drawn into the page's own sheet: the scene and its controls in host, what is seen as chips in sayEl.
export function open(host, sayEl) {
  if (view) { return; }
  const mine = view = {};
  loadPlaces().then(([p, list]) => {
    // Put away before it was drawn, or put away and opened again since: only the latest opening draws.
    if (view !== mine || !host.isConnected) { if (view === mine) { view = null; } return; }
    usePlaces(p, list);
    view = build(host, sayEl);
  });
}

export function close() {
  if (view && view.close) { view.close(); }
  view = null;
}

function css(name, fallback) {
  const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  return v || fallback;
}

// Distance along the floor for a straight-line distance from the sensor.
function across(r, p) { return Math.sqrt(Math.max(0, r * r - p.drop * p.drop)); }

// A tracker position (x to its right, y ahead) put on the home's floor, kept off the outer walls.
function toFloor(x, y, p) {
  // As Placement.floor on the server: first the distance and the direction as they really are, then a sensor that leans puts part of the depth below it into the sideways reading.
  const r = Math.hypot(x, y) + p.offset, a = Math.atan2(x, y) * p.bearing;
  x = r * Math.sin(a);
  y = r * Math.cos(a);
  const right = (x - p.drop * Math.sin(p.lean)) / Math.cos(p.lean);
  const ahead = Math.sqrt(Math.max(0, x * x + y * y - right * right - p.drop * p.drop));
  const inside = (v, lo, hi) => Math.min(Math.max(v, lo + WALL_GAP), hi - WALL_GAP);
  return {
    x: inside(p.x + p.ahead.x * ahead + p.right.x * right, INNER.x0, INNER.x1),
    z: inside(p.z + p.ahead.z * ahead + p.right.z * right, INNER.z0, INNER.z1),
  };
}

// A point on the floor at an angle from where the sensor faces and a distance along the floor.
function alongFloor(p, angle, dist) {
  const a = p.facing + angle;
  return { x: p.x + Math.cos(a) * dist, z: p.z + Math.sin(a) * dist };
}

// How far the sensor's view reaches along the floor at an angle from where it faces: to the nearest wall.
function reach(p, angle) {
  const a = p.facing + angle;
  const dx = Math.cos(a), dz = Math.sin(a);
  let best = Infinity;
  for (const s of CLIP) {
    const ex = s[2] - s[0], ez = s[3] - s[1];
    const den = dx * ez - dz * ex;
    if (Math.abs(den) < 1e-9) { continue; }
    const wx = s[0] - p.x, wz = s[1] - p.z;
    const t = (wx * ez - wz * ex) / den;
    const u = (wx * dz - wz * dx) / den;
    if (t > 0 && u >= 0 && u <= 1 && t < best) { best = t; }
  }
  return best;
}


function metres(m) { return m == null ? '–' : m.toFixed(m < 10 ? 1 : 0) + ' m'; }

function label(text, colour, size) {
  const c = document.createElement('canvas');
  const px = 48;
  const ctx = c.getContext('2d');
  ctx.font = '600 ' + px + 'px Manrope, system-ui, sans-serif';
  c.width = Math.ceil(ctx.measureText(text).width) + 24;
  c.height = px + 20;
  ctx.font = '600 ' + px + 'px Manrope, system-ui, sans-serif';
  ctx.fillStyle = colour;
  ctx.textBaseline = 'middle';
  ctx.fillText(text, 12, c.height / 2);
  const tex = new THREE.CanvasTexture(c);
  tex.colorSpace = THREE.SRGBColorSpace;
  const s = new THREE.Sprite(new THREE.SpriteMaterial({ map: tex, transparent: true, depthTest: false }));
  const h = size || 0.16;
  s.scale.set(h * c.width / c.height, h, 1);
  s.renderOrder = 10;
  return s;
}

// A flat ribbon along an arc around the sensor, only where the floor is in view: for the still echo.
function ribbon(p, r, half, width, n) {
  const pos = [];
  let prev = null;
  for (let i = 0; i <= n; i++) {
    const a = -half + 2 * half * i / n;
    const ok = r <= reach(p, a);
    if (ok) {
      const inner = alongFloor(p, a, r - width / 2), outer = alongFloor(p, a, r + width / 2);
      if (prev) {
        pos.push(prev.inner.x, 0, prev.inner.z, prev.outer.x, 0, prev.outer.z, inner.x, 0, inner.z,
          prev.outer.x, 0, prev.outer.z, outer.x, 0, outer.z, inner.x, 0, inner.z);
      }
      prev = { inner, outer };
    } else {
      prev = null;
    }
  }
  const g = new THREE.BufferGeometry();
  g.setAttribute('position', new THREE.Float32BufferAttribute(pos, 3));
  return g;
}

function build(host, sayEl) {
  const root = document.createElement('div');
  root.id = 'sensorview';
  // The picture first, with what one does to it floating on it like a video's controls: live or a moment back at the
  // top left, where to look from at the top right, play and speed at the bottom while looking back. Below it the day.
  root.innerHTML =
    '<div class="sv-stage">' +
      '<canvas class="sv-canvas" aria-label="The flat, with what the sensors see"></canvas>' +
      CLOCK +
      '<div class="sv-modes" role="group" aria-label="Look from">' +
        '<button type="button" data-mode="above" aria-label="From above" title="The whole flat from above">' +
          '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="4.5" y="3" width="15" height="18" rx="2"/><path d="M4.5 12.5h8.5M13 3v13"/></svg></button>' +
        '<button type="button" data-mode="eye" aria-label="A sensor\u2019s eye" title="As a sensor sees it, 120\u00b0 across">' +
          '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M2.5 12s3.5-6 9.5-6 9.5 6 9.5 6-3.5 6-9.5 6-9.5-6-9.5-6z"/><circle cx="12" cy="12" r="2.8"/></svg></button>' +
      '</div>' +
      REPLAY +
    '</div>' +
    STRIP +
    // Where the user really is: tap the floor for a dot, then say so. Kept with what the sensor saw, for tuning.
    '<div class="sv-here">' +
      '<button type="button" class="sv-here-clear" aria-label="Take the dot away" title="Take the dot away" hidden>' +
        '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M7 7l10 10M17 7L7 17"/></svg></button>' +
      '<button type="button" class="sv-here-go" disabled><i aria-hidden="true"></i>' +
        '<svg class="i-done" viewBox="0 0 24 24" aria-hidden="true" hidden><path d="M5 12.5l4.5 4.5L19 7.5"/></svg>' +
        '<span>Tap the floor where you are</span></button>' +
    '</div>' +
    // Which colour is whose; a tap looks out of that sensor.
    '<div class="sv-legend" role="group" aria-label="Look out of a sensor">' + eyes.map((e) =>
      '<button type="button" data-eye="' + e.n + '" data-room="' + (e.room || '') + '" aria-pressed="false" title="As this sensor sees it"><i></i>' + e.name + '</button>').join('') +
    '</div>';
  // Laid over the drawing that held its place, which then fades out under it: no empty frame between the two.
  const held = [...host.children];
  host.appendChild(root);
  held.forEach((el) => { el.classList.add('sv-gone'); setTimeout(() => el.remove(), 320); });

  const canvas = root.querySelector('.sv-canvas');
  const stage = root.querySelector('.sv-stage');
  const renderer = new THREE.WebGLRenderer({ canvas, antialias: true });
  // A page grown by html zoom (a TV) draws at its grown size, not blurred up from the smaller one.
  renderer.setPixelRatio(Math.min((window.devicePixelRatio || 1) * (canvas.currentCSSZoom || 1), 2));
  const scene = new THREE.Scene();
  const camera = new THREE.PerspectiveCamera(70, 1, 0.02, 80);
  const dark = !window.matchMedia('(prefers-color-scheme: light)').matches;
  const colours = {
    night: new THREE.Color(css('--night', '#150E0D')),
    soft: css('--soft', '#AE9B98'),
    text: css('--text', '#F7ECEA'),
    lift: css('--lift', '255,255,255'),
    lens: dark ? 0xe8e0ec : 0x3a2c40
  };
  scene.background = colours.night;
  const world = new THREE.Group();
  scene.add(world);

  // The home: its floor, its walls as low slabs, the windows as glass, each room's name.
  const floor = new THREE.Mesh(new THREE.PlaneGeometry(WIDTH, DEPTH).rotateX(-Math.PI / 2),
    new THREE.MeshBasicMaterial({ color: colours.night.clone().lerp(new THREE.Color(dark ? 0xffffff : 0x000000), dark ? 0.04 : 0.035) }));
  floor.position.set(WIDTH / 2, -0.002, DEPTH / 2);
  world.add(floor);
  const wallMat = new THREE.MeshLambertMaterial({ color: colours.night.clone().lerp(new THREE.Color(dark ? 0xffffff : 0x000000), dark ? 0.22 : 0.14) });
  const edgeMat = new THREE.LineBasicMaterial({ color: new THREE.Color(colours.soft), transparent: true, opacity: dark ? 0.45 : 0.5 });
  const slab = (x1, z1, x2, z2, t, mat, h) => {
    const len = Math.hypot(x2 - x1, z2 - z1);
    const g = new THREE.BoxGeometry(len, h, t);
    const m = new THREE.Mesh(g, mat);
    m.position.set((x1 + x2) / 2, h / 2, (z1 + z2) / 2);
    m.rotation.y = -Math.atan2(z2 - z1, x2 - x1);
    m.add(new THREE.LineSegments(new THREE.EdgesGeometry(g), edgeMat));
    world.add(m);
    return m;
  };
  WALLS.forEach((w) => slab(w[0], w[1], w[2], w[3], w[4], wallMat, WALL_H));
  const glassMat = new THREE.MeshBasicMaterial({ color: new THREE.Color(colours.text), transparent: true, opacity: dark ? 0.12 : 0.1, depthWrite: false });
  GLAZING.forEach((g) => slab(g[0], g[1], g[2], g[3], 0.05, glassMat, WALL_H));
  // Named as the lights rule names them, so a chip here and a room on the main page always agree.
  AREAS.map((a) => [a.name, a.at[0], a.at[1], 0.3]).concat(OTHER_ROOMS).forEach((r) => {
    const l = label(r[0], colours.soft, r[3]);
    l.position.set(r[1], 0.02, r[2]);
    l.material.opacity = 0.85;
    world.add(l);
  });

  // One sensor: the floor its tracker can see (its fan, cut off by the walls and let through the doors), itself up high
  // with its flat front facing into the room, how far away it feels someone resting, and the floor walked on.
  const FAN_N = 120, FOOT_MAX = 2500;
  const makeEye = (e) => {
    const P = e.place;
    const tone = TONES[e.room];
    const colour = new THREE.Color(tone ? css(tone[0], tone[1]) : colours.soft);
    const far = across(REACH + P.offset, P), half = TRACKER_HALF * P.bearing;
    const fanShape = new THREE.Shape();
    fanShape.moveTo(P.x, P.z);
    const fanEdge = [];
    for (let i = 0; i <= FAN_N; i++) {
      const a = -half + 2 * half * i / FAN_N;
      const p = alongFloor(P, a, Math.min(far, reach(P, a)));
      fanShape.lineTo(p.x, p.z);
      fanEdge.push(new THREE.Vector3(p.x, 0.006, p.z));
    }
    const fan = new THREE.Mesh(new THREE.ShapeGeometry(fanShape).rotateX(Math.PI / 2),
      new THREE.MeshBasicMaterial({ color: colour, transparent: true, opacity: 0, depthWrite: false, side: THREE.DoubleSide }));
    fan.position.y = 0.004;
    const edge = new THREE.Line(new THREE.BufferGeometry().setFromPoints(fanEdge),
      new THREE.LineBasicMaterial({ color: colour, transparent: true, opacity: 0 }));
    world.add(fan, edge);
    // Faint metre arcs, only while looking out of this sensor: from above, three sets of them would hide the floor.
    const arcs = [];
    for (let r = 1; r < far; r++) {
      let prev = null;
      for (let i = 0; i <= FAN_N; i++) {
        const a = -half + 2 * half * i / FAN_N;
        if (r <= reach(P, a)) {
          const p = alongFloor(P, a, r);
          if (prev) { arcs.push(prev.x, 0.006, prev.z, p.x, 0.006, p.z); }
          prev = p;
        } else {
          prev = null;
        }
      }
    }
    const arcGeo = new THREE.BufferGeometry();
    arcGeo.setAttribute('position', new THREE.Float32BufferAttribute(arcs, 3));
    const metreArcs = new THREE.LineSegments(arcGeo, new THREE.LineBasicMaterial({ color: new THREE.Color(colours.soft), transparent: true, opacity: 0.22 }));
    metreArcs.visible = false;
    world.add(metreArcs);

    const body = new THREE.Mesh(new THREE.BoxGeometry(0.09, 0.11, 0.035), new THREE.MeshBasicMaterial({ color: colours.lens }));
    body.position.set(P.x, P.height, P.z);
    body.rotation.y = Math.PI / 2 - P.facing;
    const dot = new THREE.Mesh(new THREE.CircleGeometry(0.11, 28).rotateX(-Math.PI / 2),
      new THREE.MeshBasicMaterial({ color: colour, transparent: true, depthWrite: false }));
    dot.position.set(P.x, 0.01, P.z);
    world.add(body, dot, new THREE.Line(new THREE.BufferGeometry().setFromPoints(
      [new THREE.Vector3(P.x, 0, P.z), new THREE.Vector3(P.x, P.height - 0.055, P.z)]), edgeMat));

    // Someone resting: the range radar's still distance, an arc on the floor where the sensor can see.
    const restMat = new THREE.MeshBasicMaterial({ color: colour, transparent: true, opacity: 0, depthWrite: false, side: THREE.DoubleSide });
    let restArc = null, restR = -1, restLabel = null;
    const placeRest = (r) => {
      if (Math.abs(r - restR) < 0.01) { return; }
      restR = r;
      if (restArc) { world.remove(restArc); restArc.geometry.dispose(); }
      restArc = new THREE.Mesh(ribbon(P, r, RANGE_HALF, 0.06, 150), restMat);
      restArc.position.y = 0.012;
      world.add(restArc);
      const text = 'still at ' + metres(r);
      if (!restLabel || restLabel.userData.text !== text) {
        if (restLabel) { world.remove(restLabel); restLabel.material.map.dispose(); restLabel.material.dispose(); }
        restLabel = label(text, '#' + colour.getHexString(), 0.17);
        restLabel.userData.text = text;
        world.add(restLabel);
      }
      // Beside the arc, on whichever ray near the middle is still in view.
      let a = 0;
      for (let i = 0; i < 60 && r > reach(P, a); i++) { a = (i % 2 ? -1 : 1) * Math.ceil(i / 2) * 0.05; }
      const p = alongFloor(P, a, r + 0.22);
      restLabel.position.set(p.x, 0.12, p.z);
    };

    // Where people have walked: squares of floor, brighter the longer someone was there.
    const foot = new THREE.InstancedMesh(new THREE.PlaneGeometry(0.19, 0.19).rotateX(-Math.PI / 2),
      new THREE.MeshBasicMaterial({ color: 0xffffff, transparent: true, opacity: dark ? 0.42 : 0.4, depthWrite: false }), FOOT_MAX);
    foot.count = 0;
    foot.position.y = 0.009;
    world.add(foot);
    const showWalked = (cells) => {
      const top = Math.log(1 + Math.max(1, ...cells.map((c) => c.seconds)));
      const m = new THREE.Matrix4(), c = new THREE.Color();
      let n = 0;
      for (const cell of cells) {
        if (n >= FOOT_MAX || Math.hypot(cell.x, cell.y) > 8) { continue; }
        const at = toFloor(cell.x, cell.y, P);
        m.makeTranslation(at.x, 0, at.z);
        foot.setMatrixAt(n, m);
        foot.setColorAt(n, c.copy(colours.night).lerp(colour, 0.1 + 0.7 * Math.log(1 + cell.seconds) / top));
        n++;
      }
      foot.count = n;
      foot.instanceMatrix.needsUpdate = true;
      if (foot.instanceColor) { foot.instanceColor.needsUpdate = true; }
    };
    let on = 0;
    return Object.assign(e, { colour, body, metreArcs, showWalked, seen: null, people: new Map(),
      // Eased each frame: the fan fades while its sensor is off, the resting arc comes and goes.
      ease(k) {
        const s = e.seen;
        on += ((s ? 1 : 0.25) - on) * k;
        fan.material.opacity = (dark ? 0.11 : 0.13) * on;
        edge.material.opacity = 0.45 * on;
        dot.material.opacity = 0.3 + 0.7 * on;
        const rest = s && s.still != null && !s.people.length ? Math.max(0.1, across(s.still, e.shown)) : null;
        restMat.opacity += ((rest != null ? 0.85 : 0) - restMat.opacity) * k;
        if (rest != null) { placeRest(rest); }
        if (restLabel) { restLabel.material.opacity = restMat.opacity; }
      } });
  };
  eyes.forEach(makeEye);
  const loadFootprints = () => {
    ask('/api/sensors/footprints').then((all) => {
      if (!all || !view) { return; }
      all.forEach((w) => { const e = eyes.find((x) => x.n === w.number); if (e) { e.showWalked(w.cells); } });
    });
  };

  // People: a figure where the tracker puts each one, a ring for how sure it is, a fading trail behind.
  // Only the figures and the walls are lit, so they read as solid; everything else is light itself.
  scene.add(new THREE.HemisphereLight(0xffffff, 0x777777, 2.4));
  const sun = new THREE.DirectionalLight(0xffffff, 1.6);
  sun.position.set(2, 5, 3);
  scene.add(sun);
  const makePerson = (colour) => {
    const g = new THREE.Group();
    const body = new THREE.Mesh(new THREE.CapsuleGeometry(0.17, 1.05, 6, 16), new THREE.MeshLambertMaterial({ color: colour, transparent: true }));
    body.position.y = 0.17 + 0.525;
    const head = new THREE.Mesh(new THREE.SphereGeometry(0.12, 20, 14), body.material);
    head.position.y = 1.5;
    const ring = new THREE.Mesh(new THREE.RingGeometry(0.9, 1, 48).rotateX(-Math.PI / 2),
      new THREE.MeshBasicMaterial({ color: colour, transparent: true, opacity: 0.6, depthWrite: false, side: THREE.DoubleSide }));
    ring.position.y = 0.014;
    g.add(body, head, ring);
    const tg = new THREE.BufferGeometry();
    tg.setAttribute('position', new THREE.BufferAttribute(new Float32Array(TRAIL_POINTS * 3), 3));
    tg.setDrawRange(0, 0);
    const trail = new THREE.Line(tg,
      new THREE.LineBasicMaterial({ color: colour, transparent: true, opacity: 0.7 }));
    const tag = label('', colours.soft, 0.15);
    world.add(g, trail, tag);
    return { g, body, ring, trail, tag, tagText: '', pos: null, goal: null, seen: 0, fade: 0, history: [], snap: false };
  };
  // On a jump in time the trails would join two moments that never followed each other.
  const clearTrails = () => eyes.forEach((e) => e.people.forEach((p) => { p.history.length = 0; p.snap = true; }));

  // What is shown: what every sensor sees now, or saw at a moment of the recording.
  let known = false;
  let heardAt = 0;
  let lastLive = null;
  // What is seen, as chips in the sheet's head: lit while someone is there.
  const chip = (text, on, room) => '<span class="tag state' + (on ? ' on' : '') + '"' + (room ? ' data-room="' + room + '"' : '') + '>' + text + '</span>';
  const tell = (chips) => { sayEl.innerHTML = chips.join(''); };
  const named = (x, z) => areaAt(x, z) || 'Beyond the wall';
  const take = (all) => {
    known = true;
    const now = performance.now();
    for (const e of eyes) {
      const mine = all.find((s) => s.number === e.n);
      e.seen = mine ? mine.seen : null;
      const here = new Set();
      for (const t of e.seen ? e.seen.people : []) {
        here.add(t.n);
        let p = e.people.get(t.n);
        if (!p) { p = makePerson(e.colour); e.people.set(t.n, p); }
        const at = toFloor(t.x, t.y, e.shown);
        p.goal = new THREE.Vector3(at.x, 0, at.z);
        if (!p.pos || p.snap) { p.pos = p.goal.clone(); p.snap = false; }
        p.seen = now;
        p.res = t.resolution || 0.4;
        p.history.push({ at: now, x: at.x, z: at.z });
      }
      e.people.forEach((p, n) => { if (!here.has(n)) { p.goal = null; } });
      const key = root.querySelector('[data-eye="' + e.n + '"]');
      key.classList.toggle('off', !e.seen);
      key.classList.toggle('lit', !!e.seen && (e.seen.people.length > 0 || e.seen.still != null || e.seen.moving != null));
    }
    say();
  };
  const nothing = () => {
    known = false;
    eyes.forEach((e) => { e.seen = null; e.people.forEach((p) => { p.goal = null; }); });
    tell([chip('Nothing recorded then')]);
  };
  // Everyone seen, each once however many sensors see them: the nearest dots of two sensors are one person.
  const persons = () => {
    const out = [];
    for (const e of eyes) {
      const taken = new Set();
      for (const t of e.seen ? e.seen.people : []) {
        const at = toFloor(t.x, t.y, e.shown);
        let same = null, near = SAME_M;
        out.forEach((p) => {
          const d = Math.hypot(p.x - at.x, p.z - at.z);
          if (!taken.has(p) && !p.by.includes(e.n) && d < near) { same = p; near = d; }
        });
        if (same) {
          const k = same.by.length;
          same.x = (same.x * k + at.x) / (k + 1);
          same.z = (same.z * k + at.z) / (k + 1);
          same.by.push(e.n);
          taken.add(same);
        } else {
          const p = { x: at.x, z: at.z, by: [e.n] };
          taken.add(p);
          out.push(p);
        }
      }
    }
    return out;
  };
  const say = () => {
    if (!known) { return; }
    if (eyes.every((e) => !e.seen)) { tell([chip(eyes.length > 1 ? 'Sensors off' : 'Sensor off')]); return; }
    // One chip a room, in the room's colour, with how many when more than one: short enough to stay on one line.
    const rooms = new Map(), add = (room, k) => rooms.set(room, (rooms.get(room) || 0) + k);
    persons().forEach((p) => add(named(p.x, p.z), 1));
    // Someone only the range radar feels is in the sensor's own room, or so close behind its wall that it is the best guess.
    eyes.forEach((e) => {
      const s = e.seen;
      if (s && !s.people.length && s.still != null && !rooms.has(e.name)) { add(e.name, 1); }
    });
    const order = AREAS.map((a) => a.name), rank = (name) => (order.indexOf(name) + 99) % 99;
    const chips = [...rooms].sort((a, b) => rank(a[0]) - rank(b[0])).map(([name, k]) => chip(name + (k > 1 ? ' ' + k : ''), true, (AREAS.find((a) => a.name === name) || {}).id));
    if (!chips.length) { chips.push(chip('Nobody seen')); }
    tell(chips);
  };

  // Where to look from. Dragging turns the view around from wherever it is; pinching or the wheel goes nearer.
  const target = new THREE.Vector3(WIDTH / 2, 0, DEPTH / 2);
  let mode = 'above';
  let orbit = { theta: 0, phi: 0.6, dist: 12 };
  const modeBtns = root.querySelectorAll('[data-mode]');
  const eyeBtns = root.querySelectorAll('[data-eye]');
  let from = eyes[0];
  const setMode = (m, of) => {
    mode = m;
    from = of || from;
    // Looking out of a sensor, its own case would fill the picture.
    eyes.forEach((e) => { e.body.visible = m !== 'eye' || e !== from; e.metreArcs.visible = m === 'eye' && e === from; });
    eyeBtns.forEach((b) => b.setAttribute('aria-pressed', String(m === 'eye' && +b.dataset.eye === from.n)));
    modeBtns.forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.mode === m)));
    // The sensor's eye is a wide panorama, so the picture turns wide for it; the flat from above is tall.
    stage.classList.toggle('wide', m === 'eye');
    if (m === 'around') { return; }
    place();
  };
  const place = () => {
    const aspect = camera.aspect;
    camera.up.set(0, 1, 0);
    if (mode === 'eye') {
      // Exactly as wide as the tracker sees, 60 degrees either side, whatever the shape of the picture.
      camera.fov = Math.min(160, 2 * Math.atan(Math.tan(TRACKER_HALF) / aspect) * 180 / Math.PI);
      // Tilted down until the far wall's top sits just under the top edge: the floor it watches fills the picture,
      // not the ceiling above it.
      const pitch = (6 - camera.fov / 2) * Math.PI / 180;
      const p = from.place;
      camera.position.set(p.x, p.height, p.z);
      target.set(p.x + p.ahead.x * Math.cos(pitch), p.height + Math.sin(pitch), p.z + p.ahead.z * Math.cos(pitch));
      camera.lookAt(target);
    } else if (mode === 'above') {
      // The whole flat from above, fitted below the controls floating along the top of the picture.
      camera.fov = 50;
      const w = Math.max(1, stage.clientWidth), h = Math.max(1, stage.clientHeight);
      const perPx = Math.max((DEPTH + 0.6) / Math.max(1, h - CONTROLS_PX), (WIDTH + 0.6) / w);
      const height = perPx * h / (2 * Math.tan(camera.fov * Math.PI / 360));
      target.set(WIDTH / 2, 0, DEPTH / 2 - perPx * CONTROLS_PX / 2);
      camera.up.set(0, 0, -1);
      camera.position.set(target.x, height, target.z);
      camera.lookAt(target);
    } else {
      camera.fov = 50;
      const o = orbit;
      camera.position.set(target.x + o.dist * Math.sin(o.phi) * Math.sin(o.theta),
        target.y + o.dist * Math.cos(o.phi), target.z + o.dist * Math.sin(o.phi) * Math.cos(o.theta));
      camera.lookAt(target);
    }
    camera.updateProjectionMatrix();
  };
  modeBtns.forEach((b) => b.addEventListener('click', () => setMode(b.dataset.mode)));
  eyeBtns.forEach((b) => b.addEventListener('click', () => {
    const e = eyes.find((x) => x.n === +b.dataset.eye);
    if (mode === 'eye' && from === e) { setMode('above'); } else { setMode('eye', e); }
  }));

  // Where a tap lands on the floor, kept inside the flat's outer walls.
  const ray = new THREE.Raycaster();
  const ground = new THREE.Plane(new THREE.Vector3(0, 1, 0), 0);
  const hit = new THREE.Vector3();
  const floorAt = (e) => {
    const r = canvas.getBoundingClientRect();
    ray.setFromCamera(new THREE.Vector2((e.clientX - r.left) / r.width * 2 - 1, -(e.clientY - r.top) / r.height * 2 + 1), camera);
    if (!ray.ray.intersectPlane(ground, hit)) { return null; }
    return { x: Math.min(INNER.x1, Math.max(INNER.x0, hit.x)), z: Math.min(INNER.z1, Math.max(INNER.z0, hit.z)) };
  };

  // The user's dot: yellow on the floor, a ring around it until it is saved.
  const hereColour = new THREE.Color(HERE);
  const hereDot = new THREE.Group();
  const hereDisc = new THREE.Mesh(new THREE.CircleGeometry(0.16, 32),
    new THREE.MeshBasicMaterial({ color: hereColour, transparent: true, opacity: 0.85, depthWrite: false }));
  const hereRing = new THREE.Mesh(new THREE.RingGeometry(0.22, 0.28, 40),
    new THREE.MeshBasicMaterial({ color: hereColour, transparent: true, opacity: 0.9, depthWrite: false }));
  hereDisc.rotation.x = hereRing.rotation.x = -Math.PI / 2;
  hereDot.add(hereDisc, hereRing);
  hereDot.position.y = 0.04;
  hereDot.renderOrder = 5;
  hereDot.visible = false;
  world.add(hereDot);
  const hereRow = root.querySelector('.sv-here');
  const hereGo = hereRow.querySelector('.sv-here-go');
  const hereClear = hereRow.querySelector('.sv-here-clear');
  const here = { spot: null, state: 'none', timer: 0 };
  const HERE_SAY = { none: 'Tap the floor where you are', placed: 'I\u2019m here', saving: 'Saving\u2026', saved: 'Saved',
    failed: 'Not saved, try again' };
  const showHere = (state) => {
    here.state = state;
    hereRow.dataset.state = state;
    hereGo.querySelector('span').textContent = HERE_SAY[state];
    hereGo.querySelector('.i-done').toggleAttribute('hidden', state !== 'saved');
    hereGo.querySelector('i').hidden = state === 'saved';
    hereGo.disabled = state === 'none' || state === 'saving' || state === 'saved';
    hereClear.hidden = state === 'none' || state === 'saving' || state === 'saved';
    hereDot.visible = state !== 'none';
    hereRing.visible = state !== 'saved';
    hereDisc.material.opacity = state === 'saved' ? 1 : 0.85;
  };
  const putSpot = (f) => {
    if (here.state === 'saving' || here.state === 'saved') { return; }
    here.spot = f;
    hereDot.position.x = f.x;
    hereDot.position.z = f.z;
    showHere('placed');
  };
  const clearSpot = () => {
    clearTimeout(here.timer);
    here.spot = null;
    showHere('none');
  };
  // The page's anti-forgery token, fetched again once if the one held has gone stale.
  let token = null;
  const send = (body, again) => (token && !again ? Promise.resolve(token)
    : fetch('/api/csrf', { credentials: 'same-origin', redirect: 'manual' }).then((r) => {
      if (!r.ok) { throw new Error('no token'); }
      return r.json();
    }).then((t) => { token = t; return t; }))
    .then((t) => fetch('/api/sensor/spot', { method: 'POST', credentials: 'same-origin', redirect: 'manual',
      headers: { 'Content-Type': 'application/json', [t.headerName]: t.token }, body: JSON.stringify(body) }))
    .then((r) => {
      if (r.status === 403 && !again) { return send(body, true); }
      if (!r.ok) { throw new Error('not kept'); }
      return r.json();
    });
  const saveSpot = () => {
    if (!here.spot || here.state === 'saving' || here.state === 'saved') { return; }
    const seen = eyes.flatMap((e) => (e.seen ? e.seen.people : []).map((t) => {
      const f = toFloor(t.x, t.y, e.shown);
      return { n: t.n, sensorX: t.x, sensorY: t.y, x: f.x, z: f.z, sensor: e.n };
    }));
    const p = (eyes.find((e) => e.followed) || eyes[0]).shown;
    const body = { x: here.spot.x, z: here.spot.z, at: time.at != null ? Math.round(time.at) : Date.now(), seen,
      placement: { x: p.x, z: p.z, height: p.height, facing: p.facing * 180 / Math.PI } };
    showHere('saving');
    send(body).then(() => {
      if (!view) { return; }
      showHere('saved');
      here.timer = setTimeout(clearSpot, SAVED_MS);
    }).catch(() => { if (view) { showHere('failed'); } });
  };
  hereGo.addEventListener('click', saveSpot);
  hereClear.addEventListener('click', clearSpot);
  showHere('none');

  const pointers = new Map();
  let pinch = 0;
  const toAround = () => {
    if (mode === 'around') { return; }
    // Start turning from where the camera is now.
    const v = camera.position.clone().sub(target);
    orbit = { dist: Math.min(30, Math.max(1.5, v.length())), phi: Math.min(1.5, Math.max(0.12, Math.acos(v.y / v.length()))),
      theta: Math.atan2(v.x, v.z) };
    setMode('around');
  };
  // One finger down: a tap, a drag of the dot, or a turn of the view, told apart by how far it goes.
  let gesture = null;
  canvas.addEventListener('pointerdown', (e) => {
    canvas.setPointerCapture(e.pointerId);
    pointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
    if (pointers.size === 1) {
      const f = floorAt(e);
      gesture = { x: e.clientX, y: e.clientY, at: performance.now(), moved: false,
        drag: !!(here.spot && here.state !== 'saved' && f && Math.hypot(f.x - here.spot.x, f.z - here.spot.z) < GRAB_M) };
    } else if (gesture) {
      gesture.moved = true;
      gesture.drag = false;
    }
    if (pointers.size === 2) {
      const [a, b] = [...pointers.values()];
      pinch = Math.hypot(a.x - b.x, a.y - b.y);
    }
  });
  canvas.addEventListener('pointermove', (e) => {
    const p = pointers.get(e.pointerId);
    if (!p) { return; }
    const dx = e.clientX - p.x, dy = e.clientY - p.y;
    p.x = e.clientX; p.y = e.clientY;
    if (pointers.size === 1) {
      if (gesture && gesture.drag) { const f = floorAt(e); if (f) { putSpot(f); } return; }
      if (gesture && !gesture.moved) {
        if (Math.hypot(e.clientX - gesture.x, e.clientY - gesture.y) < TAP_PX) { return; }
        gesture.moved = true;
      }
      if (Math.abs(dx) + Math.abs(dy) < 1) { return; }
      toAround();
      orbit.theta -= dx * 0.008;
      orbit.phi = Math.min(1.5, Math.max(0.12, orbit.phi - dy * 0.006));
    } else if (pointers.size === 2) {
      const [a, b] = [...pointers.values()];
      const d = Math.hypot(a.x - b.x, a.y - b.y);
      if (pinch > 0) { toAround(); orbit.dist = Math.min(30, Math.max(1.5, orbit.dist * pinch / d)); }
      pinch = d;
    }
    place();
  });
  const up = (e) => {
    const g = gesture;
    pointers.delete(e.pointerId);
    pinch = 0;
    if (pointers.size) { return; }
    gesture = null;
    if (e.type === 'pointerup' && g && !g.moved && !g.drag && performance.now() - g.at < TAP_MS) {
      const f = floorAt(e);
      if (f) { putSpot(f); }
    }
  };
  canvas.addEventListener('pointerup', up);
  canvas.addEventListener('pointercancel', up);
  canvas.addEventListener('wheel', (e) => {
    e.preventDefault();
    toAround();
    orbit.dist = Math.min(30, Math.max(1.5, orbit.dist * Math.exp(e.deltaY * 0.001)));
    place();
  }, { passive: false });

  // The last days, to look back through under the picture.
  const time = timeline({
    root, api: '/api/sensors/history',
    show: (f) => {
      eyes.forEach((e) => { e.shown = e.followed ? placedAt(f.at, e.place) : e.place; });
      if (f.sensors && f.sensors.some((s) => s.seen)) { take(f.sensors); } else { nothing(); }
    },
    jumped: clearTrails,
    live: () => {
      eyes.forEach((e) => { e.shown = e.place; });
      if (lastLive) { take(lastLive); } else { sayEl.textContent = 'Waiting for the sensors…'; }
    }
  });

  const resize = () => {
    const w = stage.clientWidth, h = stage.clientHeight;
    renderer.setSize(w, h, false);
    camera.aspect = w / Math.max(1, h);
    place();
  };
  // The sheet slides and the phone turns: the picture follows its own size, not the window's.
  const sized = new ResizeObserver(resize);
  sized.observe(stage);

  // Each frame eases everything towards the latest reading, so five readings a second look like motion.
  let last = performance.now();
  let frame = 0;
  const tick = () => {
    frame = requestAnimationFrame(tick);
    const now = performance.now();
    const dt = Math.min(0.1, (now - last) / 1000);
    last = now;
    const k = 1 - Math.exp(-dt * 6);
    eyes.forEach((e) => { e.ease(k); e.people.forEach((p, n) => {
      const there = e.seen && p.goal;
      p.fade += ((there ? 1 : 0) - p.fade) * (1 - Math.exp(-dt * (there ? 8 : 2.5)));
      if (p.goal) { p.pos.lerp(p.goal, 1 - Math.exp(-dt * 7)); }
      if (p.pos) { p.g.position.copy(p.pos); }
      p.body.material.opacity = 0.92 * p.fade;
      const rs = Math.max(0.15, (p.res || 0.4) / 2);
      p.ring.scale.set(rs, 1, rs);
      p.ring.material.opacity = 0.6 * p.fade;
      p.history = p.history.filter((h) => now - h.at < TRAIL_MS);
      if (p.history.length > TRAIL_POINTS) { p.history.splice(0, p.history.length - TRAIL_POINTS); }
      const tp = p.trail.geometry.attributes.position;
      p.history.forEach((h, i) => tp.setXYZ(i, h.x, 0.02, h.z));
      tp.needsUpdate = true;
      p.trail.geometry.setDrawRange(0, p.history.length);
      p.trail.geometry.computeBoundingSphere();
      p.trail.material.opacity = 0.7 * p.fade;
      const text = p.pos ? metres(Math.hypot(p.pos.x - e.shown.x, p.pos.z - e.shown.z)) : '';
      if (text !== p.tagText) {
        world.remove(p.tag);
        p.tag.material.map.dispose();
        p.tag = label(text, colours.soft, 0.15);
        world.add(p.tag);
        p.tagText = text;
      }
      if (p.pos) {
        // Seen from above, a label over the head would hide it, so it sits beside.
        if (mode === 'above') { p.tag.position.set(p.pos.x + 0.5, 0.1, p.pos.z); }
        else { p.tag.position.set(p.pos.x, 1.82, p.pos.z); }
      }
      p.tag.material.opacity = p.fade;
      p.g.visible = p.trail.visible = p.tag.visible = p.fade > 0.02;
      if (!p.goal && p.fade < 0.02 && now - p.seen > 15000) {
        world.remove(p.g, p.trail, p.tag);
        e.people.delete(n);
      }
    }); });
    renderer.render(scene, camera);
  };

  // Live readings while the view is open; they keep coming while looking back, and show again on Live.
  let es = null;
  let retry = 0;
  const connect = () => {
    if (es) { es.close(); }
    es = new EventSource('/api/sensors/live');
    es.addEventListener('seen', (e) => {
      let r;
      try { r = JSON.parse(e.data); } catch (err) { return; /* the next one is whole */ }
      lastLive = r;
      heardAt = performance.now();
      if (!time.looking) { take(r); }
    });
    es.onerror = () => {
      if (es.readyState === 2) { clearTimeout(retry); retry = setTimeout(connect, 3000); }
    };
  };
  connect();
  loadFootprints();
  const footTimer = setInterval(loadFootprints, 15000);

  // A new place, or another room for a sensor, redraws the whole view.
  const where = (list) => JSON.stringify(list.map((e) => [e.n, e.room, e.place.x, e.place.z, e.place.height, e.place.facing]));
  const placementTimer = setInterval(() => {
    loadPlaces().then(([p, list]) => {
      if (!p || !list || view !== me || time.looking) { return; }
      const was = eyes, before = where(eyes);
      usePlaces(p, list);
      if (where(eyes) !== before) { close(true); } else { eyes = was; }
    });
  }, 60000);
  const staleTimer = setInterval(() => {
    if (!time.looking && lastLive && performance.now() - heardAt > 30000) { tell([chip('No word for a while')]); }
  }, 5000);

  const onVisible = () => {
    if (document.hidden) { cancelAnimationFrame(frame); frame = 0; if (es) { es.close(); es = null; } }
    else if (!frame) { last = performance.now(); tick(); connect(); }
  };
  document.addEventListener('visibilitychange', onVisible);

  // Again: closed only to be drawn afresh from where the sensors now hang.
  const close = (again) => {
    cancelAnimationFrame(frame);
    clearTimeout(here.timer);
    clearInterval(placementTimer);
    time.close();
    clearInterval(footTimer);
    clearInterval(staleTimer);
    clearTimeout(retry);
    if (es) { es.close(); }
    sized.disconnect();
    document.removeEventListener('visibilitychange', onVisible);
    scene.traverse((o) => {
      if (o.geometry) { o.geometry.dispose(); }
      if (o.material) { if (o.material.map) { o.material.map.dispose(); } o.material.dispose(); }
    });
    renderer.dispose();
    root.remove();
    view = null;
    if (again === true) { view = build(host, sayEl); }
  };

  setMode('above');
  resize();
  tick();
  const me = { close };
  return me;
}
