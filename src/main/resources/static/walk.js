// The calibration walk (/api/sensors/walk): one dot after another on the floor plan to stand on, while every sensor is
// read; with the last one the readings of all of them are corrected together. The server keeps the walk, so closing the
// sheet and opening it again comes back to the same dot. Loaded by app.js when a walk is opened.
const EVERY = 400;
const TICK = '<svg viewBox="0 0 12 12" aria-hidden="true"><path d="M2.5 6.4l2.3 2.3 4.7-5"/></svg>';
const CLOCK = '<svg viewBox="0 0 12 12" aria-hidden="true"><circle cx="6" cy="6" r="4.5"/><path d="M6 3.5V6l1.8 1.2"/></svg>';
const BACK = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M15 6l-6 6 6 6"/></svg>';
const ROOMS = { LIVING_ROOM: 'Living room', BEDROOM: 'Bedroom', KITCHEN: 'Kitchen' };

const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c]);
const cm = (m) => (m < 1 ? Math.round(m * 100) + ' cm' : m.toFixed(1) + ' m');

// The nearest wall or window from a spot along each axis, as the two lines someone can pace out: {x, z, far, side}.
function toWalls(flat, x, z) {
  const lines = flat.WALLS.map((w) => [w[0], w[1], w[2], w[3], w[4] / 2]).concat(flat.GLAZING.map((g) => [g[0], g[1], g[2], g[3], 0.125]));
  const way = (dx, dz) => {
    let best = Infinity;
    lines.forEach(([x0, z0, x1, z1, half]) => {
      const upright = Math.abs(x1 - x0) < 0.01;
      if (dx && upright && z >= Math.min(z0, z1) && z <= Math.max(z0, z1) && (x0 - x) * dx > 0) { best = Math.min(best, Math.abs(x0 - x) - half); }
      if (dz && !upright && x >= Math.min(x0, x1) && x <= Math.max(x0, x1) && (z0 - z) * dz > 0) { best = Math.min(best, Math.abs(z0 - z) - half); }
    });
    return { dx, dz, far: best };
  };
  const nearer = (a, b) => (a.far <= b.far ? a : b);
  return [nearer(way(-1, 0), way(1, 0)), nearer(way(0, -1), way(0, 1))].filter((w) => isFinite(w.far) && w.far > 0.3);
}

// root: where to draw; sub: the sheet's line under its name; sensors(): [{number, room, name}]; places(): where they hang;
// post(path): changes, with the page's own token; done(): back to the sheet.
export function walk({ root, sub, flat, sensors, places, post, start, done, changed }) {
  let view = null, timer = 0, busy = false, closed = false, awake = null, asked = 0;
  const roomOf = (n) => { const s = sensors().find((q) => q.number === n); return (s && s.room) || ''; };
  const nameOf = (n) => { const s = sensors().find((q) => q.number === n); return s ? s.name : 'Sensor ' + n; };

  root.innerHTML = '<div class="wk-plan"></div><div class="wk-side">' +
    '<div class="wk-bar"><button type="button" class="wk-back" aria-label="Back to the dot before">' + BACK + '</button>' +
    '<div class="wk-pips" aria-hidden="true"></div><button type="button" class="wk-stop">Stop</button></div>' +
    '<p class="wk-say" aria-live="polite"></p>' +
    '<div class="wk-acts"><button type="button" class="wk-here"><i></i><span>I\u2019m there</span></button>' +
    '<button type="button" class="wk-soft wk-near">I\u2019m kinda there</button><button type="button" class="wk-soft wk-skip">I can\u2019t stand there</button>' +
    '<button type="button" class="wk-soft wk-wait" hidden>Not there yet</button></div>' +
    '<div class="wk-found" hidden></div></div>';
  const $ = (s) => root.querySelector(s);

  const W = flat.WIDTH, D = flat.DEPTH;
  const edge = (v, max) => Math.min(Math.max(v, 0.125), max - 0.125);
  $('.wk-plan').innerHTML = '<svg viewBox="-0.1 -0.1 ' + (W + 0.2) + ' ' + (D + 0.2) + '" role="img"><g class="walls">' + flat.WALLS.map((w) =>
    '<line class="wall" x1="' + edge(w[0], W) + '" y1="' + edge(w[1], D) + '" x2="' + edge(w[2], W) + '" y2="' + edge(w[3], D) +
    '" stroke-width="' + Math.max(0.045, w[4] * 0.45).toFixed(3) + '"/>').join('') + '</g>' +
    flat.GLAZING.map((g) => '<line class="glass" x1="' + g[0] + '" y1="' + g[1] + '" x2="' + g[2] + '" y2="' + g[3] + '"/>').join('') +
    '<g class="wk-ways"></g><g class="wk-dots"></g><g class="wk-eyes"></g>' +
    '<g class="wk-me"><circle class="wk-pulse" r=".42"/><circle class="wk-dot" r=".24"/><text text-anchor="middle" transform="translate(0 .09) scale(.01)"></text></g></svg>';

  function drawEyes() {
    const at = places();
    $('.wk-eyes').innerHTML = Object.keys(at).map((n) => '<g data-room="' + esc(roomOf(+n)) + '" class="wk-eye' +
      (view && view.sees.includes(+n) ? ' lit' : '') + '"><circle cx="' + at[n].x + '" cy="' + at[n].z + '" r=".15"/></g>').join('');
  }

  function drawDots() {
    const going = view.stage === 'GOING' || view.stage === 'HOLDING';
    $('.wk-dots').innerHTML = view.dots.map((d, i) => {
      if (going && i === view.at) { return ''; }
      const t = 'translate(' + d.x + ' ' + d.z + ')';
      return d.stood === 'NOT' ? '<g class="wk-not" transform="' + t + '"><path d="M-.09-.09.09.09M.09-.09-.09.09"/></g>'
        : d.stood ? '<g class="wk-ok' + (d.seen.length ? '' : ' unseen') + '" transform="' + t + '"><circle r=".15"/><path d="M-.07 0l.05.05.09-.1"/></g>'
          : '<circle class="wk-next" r=".07" cx="' + d.x + '" cy="' + d.z + '"/>';
    }).join('');
    const me = $('.wk-me'), d = view.dots[view.at];
    me.style.display = going && d ? '' : 'none';
    if (!going || !d) { $('.wk-ways').innerHTML = ''; return; }
    // Its place on the plan in the drawing's own units, so it glides from one dot to the next.
    me.style.setProperty('--slide-x', d.x + 'px');
    me.style.setProperty('--slide-y', d.z + 'px');
    me.querySelector('text').textContent = view.at + 1;
    // How far the dot is from the nearest wall each way: two lengths to pace out.
    const ways = view.stage === 'HOLDING' ? [] : toWalls(flat, d.x, d.z);
    // Each length is written on the side of its line the other line is not on, so two short ones never cross.
    const side = ways.find((w) => w.dx), up = ways.find((w) => w.dz);
    $('.wk-ways').innerHTML = ways.map((w) => {
      const x = d.x + w.dx * w.far, z = d.z + w.dz * w.far, mx = d.x + w.dx * (w.far + 0.24) / 2, mz = d.z + w.dz * (w.far + 0.24) / 2;
      const left = !!side && side.dx > 0, below = !!up && up.dz < 0;
      const at = w.dx ? [mx, mz + (below ? 0.3 : -0.1), 'middle'] : [mx + (left ? -0.1 : 0.1), mz + 0.09, left ? 'end' : 'start'];
      return '<line x1="' + (d.x + w.dx * 0.24) + '" y1="' + (d.z + w.dz * 0.24) + '" x2="' + x + '" y2="' + z + '"/>' +
        '<text transform="translate(' + at[0] + ' ' + at[1] + ') scale(.01)" text-anchor="' + at[2] + '">' + w.far.toFixed(1) + ' m</text>';
    }).join('');
  }

  function say(html) { const p = $('.wk-say'); if (p.said !== html) { p.said = html; p.innerHTML = html; } }

  function paint(error) {
    if (closed || !view) { return; }
    const going = view.stage === 'GOING', holding = view.stage === 'HOLDING', over = view.stage === 'DONE', d = view.dots[view.at];
    root.dataset.stage = view.stage;
    drawEyes();
    drawDots();
    $('.wk-plan svg').setAttribute('aria-label', (going || holding) && d ? 'Dot ' + (view.at + 1) + ', ' + (ROOMS[d.room] || 'between rooms') : 'Floor plan');
    $('.wk-pips').innerHTML = view.dots.map((q, i) => '<i class="' + (q.stood === 'NOT' ? 'not' : q.stood ? 'ok' : i === view.at && !over ? 'now' : '') + '"></i>').join('');
    sub.textContent = over ? 'Finished' : view.stage === 'WORKING' ? 'Working it out\u2026' : d ? 'Dot ' + (view.at + 1) + ' of ' + view.dots.length + (ROOMS[d.room] ? ', ' + ROOMS[d.room].toLowerCase() : '') : '';
    $('.wk-back').disabled = busy || !going || view.at === 0;
    $('.wk-stop').textContent = over ? 'Close' : 'Stop';
    const here = $('.wk-here');
    here.disabled = !going || busy;
    here.classList.toggle('holding', holding);
    here.style.setProperty('--for', view.seconds + 's');
    here.querySelector('span').textContent = holding ? (view.left ? String(view.left) : '\u2026') : 'I\u2019m there';
    here.setAttribute('aria-label', holding ? 'Stay there, ' + view.left + ' seconds' : 'I\u2019m there');
    const resting = !!d && d.pose !== 'STAND';
    $('.wk-skip').hidden = !going;
    $('.wk-near').hidden = !going || resting;
    $('.wk-skip').classList.toggle('wk-wide', going && resting);
    $('.wk-skip').textContent = resting ? 'Skip this' : 'I can\u2019t stand there';
    $('.wk-near').disabled = $('.wk-skip').disabled = busy;
    $('.wk-wait').hidden = !holding;
    $('.wk-acts').hidden = over || view.stage === 'WORKING';
    say(error ? '<b class="wk-bad">' + esc(error) + '</b>' : going ? '<b>' + esc(ask(d)) + '</b><span>' + CLOCK + view.seconds + ' seconds</span>'
      : holding ? (resting ? '<b>Stay as you are</b>' : view.left ? '<b>Stay there, sway a little</b>' : '<b>No sensor sees you, move a little</b>')
        : view.stage === 'WORKING' ? '<b>Comparing the readings\u2026</b>' : over ? '<b>' + verdict() + '</b>' : '');
    const found = $('.wk-found');
    found.hidden = !over;
    if (over && !found.innerHTML) { drawFound(found); }
  }

  // What to do on a dot: stand on it, or sit or lie down on what is there.
  function ask(d) {
    const on = d.name || 'dot ' + (view.at + 1);
    return d.pose === 'SIT' ? 'Sit on ' + on : d.pose === 'LIE' ? 'Lie on ' + on : 'Stand on dot ' + (view.at + 1);
  }

  function verdict() {
    const n = view.found.filter((f) => f.outcome === 'PLACED' || f.outcome === 'KEPT').length;
    return n === view.found.length ? 'All sensors calibrated' : n ? n + ' of ' + view.found.length + ' sensors calibrated' : 'Nothing changed';
  }

  // How far off each sensor's readings were, before and now (only its readings: nothing moves a sensor);
  // the bar is that distance, up to a metre.
  function drawFound(box) {
    const bar = (m, cls) => '<i class="' + cls + '" style="width:' + Math.max(3, Math.min(100, m * 100)).toFixed(0) + '%"></i>';
    const order = sensors().map((s) => s.number);
    box.innerHTML = view.found.slice().sort((a, b) => order.indexOf(a.sensor) - order.indexOf(b.sensor)).map((f) =>
      '<div class="wk-one" data-room="' + esc(roomOf(f.sensor)) + '"><div class="wk-line"><i class="wk-who"></i><b>' + esc(nameOf(f.sensor)) + '</b><span>' +
      (f.outcome === 'UNSEEN' ? 'Saw nobody' : f.outcome === 'PLACED' ? 'Off by <s>' + cm(f.before) + '</s> <strong>' + cm(f.after) + '</strong>'
        : f.outcome === 'FEW' ? 'Saw too few dots' : f.outcome === 'MOVED' ? 'Moved or turned?' : f.outcome === 'UNKNOWN' ? 'Its place isn\u2019t known yet' : f.outcome === 'KEPT' ? 'Already right, off by ' + cm(f.before) : 'Couldn\u2019t tell, left as it was') + '</span></div>' +
      (f.outcome === 'PLACED' ? '<div class="wk-bars">' + bar(f.before, 'was') + bar(f.after, 'now') + '</div>' : f.outcome === 'KEPT' ? '<div class="wk-bars">' + bar(f.before, 'now') + '</div>' : '') + '</div>').join('') +
      '<button type="button" class="wk-soft wk-again">Walk again</button>';
    box.querySelector('.wk-again').addEventListener('click', () => { box.innerHTML = ''; send('start'); });
    changed();
  }

  function take(v) {
    // A walk that ended by itself, or was stopped on another screen.
    if (view && v.stage === 'NONE') { leave(); return; }
    view = v;
    paint();
  }

  function send(what) {
    if (busy) { return; }
    busy = true;
    asked++;
    paint();
    post('/api/sensors/walk/' + what).then((v) => { busy = false; if (!closed) { take(v); } })
      .catch((e) => { busy = false; if (view) { paint(e.message); } else { sub.textContent = ''; root.dataset.stage = 'NONE'; say('<b class="wk-bad">' + esc(e.message) + '</b>'); } });
  }

  function look() {
    clearTimeout(timer);
    if (closed) { return; }
    const mine = asked;
    (document.hidden || busy ? Promise.resolve(null) : fetch('/api/sensors/walk', { credentials: 'same-origin', cache: 'no-store' }).then((r) => (r.ok ? r.json() : null)))
      // An answer asked for before a button was pressed does not know of it.
      .then((v) => { if (v && !closed && !busy && mine === asked) { take(v); } })
      .catch(() => { /* asked again in a moment */ })
      .then(() => { if (!closed) { timer = setTimeout(look, EVERY); } });
  }

  // The phone stays awake while someone walks about with it.
  function keepAwake() {
    if (closed || document.hidden || !navigator.wakeLock) { return; }
    navigator.wakeLock.request('screen').then((l) => { if (closed) { l.release(); } else { awake = l; } }).catch(() => { /* it dims as usual */ });
  }
  document.addEventListener('visibilitychange', keepAwake);

  function close() {
    closed = true;
    clearTimeout(timer);
    document.removeEventListener('visibilitychange', keepAwake);
    if (awake) { awake.release().catch(() => { /* gone already */ }); }
  }
  function leave() { close(); done(); }

  $('.wk-here').addEventListener('click', () => send('here'));
  $('.wk-near').addEventListener('click', () => send('here?near=true'));
  $('.wk-skip').addEventListener('click', () => send('skip'));
  $('.wk-wait').addEventListener('click', () => send('back'));
  $('.wk-back').addEventListener('click', () => send('back'));
  $('.wk-stop').addEventListener('click', () => {
    if (!view || busy) { leave(); return; }
    busy = true;
    post('/api/sensors/walk/stop').catch(() => { /* it ends by itself after ten minutes */ }).then(leave);
  });
  keepAwake();
  if (start) { send('start'); }
  look();
  return { close };
}
