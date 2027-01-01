// The test walk (/api/test-walk): a fixed route through the home, one tap for each step, to score the app against
// afterwards. The page shows only what to do next: nothing of what the sensors or the lights make of it. Each tap
// takes the phone's clock at that moment and is sent on; with no connection (outside the front door) it waits and is
// sent later with its real time. The walk's progress lives on the phone, so the sheet closed and opened again, or the
// app started again, comes back to the same step. Loaded by app.js when a test walk is opened.
const BACK = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M15 6l-6 6 6 6"/></svg>';
const TICK = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 12.5l4.5 4.5L19 7.5"/></svg>';
const KEPT = 'home-control-test-walk';
// A walk left alone this long is over: its next tap would say nothing about the minutes between.
const GIVEN_UP_MS = 15 * 60000;
const RETRY_MS = 1500;

const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c]);

// The walk as the phone holds it: {walk, at, since, hold, queue, over, left}. In the phone's storage, so the app started
// again goes on with it; where that is refused (a private window) it lives as long as the page.
let mem = null, memOnly = false;
function kept() {
  if (memOnly) { return mem; }
  try { return JSON.parse(localStorage.getItem(KEPT) || 'null'); } catch (e) { return mem; }
}
function keep(s) {
  mem = s ? JSON.parse(JSON.stringify(s)) : null;
  try { if (s) { localStorage.setItem(KEPT, JSON.stringify(s)); } else { localStorage.removeItem(KEPT); } } catch (e) { memOnly = true; }
}

// Whether a walk is under way on this phone: the sheet then opens on it.
export function testWalkOpen() {
  const s = kept();
  return !!(s && s.walk && !s.over && Date.now() - (s.since || s.walk) < GIVEN_UP_MS);
}

// What is still to send, oldest first, and its sender: it outlives the view, so a walk stopped or finished with taps
// still waiting sends them all the same.
let sending = false, onSent = null;
function pump(post) {
  const s = kept();
  if (sending || !s || !s.queue || !s.queue.length) { return; }
  sending = true;
  const q = s.queue[0];
  post('/api/test-walk/' + q.what, { walk: s.walk, step: q.step, clientAt: q.at, sentAt: Date.now() }).then(() => sent(q, null), (e) => {
    // Refused: the server's file is at another step, and says which. Anything else (no connection, a restart) is asked again.
    if (e && e.status === 409) { sent(q, e); } else { sending = false; setTimeout(() => pump(post), RETRY_MS); if (onSent) { onSent(null); } }
  });
  function sent(done, refused) {
    sending = false;
    const now = kept();
    if (now && now.walk === s.walk) {
      now.queue = refused ? [] : now.queue.filter((x) => !(x.what === done.what && x.step === done.step && x.at === done.at));
      if (refused && !now.over && refused.body && refused.body.taps >= 0) { now.at = refused.body.taps; now.hold = 0; }
      keep(now.over && !now.queue.length && now.left ? null : now);
    }
    if (onSent) { onSent(refused); }
    pump(post);
  }
}

// root: where to draw; sub: the sheet's line under its name; flat: the floor plan; post(path, body): changes, with the
// page's own token; done(): back to the sheet.
export function testWalk({ root, sub, flat, post, done }) {
  let steps = null, closed = false, awake = null, timer = 0, error = '';
  let s = kept();
  // No walk under way: an earlier one's taps still to send are sent now, and dropped only if a new walk starts first.
  if (!testWalkOpen()) { s = s && s.queue && s.queue.length ? Object.assign(s, { over: true, left: true }) : null; }

  root.classList.add('tw');
  root.innerHTML = '<div class="wk-plan"></div><div class="wk-side">' +
    '<div class="wk-bar"><button type="button" class="wk-back" aria-label="Take the last tap back">' + BACK + '</button>' +
    '<div class="wk-pips" aria-hidden="true"></div><button type="button" class="wk-stop">Stop</button></div>' +
    '<p class="wk-say" aria-live="polite"></p>' +
    '<div class="wk-acts"><button type="button" class="wk-here"><i></i><span></span></button></div>' +
    '<div class="tw-end" hidden><i>' + TICK + '</i><b></b></div></div>';
  const $ = (q) => root.querySelector(q);

  const W = flat.WIDTH, D = flat.DEPTH;
  $('.wk-plan').innerHTML = '<svg viewBox="-0.1 -0.1 ' + (W + 0.2) + ' ' + (D + 0.2) + '" role="img" aria-label="Floor plan"><g class="walls">' + flat.WALLS.map((w) =>
    '<line class="wall" x1="' + w[0] + '" y1="' + w[1] + '" x2="' + w[2] + '" y2="' + w[3] + '" stroke-width="' + w[4] + '"/>').join('') +
    flat.GLAZING.map((g) => '<line class="glass" x1="' + g[0] + '" y1="' + g[1] + '" x2="' + g[2] + '" y2="' + g[3] + '"/>').join('') + '</g>' +
    '<g class="wk-me"><circle class="wk-pulse" r=".42"/><circle class="wk-dot" r=".24"/></g></svg>';

  $('.wk-me').style.display = 'none';

  // Where on the plan a step is: the room's own spot, the bathroom's; outside has none.
  function spot(where) {
    const a = flat.AREAS.find((r) => r.id === where);
    if (a) { return a.icon || a.at; }
    const o = where === 'BATHROOM' && flat.OTHER_ROOMS.find((r) => /bath/i.test(r[0]));
    return o ? [o[1], o[2]] : null;
  }

  const live = () => s && s.walk && !s.over;
  // The step whose tap is awaited, and how long the one before is still to be stayed at.
  const left = () => (live() && s.hold ? Math.max(0, Math.ceil((s.since + s.hold * 1000 - Date.now()) / 1000)) : 0);
  const finished = () => live() && s.at >= steps.length && !left();

  function paint() {
    if (closed || !steps) { return; }
    clearTimeout(timer);
    const at = live() ? s.at : 0, wait = left(), over = finished(), unsent = s && s.queue ? s.queue.length : 0;
    const now = wait ? steps[at - 1] : steps[Math.min(at, steps.length - 1)];
    root.dataset.stage = over ? 'DONE' : wait ? 'HOLDING' : 'GOING';
    sub.textContent = over ? 'Done' : 'Step ' + Math.min(at + (wait ? 0 : 1), steps.length) + ' of ' + steps.length;
    const cur = wait ? at - 1 : at;
    $('.wk-pips').innerHTML = steps.map((q, i) => '<i class="' + (i < cur ? 'ok' : i === cur && !over ? 'now' : '') + '"></i>').join('');
    $('.wk-back').disabled = !live() || at === 0 || over;
    $('.wk-stop').textContent = over ? 'Close' : 'Stop';
    const p = over ? null : spot(now.where), me = $('.wk-me');
    me.style.display = p ? '' : 'none';
    if (p) { me.style.setProperty('--slide-x', p[0] + 'px'); me.style.setProperty('--slide-y', p[1] + 'px'); }
    const here = $('.wk-here'), label = here.querySelector('span');
    if (wait && !here.classList.contains('holding')) {
      // The bar fills over the whole stay; opened again half way, it starts where the stay is.
      here.style.setProperty('--for', now.seconds + 's');
      here.querySelector('i').style.animationDelay = Math.min(0, (s.since - Date.now()) / 1000) + 's';
    }
    here.classList.toggle('holding', !!wait);
    here.disabled = !!wait;
    label.textContent = wait ? String(wait) : now.tap;
    $('.wk-acts').hidden = over;
    $('.tw-end').hidden = !over;
    if (over) { $('.tw-end b').textContent = unsent ? 'Sending\u2026' : 'Walk saved'; $('.tw-end').classList.toggle('busy', !!unsent); }
    const say = error ? '<b class="wk-bad">' + esc(error) + '</b>' : over ? '' : '<b>' + esc(wait ? now.during : now.say) + '</b>';
    const line = $('.wk-say');
    if (line.said !== say) { line.said = say; line.innerHTML = say; }
    line.hidden = !say;
    if (wait) { timer = setTimeout(paint, 250); }
  }

  function tap() {
    if (!steps || left() || finished()) { return; }
    const now = Date.now();
    error = '';
    if (!live()) { s = { walk: now, at: 0, queue: [] }; }
    const step = steps[s.at];
    s.queue.push({ what: 'tap', step: s.at, at: now });
    s.at++;
    s.since = now;
    s.hold = step.seconds;
    keep(s);
    paint();
    pump(post);
  }

  function back() {
    if (!live() || s.at === 0 || finished()) { return; }
    const now = Date.now();
    error = '';
    s.at--;
    s.queue.push({ what: 'back', step: s.at, at: now });
    s.since = now;
    s.hold = 0;
    keep(s);
    paint();
    pump(post);
  }

  // The phone stays awake while someone walks about with it.
  function keepAwake() {
    if (closed || document.hidden || !navigator.wakeLock) { return; }
    navigator.wakeLock.request('screen').then((l) => { if (closed) { l.release(); } else { awake = l; } }).catch(() => { /* it dims as usual */ });
  }
  function seen() { keepAwake(); if (!document.hidden) { paint(); pump(post); } }
  document.addEventListener('visibilitychange', seen);

  function close() {
    closed = true;
    clearTimeout(timer);
    onSent = null;
    document.removeEventListener('visibilitychange', seen);
    if (awake) { awake.release().catch(() => { /* gone already */ }); }
  }

  // Stop, or Close once it is walked: the walk is over on this phone; what is still to send goes on being sent.
  function leave() {
    if (live()) {
      if (!finished() && s.at > 0) { s.queue.push({ what: 'stop', step: s.at, at: Date.now() }); }
      s.over = true;
      s.left = true;
      keep(s.queue.length ? s : null);
      pump(post);
    }
    close();
    done();
  }

  onSent = (refused) => {
    if (closed) { return; }
    s = kept() || (s && s.over ? s : null);
    error = refused ? (refused.message || 'The walk went back a step') : '';
    paint();
  };
  $('.wk-here').addEventListener('click', tap);
  $('.wk-back').addEventListener('click', back);
  $('.wk-stop').addEventListener('click', leave);
  keepAwake();
  sub.textContent = '';
  fetch('/api/test-walk', { credentials: 'same-origin', cache: 'no-store' }).then((r) => (r.ok ? r.json() : Promise.reject(new Error())))
    .then((v) => {
      steps = v.steps;
      // A walk whose route changed under it cannot go on.
      if (live() && s.at > steps.length) { s = null; keep(null); }
      paint();
      pump(post);
    })
    .catch(() => { if (!closed) { const line = $('.wk-say'); line.innerHTML = '<b class="wk-bad">The walk couldn\u2019t load. Try again in a moment.</b>'; $('.wk-acts').hidden = true; } });
  return { close };
}
