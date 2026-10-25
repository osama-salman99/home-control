// What the radar sensor sees, drawn in the home it stands in. Loaded only when the view is opened.
//
// The sensor stands high up, looking across the room. Its tracker (LD2450) places
// up to three people on the floor while they move a little; its range radar (LD2412) has no sense of direction and
// only says how far away something still is. So the home is drawn to scale, the fan of floor the tracker can see
// is cut off by the walls and let through the door gaps, each person is drawn where the tracker puts them, a still
// echo is an arc at its distance, and the floor that has been walked on fills in over time. A strip along the
// bottom holds the last 24 hours of the recording: drag along it to look back, press play to watch it unfold.
import * as THREE from '/vendor/three-0.170.0.module.min.js';
// The floor plan, at the same version as this file (the page loads both as ?v=<release>), so a new release never
// mixes with an old cached copy and the page and this view share the one module.
const { WIDTH, DEPTH, INNER, WALLS, GLAZING, AREAS, OTHER_ROOMS, areaAt } = await import('/flat.js' + new URL(import.meta.url).search);

const TRACKER_HALF = Math.PI / 3;      // the tracker sees 60 degrees either side
const RANGE_HALF = Math.PI * 75 / 180; // the range radar 75
const REACH = 6;                       // metres the tracker reaches
// Where the sensor is, in metres from the plan's top-left corner: +x to the right, +z down, y up, and the way it faces.
// Home Control keeps it and places the sensor again by itself when it is moved (/api/sensor/placement); until
// that answers, this is the server's neutral first spot (Placement.FIRST): the top-left corner, two metres up,
// facing diagonally across the floor.
// The radars measure straight-line distance from up there; a body's middle is about a metre off the floor (drop).
function placed(p) {
  const facing = p.facing * Math.PI / 180;
  const ahead = { x: Math.cos(facing), z: Math.sin(facing) };
  return { x: p.x, z: p.z, height: p.height, facing, ahead, right: { x: -ahead.z, z: ahead.x }, drop: Math.max(0, p.height - 1) };
}
let SENSOR = placed({ x: 0.3, z: 0.3, height: 2, facing: 45 });
let AHEAD = SENSOR.ahead;
// Where it stood at the moment shown: a moment from before it was moved is drawn from where it was then.
let shown = SENSOR;
let placement = null;

// Where the sensor stood at a moment: after the last move before it, or before the first one it knows.
function placedAt(t) {
  const moves = placement ? placement.recalibrations : [];
  const after = moves.find((m) => m.movedAt <= t);
  if (after) { return placed(after.to); }
  return moves.length ? placed(moves[moves.length - 1].from) : SENSOR;
}

function usePlacement(p) {
  placement = p;
  SENSOR = placed(p.placement);
  AHEAD = SENSOR.ahead;
  shown = SENSOR;
}

const loadPlacement = () => fetch('/api/sensor/placement', { credentials: 'same-origin' })
  .then((r) => (r.ok ? r.json() : null)).catch(() => null);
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
const DAY = 86400000;
const CHUNK_S = 30;                    // playback is fetched this many seconds at a time
const FRAME_MS = 200;                  // five frames a second, as recorded
const SPEEDS = [1, 2, 4, 8];            // playback speeds, stepped through by the speed button

let view = null;

// Drawn into the page's own sheet: the scene and its controls in host, what is seen as chips in sayEl.
export function open(host, sayEl) {
  if (view) { return; }
  const mine = view = {};
  loadPlacement().then((p) => {
    // Put away before it was drawn, or put away and opened again since: only the latest opening draws.
    if (view !== mine || !host.isConnected) { if (view === mine) { view = null; } return; }
    if (p) { usePlacement(p); }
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
function across(r, p = shown) { return Math.sqrt(Math.max(0, r * r - p.drop * p.drop)); }

// A tracker position (x to its right, y ahead) put on the home's floor, kept off the outer walls.
function toFloor(x, y, p = shown) {
  const r = Math.hypot(x, y);
  const k = r > 0 ? across(r, p) / r : 0;
  return {
    x: Math.max(INNER.x0 + WALL_GAP, p.x + y * k * p.ahead.x + x * k * p.right.x),
    z: Math.max(INNER.z0 + WALL_GAP, p.z + y * k * p.ahead.z + x * k * p.right.z),
  };
}

// A point on the floor at an angle from where the sensor faces and a distance along the floor.
function alongFloor(angle, dist) {
  const a = SENSOR.facing + angle;
  return { x: SENSOR.x + Math.cos(a) * dist, z: SENSOR.z + Math.sin(a) * dist };
}

// How far the sensor's view reaches along the floor at an angle from where it faces: to the nearest wall.
function reach(angle) {
  const a = SENSOR.facing + angle;
  const dx = Math.cos(a), dz = Math.sin(a);
  let best = Infinity;
  for (const s of CLIP) {
    const ex = s[2] - s[0], ez = s[3] - s[1];
    const den = dx * ez - dz * ex;
    if (Math.abs(den) < 1e-9) { continue; }
    const wx = s[0] - SENSOR.x, wz = s[1] - SENSOR.z;
    const t = (wx * ez - wz * ex) / den;
    const u = (wx * dz - wz * dx) / den;
    if (t > 0 && u >= 0 && u <= 1 && t < best) { best = t; }
  }
  return best;
}


function metres(m) { return m == null ? '–' : m.toFixed(m < 10 ? 1 : 0) + ' m'; }

function pad(n) { return String(n).padStart(2, '0'); }

// "Today 18:42:05", "Yesterday 18:42:05", or the weekday.
function when(t) {
  const d = new Date(t), now = new Date();
  const day = (x) => x.getFullYear() * 1000 + x.getMonth() * 40 + x.getDate();
  const yd = new Date(now);
  yd.setDate(now.getDate() - 1);
  const name = day(d) === day(now) ? 'Today' : day(d) === day(yd) ? 'Yesterday' : d.toLocaleDateString([], { weekday: 'short' });
  return name + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
}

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
function ribbon(r, half, width, n) {
  const pos = [];
  let prev = null;
  for (let i = 0; i <= n; i++) {
    const a = -half + 2 * half * i / n;
    const ok = r <= reach(a);
    if (ok) {
      const inner = alongFloor(a, r - width / 2), outer = alongFloor(a, r + width / 2);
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
      '<canvas class="sv-canvas" aria-label="The flat, with what the sensor sees"></canvas>' +
      '<div class="sv-clock">' +
        '<button type="button" class="sv-live" aria-pressed="true" title="Back to what it sees now">Live</button>' +
        '<span class="sv-when"></span>' +
      '</div>' +
      '<div class="sv-modes" role="group" aria-label="Look from">' +
        '<button type="button" data-mode="above" aria-label="From above" title="The whole flat from above">' +
          '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="4.5" y="3" width="15" height="18" rx="2"/><path d="M4.5 12.5h8.5M13 3v13"/></svg></button>' +
        '<button type="button" data-mode="eye" aria-label="Sensor\u2019s eye" title="As the sensor sees it, 120\u00b0 across">' +
          '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M2.5 12s3.5-6 9.5-6 9.5 6 9.5 6-3.5 6-9.5 6-9.5-6-9.5-6z"/><circle cx="12" cy="12" r="2.8"/></svg></button>' +
      '</div>' +
      '<div class="sv-replay">' +
        '<button type="button" class="sv-play" aria-label="Play" hidden>' +
          '<svg class="i-play" viewBox="0 0 24 24" aria-hidden="true"><path d="M8 5v14l11-7z"/></svg>' +
          '<svg class="i-pause" viewBox="0 0 24 24" aria-hidden="true" hidden><path d="M6 5h4v14H6zM14 5h4v14h-4z"/></svg>' +
        '</button>' +
        '<button type="button" class="sv-speed" aria-label="Playback speed: normal" hidden>1\u00d7</button>' +
      '</div>' +
    '</div>' +
    '<div class="sv-striprow">' +
      '<button type="button" class="sv-day" data-day="1" aria-label="The day before">\u2039</button>' +
      '<canvas class="sv-strip" aria-label="The last 24 hours; drag along it to look back"></canvas>' +
      '<button type="button" class="sv-day" data-day="-1" aria-label="The day after" disabled>\u203a</button>' +
    '</div>' +
    // Where the user really is: tap the floor for a dot, then say so. Kept with what the sensor saw, for tuning.
    '<div class="sv-here">' +
      '<button type="button" class="sv-here-clear" aria-label="Take the dot away" title="Take the dot away" hidden>' +
        '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M7 7l10 10M17 7L7 17"/></svg></button>' +
      '<button type="button" class="sv-here-go" disabled><i aria-hidden="true"></i>' +
        '<svg class="i-done" viewBox="0 0 24 24" aria-hidden="true" hidden><path d="M5 12.5l4.5 4.5L19 7.5"/></svg>' +
        '<span>Tap the floor where you are</span></button>' +
    '</div>' +
    '<div class="sv-legend">' +
      '<span title="Where the tracker puts someone"><i class="k-person"></i>Person</span>' +
      '<span title="How far away someone sitting or lying still is"><i class="k-still"></i>Still</span>' +
      '<span title="Floor walked on over the last day, brighter for longer"><i class="k-foot"></i>Walked</span>' +
      '<span title="The floor the sensor can see"><i class="k-fan"></i>In view</span>' +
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
    person: new THREE.Color(css('--gold', '#FF6F5E')),
    still: new THREE.Color(css('--amber', '#FFB46B')),
    foot: new THREE.Color(css('--flame', '#9A7BFF'))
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

  // The floor the tracker can see: its fan, cut off by the walls and let through the doors, and faint metre arcs.
  const FAN_N = 120;
  const far = across(REACH, SENSOR);
  const fanShape = new THREE.Shape();
  fanShape.moveTo(SENSOR.x, SENSOR.z);
  const fanEdge = [];
  for (let i = 0; i <= FAN_N; i++) {
    const a = -TRACKER_HALF + 2 * TRACKER_HALF * i / FAN_N;
    const p = alongFloor(a, Math.min(far, reach(a)));
    fanShape.lineTo(p.x, p.z);
    fanEdge.push(new THREE.Vector3(p.x, 0.006, p.z));
  }
  const fan = new THREE.Mesh(new THREE.ShapeGeometry(fanShape).rotateX(Math.PI / 2),
    new THREE.MeshBasicMaterial({ color: colours.person, transparent: true, opacity: dark ? 0.1 : 0.11, depthWrite: false, side: THREE.DoubleSide }));
  fan.position.y = 0.004;
  world.add(fan);
  const fanMat = new THREE.LineBasicMaterial({ color: colours.person, transparent: true, opacity: 0.4 });
  world.add(new THREE.Line(new THREE.BufferGeometry().setFromPoints(fanEdge), fanMat));
  const arcs = [];
  for (let r = 1; r < far; r++) {
    let prev = null;
    for (let i = 0; i <= FAN_N; i++) {
      const a = -TRACKER_HALF + 2 * TRACKER_HALF * i / FAN_N;
      if (r <= reach(a)) {
        const p = alongFloor(a, r);
        if (prev) { arcs.push(prev.x, 0.006, prev.z, p.x, 0.006, p.z); }
        prev = p;
      } else {
        prev = null;
      }
    }
  }
  const arcGeo = new THREE.BufferGeometry();
  arcGeo.setAttribute('position', new THREE.Float32BufferAttribute(arcs, 3));
  world.add(new THREE.LineSegments(arcGeo, new THREE.LineBasicMaterial({ color: new THREE.Color(colours.soft), transparent: true, opacity: 0.22 })));

  // The sensor itself, up high, its flat front facing into the room.
  const sensor = new THREE.Mesh(new THREE.BoxGeometry(0.09, 0.11, 0.035),
    new THREE.MeshBasicMaterial({ color: dark ? 0xe8e0ec : 0x3a2c40 }));
  sensor.position.set(SENSOR.x, SENSOR.height, SENSOR.z);
  sensor.rotation.y = Math.PI / 2 - SENSOR.facing;
  world.add(sensor);
  world.add(new THREE.Line(new THREE.BufferGeometry().setFromPoints(
    [new THREE.Vector3(SENSOR.x, 0, SENSOR.z), new THREE.Vector3(SENSOR.x, SENSOR.height - 0.055, SENSOR.z)]), edgeMat));
  const sensorDot = new THREE.Mesh(new THREE.CircleGeometry(0.09, 24).rotateX(-Math.PI / 2),
    new THREE.MeshBasicMaterial({ color: dark ? 0xe8e0ec : 0x3a2c40, depthWrite: false }));
  sensorDot.position.set(SENSOR.x, 0.01, SENSOR.z);
  world.add(sensorDot);

  // Someone resting: the range radar's still distance, an arc on the floor where the sensor can see.
  const restMat = new THREE.MeshBasicMaterial({ color: colours.still, transparent: true, opacity: 0, depthWrite: false, side: THREE.DoubleSide });
  let restArc = null;
  let restR = -1;
  let restLabel = null;
  const placeRest = (r) => {
    if (Math.abs(r - restR) < 0.01) { return; }
    restR = r;
    if (restArc) { world.remove(restArc); restArc.geometry.dispose(); }
    restArc = new THREE.Mesh(ribbon(r, RANGE_HALF, 0.06, 150), restMat);
    restArc.position.y = 0.012;
    world.add(restArc);
    const text = 'still at ' + metres(r);
    if (!restLabel || restLabel.userData.text !== text) {
      if (restLabel) { world.remove(restLabel); restLabel.material.map.dispose(); }
      restLabel = label(text, '#' + colours.still.getHexString(), 0.17);
      restLabel.userData.text = text;
      world.add(restLabel);
    }
    // Beside the arc, on whichever ray near the middle is still in view.
    let a = 0;
    for (let i = 0; i < 60 && r > reach(a); i++) { a = (i % 2 ? -1 : 1) * Math.ceil(i / 2) * 0.05; }
    const p = alongFloor(a, r + 0.22);
    restLabel.position.set(p.x, 0.12, p.z);
  };

  // Where people have walked: squares of floor, brighter the longer someone was there.
  const FOOT_MAX = 6000;
  const foot = new THREE.InstancedMesh(new THREE.PlaneGeometry(0.19, 0.19).rotateX(-Math.PI / 2),
    new THREE.MeshBasicMaterial({ color: 0xffffff, transparent: true, opacity: dark ? 0.55 : 0.5, depthWrite: false }), FOOT_MAX);
  foot.count = 0;
  foot.position.y = 0.009;
  world.add(foot);
  const loadFootprints = () => {
    fetch('/api/sensor/footprints', { credentials: 'same-origin' })
      .then((r) => (r.ok ? r.json() : null)).catch(() => null)
      .then((cells) => {
        if (!cells || !view) { return; }
        const top = Math.log(1 + Math.max(1, ...cells.map((c) => c.seconds)));
        const m = new THREE.Matrix4(), c = new THREE.Color();
        let n = 0;
        for (const cell of cells) {
          if (n >= FOOT_MAX || Math.hypot(cell.x, cell.y) > 8) { continue; }
          const at = toFloor(cell.x, cell.y, SENSOR);
          m.makeTranslation(at.x, 0, at.z);
          foot.setMatrixAt(n, m);
          const k = 0.15 + 0.85 * Math.log(1 + cell.seconds) / top;
          foot.setColorAt(n, c.copy(colours.night).lerp(colours.foot, k));
          n++;
        }
        foot.count = n;
        foot.instanceMatrix.needsUpdate = true;
        if (foot.instanceColor) { foot.instanceColor.needsUpdate = true; }
      });
  };

  // People: a figure where the tracker puts each one, a ring for how sure it is, a fading trail behind.
  const people = new Map();
  // Only the figures and the walls are lit, so they read as solid; everything else is light itself.
  scene.add(new THREE.HemisphereLight(0xffffff, 0x777777, 2.4));
  const sun = new THREE.DirectionalLight(0xffffff, 1.6);
  sun.position.set(2, 5, 3);
  scene.add(sun);
  const personMat = new THREE.MeshLambertMaterial({ color: colours.person, transparent: true });
  const makePerson = () => {
    const g = new THREE.Group();
    const body = new THREE.Mesh(new THREE.CapsuleGeometry(0.17, 1.05, 6, 16), personMat.clone());
    body.position.y = 0.17 + 0.525;
    const head = new THREE.Mesh(new THREE.SphereGeometry(0.12, 20, 14), body.material);
    head.position.y = 1.5;
    const ring = new THREE.Mesh(new THREE.RingGeometry(0.9, 1, 48).rotateX(-Math.PI / 2),
      new THREE.MeshBasicMaterial({ color: colours.person, transparent: true, opacity: 0.6, depthWrite: false, side: THREE.DoubleSide }));
    ring.position.y = 0.014;
    g.add(body, head, ring);
    const tg = new THREE.BufferGeometry();
    tg.setAttribute('position', new THREE.BufferAttribute(new Float32Array(TRAIL_POINTS * 3), 3));
    tg.setDrawRange(0, 0);
    const trail = new THREE.Line(tg,
      new THREE.LineBasicMaterial({ color: colours.person, transparent: true, opacity: 0.7 }));
    const tag = label('', colours.soft, 0.15);
    world.add(g, trail, tag);
    return { g, body, ring, trail, tag, tagText: '', pos: null, goal: null, seen: 0, fade: 0, history: [], snap: false };
  };
  // On a jump in time the trails would join two moments that never followed each other.
  const clearTrails = () => people.forEach((p) => { p.history.length = 0; p.snap = true; });

  // What is shown: the latest live reading, or a moment from the recording.
  let reading = null;
  let heardAt = 0;
  let lastLive = null;
  // What is seen, as chips in the sheet's head: lit while someone is there.
  const chip = (text, on) => '<span class="tag state' + (on ? ' on' : '') + '">' + text + '</span>';
  const tell = (chips) => { sayEl.innerHTML = chips.join(''); };
  const named = (x, z) => areaAt(x, z) || 'Beyond the wall';
  const take = (r) => {
    reading = r;
    const now = performance.now();
    const seen = new Set();
    for (const t of r.tracker.targets) {
      seen.add(t.n);
      let p = people.get(t.n);
      if (!p) { p = makePerson(); people.set(t.n, p); }
      const at = toFloor(t.x, t.y);
      p.goal = new THREE.Vector3(at.x, 0, at.z);
      if (!p.pos || p.snap) { p.pos = p.goal.clone(); p.snap = false; }
      p.seen = now;
      p.res = t.resolution || 0.4;
      p.speed = t.speed;
      p.history.push({ at: now, x: at.x, z: at.z });
    }
    people.forEach((p, n) => { if (!seen.has(n)) { p.goal = null; } });
    say();
  };
  const nothing = () => {
    reading = null;
    people.forEach((p) => { p.goal = null; });
    tell([chip('Nothing recorded then')]);
  };
  const say = () => {
    const r = reading;
    if (!r) { return; }
    if (!r.online) { tell([chip('Sensor off')]); return; }
    const chips = r.tracker.targets.map((t) => {
      const at = toFloor(t.x, t.y);
      return chip(named(at.x, at.z) + (Math.abs(t.speed) > 0.05 ? ', moving' : ''), true);
    });
    const g = r.range;
    if (!chips.length) {
      if (g.presence && g.still && g.stillDistance != null) { chips.push(chip('Still, ' + metres(across(g.stillDistance)) + ' away', true)); }
      else if (g.presence) { chips.push(chip('Something still', true)); }
      else { chips.push(chip('Nobody seen')); }
    }
    tell(chips);
  };

  // Where to look from. Dragging turns the view around from wherever it is; pinching or the wheel goes nearer.
  const target = new THREE.Vector3(WIDTH / 2, 0, DEPTH / 2);
  let mode = 'above';
  let orbit = { theta: 0, phi: 0.6, dist: 12 };
  const modeBtns = root.querySelectorAll('[data-mode]');
  const setMode = (m) => {
    mode = m;
    // Looking out of the sensor, its own case would fill the picture.
    sensor.visible = m !== 'eye';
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
      camera.position.set(SENSOR.x, SENSOR.height, SENSOR.z);
      target.set(SENSOR.x + AHEAD.x * Math.cos(pitch), SENSOR.height + Math.sin(pitch), SENSOR.z + AHEAD.z * Math.cos(pitch));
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
    const r = reading;
    const seen = r && r.online && r.tracker ? r.tracker.targets.map((t) => {
      const f = toFloor(t.x, t.y);
      return { n: t.n, sensorX: t.x, sensorY: t.y, x: f.x, z: f.z };
    }) : [];
    const p = shown;
    const body = { x: here.spot.x, z: here.spot.z, at: looking && wanted != null ? Math.round(wanted) : Date.now(), seen,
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

  // The last 24 hours, one letter a minute from the recording; drag along it to look back.
  const strip = root.querySelector('.sv-strip');
  const sctx = strip.getContext('2d');
  const liveBtn = root.querySelector('.sv-live');
  const playBtn = root.querySelector('.sv-play');
  const speedBtn = root.querySelector('.sv-speed');
  const whenEl = root.querySelector('.sv-when');
  const dayBtns = root.querySelectorAll('.sv-day');
  let outline = null;
  let dayBack = 0;
  let looking = false;   // at the recording rather than live
  let wanted = null;     // the moment asked for
  let playing = false;
  let speed = 1;
  const span = () => { const end = Date.now() - dayBack * DAY; return { start: end - DAY, end }; };
  const RANK = { '0': 1, 's': 2, '1': 3, '2': 3, '3': 3 };
  const letterAt = (t) => {
    if (!outline) { return '.'; }
    const i = Math.floor((t - outline.from) / outline.step);
    return i >= 0 && i < outline.minutes.length ? outline.minutes[i] : '.';
  };
  const drawStrip = () => {
    const dpr = Math.min(2, (window.devicePixelRatio || 1) * (strip.currentCSSZoom || 1));
    const w = strip.clientWidth, h = strip.clientHeight;
    if (!w || !h) { return; }
    if (strip.width !== Math.round(w * dpr) || strip.height !== Math.round(h * dpr)) {
      strip.width = Math.round(w * dpr); strip.height = Math.round(h * dpr);
    }
    sctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    sctx.clearRect(0, 0, w, h);
    sctx.beginPath();
    sctx.roundRect(0, 0, w, h, 8);
    sctx.fillStyle = 'rgba(' + colours.lift + ', .06)';
    sctx.fill();
    sctx.save();
    sctx.clip();
    const { start, end } = span();
    const now = Date.now();
    const head = 16, barH = h - head - 4;
    const step = outline ? outline.step : DAY;
    const fills = ['', 'rgba(' + colours.lift + ', .16)', '#' + colours.still.getHexString(), '#' + colours.person.getHexString()];
    for (let x = 0; x < w; x++) {
      const t0 = start + x / w * DAY, t1 = start + (x + 1) / w * DAY;
      if (t0 > now) { break; }
      let best = 0;
      for (let t = t0; t < t1 && best < 3; t += step) { best = Math.max(best, RANK[letterAt(t)] || 0); }
      if (!best) { continue; }
      const hh = best === 1 ? barH * 0.3 : best === 2 ? barH * 0.65 : barH;
      sctx.fillStyle = fills[best];
      sctx.fillRect(x, head + barH - hh, 1, hh);
    }
    sctx.font = '500 11px Manrope, system-ui, sans-serif';
    sctx.textBaseline = 'top';
    const d = new Date(start);
    d.setMinutes(0, 0, 0);
    for (; d.getTime() <= end; d.setHours(d.getHours() + 1)) {
      const t = d.getTime();
      if (d.getHours() % 6 || t < start) { continue; }
      const x = Math.round((t - start) / DAY * w);
      sctx.fillStyle = 'rgba(' + colours.lift + ', .22)';
      sctx.fillRect(x, 0, 1, h);
      // A label that would run off the right-hand end is left out; the line alone still marks the hour.
      const label = pad(d.getHours()) + ':00';
      if (x + 4 + sctx.measureText(label).width > w) { continue; }
      sctx.fillStyle = colours.soft;
      sctx.fillText(label, x + 4, 2);
    }
    if (looking && wanted != null && wanted >= start && wanted <= end) {
      const x = Math.round((wanted - start) / DAY * w);
      sctx.fillStyle = colours.text;
      sctx.fillRect(x - 1, 0, 2, h);
    }
    sctx.restore();
  };
  const paintDays = () => {
    const days = outline ? Math.ceil((Date.now() - outline.from) / DAY) : 1;
    dayBtns[0].disabled = dayBack + 1 >= days;
    dayBtns[1].disabled = dayBack === 0;
  };
  const loadOutline = () => {
    fetch('/api/sensor/history', { credentials: 'same-origin' })
      .then((r) => (r.ok ? r.json() : null)).catch(() => null)
      .then((o) => {
        if (!view) { return; }
        if (o && typeof o.minutes === 'string') { outline = o; }
        paintDays();
        drawStrip();
      });
  };
  let whenText = '';
  const paintTime = () => {
    liveBtn.setAttribute('aria-pressed', String(!looking));
    playBtn.hidden = !looking;
    playBtn.setAttribute('aria-label', playing ? 'Pause' : 'Play');
    // An svg has no hidden property, so the attribute is set directly.
    playBtn.querySelector('.i-play').toggleAttribute('hidden', playing);
    playBtn.querySelector('.i-pause').toggleAttribute('hidden', !playing);
    speedBtn.hidden = !looking;
    speedBtn.textContent = speed + '\u00d7';
    speedBtn.setAttribute('aria-label', 'Playback speed: ' + (speed === 1 ? 'normal' : speed + ' times'));
    const text = looking && wanted != null ? when(wanted) : 'Now';
    if (text !== whenText) { whenEl.textContent = text; whenText = text; }
  };

  // One frame at a time while dragging: the latest asked for wins, one request in flight.
  let inflight = false;
  let again = false;
  const frames = (at, seconds) => fetch('/api/sensor/history/frames?at=' + Math.round(at) + '&seconds=' + seconds, { credentials: 'same-origin' })
    .then((r) => (r.ok ? r.json() : [])).catch(() => []);
  const show = (f) => {
    wanted = f.at;
    shown = placedAt(f.at);
    if (f.reading) { take(f.reading); } else { nothing(); }
  };
  const fetchFrame = () => {
    if (inflight) { again = true; return; }
    inflight = true;
    const t = wanted;
    frames(t, 0).then((fs) => {
      inflight = false;
      if (!view) { return; }
      if (again) { again = false; fetchFrame(); return; }
      if (!looking || playing || wanted !== t) { return; }
      show(fs[0] || { at: t, reading: null });
      drawStrip();
    });
  };
  const seek = (t) => {
    pause();
    looking = true;
    wanted = Math.min(t, Date.now() - 1000);
    clearTrails();
    paintTime();
    drawStrip();
    fetchFrame();
  };

  // Playing: fetched half a minute at a time, paced by the clock at the chosen speed, back to live once it catches up.
  let buffer = [];
  let from = 0, began = 0;
  let fetching = false, more = true;
  let timer = 0;
  const fetchChunk = (at) => {
    fetching = true;
    frames(at, CHUNK_S).then((fs) => {
      fetching = false;
      if (!view || !playing) { return; }
      if (!fs.length) { more = false; return; }
      buffer.push(...fs);
      // Fewer than asked for: the recording ran into now.
      if (fs.length < 1 + CHUNK_S * 1000 / FRAME_MS) { more = false; }
    });
  };
  const step = () => {
    const due = from + (performance.now() - began) * speed;
    if (due >= Date.now() - 1000) { goLive(); return; }
    while (buffer.length && buffer[0].at <= due) { show(buffer.shift()); }
    const lastAt = buffer.length ? buffer[buffer.length - 1].at : Math.max(wanted || 0, due);
    // Ten seconds' warning at any speed, so a fast playback never runs out of fetched frames.
    if (!fetching && more && lastAt - due < 10000 * speed) { fetchChunk(lastAt + FRAME_MS); }
    if (!buffer.length && !fetching && !more) { goLive(); return; }
    paintTime();
    drawStrip();
  };
  const play = () => {
    if (!looking || playing || wanted == null) { return; }
    playing = true;
    from = wanted;
    began = performance.now();
    buffer = [];
    more = true;
    fetchChunk(from);
    timer = setInterval(step, FRAME_MS);
    paintTime();
  };
  const pause = () => {
    if (!playing) { return; }
    playing = false;
    clearInterval(timer);
    buffer = [];
    paintTime();
  };
  const goLive = () => {
    pause();
    looking = false;
    wanted = null;
    dayBack = 0;
    clearTrails();
    shown = SENSOR;
    if (lastLive) { take(lastLive); } else { sayEl.textContent = 'Waiting for the sensor…'; }
    paintTime();
    loadOutline();
  };
  liveBtn.addEventListener('click', () => { if (looking) { goLive(); } });
  playBtn.addEventListener('click', () => { if (playing) { pause(); } else { play(); } });
  speedBtn.addEventListener('click', () => {
    // Mid-play, carry on from where it is now at the new speed.
    if (playing) { from += (performance.now() - began) * speed; began = performance.now(); }
    speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.length];
    paintTime();
  });
  dayBtns.forEach((b) => b.addEventListener('click', () => {
    const d = Number(b.dataset.day);
    dayBack = Math.max(0, dayBack + d);
    paintDays();
    if (looking && wanted != null) { seek(wanted - d * DAY); } else { drawStrip(); }
  }));
  let scrubbing = false;
  const scrubTo = (e) => {
    const r = strip.getBoundingClientRect();
    const { start, end } = span();
    const t = start + Math.min(1, Math.max(0, (e.clientX - r.left) / Math.max(1, r.width))) * DAY;
    seek(Math.min(t, end));
  };
  strip.addEventListener('pointerdown', (e) => {
    strip.setPointerCapture(e.pointerId);
    scrubbing = true;
    scrubTo(e);
  });
  strip.addEventListener('pointermove', (e) => { if (scrubbing) { scrubTo(e); } });
  const scrubEnd = () => { scrubbing = false; };
  strip.addEventListener('pointerup', scrubEnd);
  strip.addEventListener('pointercancel', scrubEnd);

  const resize = () => {
    const w = stage.clientWidth, h = stage.clientHeight;
    renderer.setSize(w, h, false);
    camera.aspect = w / Math.max(1, h);
    place();
    drawStrip();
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
    const live = reading && reading.online;
    const range = reading && reading.range;
    const rest = live && range.presence && range.still && range.stillDistance != null && !reading.tracker.targets.length
      ? Math.max(0.1, across(range.stillDistance)) : null;
    restMat.opacity += ((rest != null ? 0.85 : 0) - restMat.opacity) * k;
    if (rest != null) { placeRest(rest); }
    if (restLabel) { restLabel.material.opacity = restMat.opacity; }

    people.forEach((p, n) => {
      const there = live && p.goal;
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
      const text = p.pos ? metres(Math.hypot(p.pos.x - SENSOR.x, p.pos.z - SENSOR.z)) : '';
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
        people.delete(n);
      }
    });
    renderer.render(scene, camera);
  };

  // Live readings while the view is open; they keep coming while looking back, and show again on Live.
  let es = null;
  let retry = 0;
  const connect = () => {
    if (es) { es.close(); }
    es = new EventSource('/api/sensor/live');
    es.addEventListener('reading', (e) => {
      let r;
      try { r = JSON.parse(e.data); } catch (err) { return; /* the next one is whole */ }
      lastLive = r;
      heardAt = performance.now();
      if (!looking) { take(r); }
    });
    es.onerror = () => {
      if (es.readyState === 2) { clearTimeout(retry); retry = setTimeout(connect, 3000); }
    };
  };
  connect();
  loadFootprints();
  loadOutline();
  const footTimer = setInterval(loadFootprints, 15000);
  const outlineTimer = setInterval(() => { if (!looking) { loadOutline(); } }, 60000);

  // A new place redraws the whole view from there.
  const takePlacement = (p) => {
    if (!p || !view) { return; }
    const a = placement && placement.placement, b = p.placement;
    const moved = !a || a.x !== b.x || a.z !== b.z || a.height !== b.height || a.facing !== b.facing;
    usePlacement(p);
    if (moved && !looking) { close(true); }
  };
  const placementTimer = setInterval(() => { loadPlacement().then(takePlacement); }, 60000);
  const staleTimer = setInterval(() => {
    if (!looking && lastLive && performance.now() - heardAt > 30000) { tell([chip('No word for a while')]); }
  }, 5000);

  const onVisible = () => {
    if (document.hidden) { cancelAnimationFrame(frame); frame = 0; pause(); if (es) { es.close(); es = null; } }
    else if (!frame) { last = performance.now(); tick(); connect(); if (!looking) { loadOutline(); } }
  };
  document.addEventListener('visibilitychange', onVisible);

  // Again: closed only to be drawn afresh from where the sensor now stands.
  const close = (again) => {
    cancelAnimationFrame(frame);
    clearTimeout(here.timer);
    clearInterval(placementTimer);
    pause();
    clearInterval(footTimer);
    clearInterval(outlineTimer);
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
  return { close };
}
