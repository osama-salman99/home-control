// A sensor's last days to look back through: a strip of 24 hours, one letter a minute from the recording, to drag along,
// arrows for the day before and after, and play at a chosen speed until it catches up with now. The 3D view of the home
// and each sensor's own view both use it; each draws the moments it hands over in its own way.
//
// Its controls are found in root by class: .sv-strip, .sv-day, .sv-live, .sv-when, .sv-play, .sv-speed.
//   api      where the recording is read: api itself, and api + '/frames?at=&seconds='
//   show     draws one recorded moment; ms is how long until the next one (0 for a jump)
//   jumped   a moment elsewhere is about to be shown (trails no longer join up)
//   live     back to what the sensor sees now
const DAY = 86400000;
const CHUNK_S = 30;                    // playback is fetched this many seconds at a time
const FRAME_MS = 200;                  // five frames a second, as recorded
const SPEEDS = [1, 2, 4, 8];           // playback speeds, stepped through by the speed button
const RANK = { '0': 1, 's': 2, '1': 3, '2': 3, '3': 3 };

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

export function timeline({ root, api, show, jumped, live }) {
  const strip = root.querySelector('.sv-strip');
  const sctx = strip.getContext('2d');
  const liveBtn = root.querySelector('.sv-live');
  const playBtn = root.querySelector('.sv-play');
  const speedBtn = root.querySelector('.sv-speed');
  const whenEl = root.querySelector('.sv-when');
  const dayBtns = root.querySelectorAll('.sv-day');
  const style = getComputedStyle(document.documentElement);
  const colour = (name, fallback) => style.getPropertyValue(name).trim() || fallback;
  const lift = colour('--lift', '255,255,255'), soft = colour('--soft', '#AE9B98'), ink = colour('--text', '#F7ECEA');
  // In the colour of the room it is about; its strength is how sure it is that someone was there.
  const strength = [0, 1, .6, 1];

  let outline = null;
  let dayBack = 0;
  let looking = false;   // at the recording rather than live
  let wanted = null;     // the moment asked for
  let playing = false;
  let speed = 1;
  let closed = false;
  const span = () => { const end = Date.now() - dayBack * DAY; return { start: end - DAY, end }; };
  const letterAt = (t) => {
    if (!outline) { return '.'; }
    const i = Math.floor((t - outline.from) / outline.step);
    return i >= 0 && i < outline.minutes.length ? outline.minutes[i] : '.';
  };
  const draw = () => {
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
    sctx.fillStyle = 'rgba(' + lift + ', .06)';
    sctx.fill();
    sctx.save();
    sctx.clip();
    const { start, end } = span();
    const now = Date.now();
    const head = 16, barH = h - head - 4;
    const tone = getComputedStyle(root).getPropertyValue('--tone').trim() || ink;
    const step = outline ? outline.step : DAY;
    for (let x = 0; x < w; x++) {
      const t0 = start + x / w * DAY, t1 = start + (x + 1) / w * DAY;
      if (t0 > now) { break; }
      let best = 0;
      for (let t = t0; t < t1 && best < 3; t += step) { best = Math.max(best, RANK[letterAt(t)] || 0); }
      if (!best) { continue; }
      const hh = best === 1 ? barH * 0.3 : best === 2 ? barH * 0.65 : barH;
      sctx.fillStyle = best === 1 ? 'rgba(' + lift + ', .16)' : tone;
      sctx.globalAlpha = strength[best];
      sctx.fillRect(x, head + barH - hh, 1, hh);
    }
    sctx.globalAlpha = 1;
    sctx.font = '500 11px Manrope, system-ui, sans-serif';
    sctx.textBaseline = 'top';
    const d = new Date(start);
    d.setMinutes(0, 0, 0);
    for (; d.getTime() <= end; d.setHours(d.getHours() + 1)) {
      const t = d.getTime();
      if (d.getHours() % 6 || t < start) { continue; }
      const x = Math.round((t - start) / DAY * w);
      sctx.fillStyle = 'rgba(' + lift + ', .22)';
      sctx.fillRect(x, 0, 1, h);
      // A label that would run off the right-hand end is left out; the line alone still marks the hour.
      const label = pad(d.getHours()) + ':00';
      if (x + 4 + sctx.measureText(label).width > w) { continue; }
      sctx.fillStyle = soft;
      sctx.fillText(label, x + 4, 2);
    }
    if (looking && wanted != null && wanted >= start && wanted <= end) {
      const x = Math.round((wanted - start) / DAY * w);
      sctx.fillStyle = ink;
      sctx.fillRect(x - 1, 0, 2, h);
    }
    sctx.restore();
  };
  const paintDays = () => {
    const days = outline ? Math.ceil((Date.now() - outline.from) / DAY) : 1;
    dayBtns[0].disabled = dayBack + 1 >= days;
    dayBtns[1].disabled = dayBack === 0;
  };
  const load = () => {
    fetch(api, { credentials: 'same-origin' })
      .then((r) => (r.ok ? r.json() : null)).catch(() => null)
      .then((o) => {
        if (closed) { return; }
        if (o && typeof o.minutes === 'string') { outline = o; }
        paintDays();
        draw();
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
  const frames = (at, seconds) => fetch(api + '/frames?at=' + Math.round(at) + '&seconds=' + seconds, { credentials: 'same-origin' })
    .then((r) => (r.ok ? r.json() : [])).catch(() => []);
  const fetchFrame = () => {
    if (inflight) { again = true; return; }
    inflight = true;
    const t = wanted;
    frames(t, 0).then((fs) => {
      inflight = false;
      if (closed) { return; }
      if (again) { again = false; fetchFrame(); return; }
      if (!looking || playing || wanted !== t) { return; }
      const f = fs[0] || { at: t, reading: null, seen: null };
      wanted = f.at;
      show(f, 0);
      draw();
    });
  };
  const seek = (t) => {
    pause();
    looking = true;
    wanted = Math.min(t, Date.now() - 1000);
    jumped();
    paintTime();
    draw();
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
      if (closed || !playing) { return; }
      if (!fs.length) { more = false; return; }
      buffer.push(...fs);
      // Fewer than asked for: the recording ran into now.
      if (fs.length < 1 + CHUNK_S * 1000 / FRAME_MS) { more = false; }
    });
  };
  const step = () => {
    const due = from + (performance.now() - began) * speed;
    if (due >= Date.now() - 1000) { goLive(); return; }
    while (buffer.length && buffer[0].at <= due) {
      const f = buffer.shift();
      wanted = f.at;
      show(f, FRAME_MS);
    }
    const lastAt = buffer.length ? buffer[buffer.length - 1].at : Math.max(wanted || 0, due);
    // Ten seconds' warning at any speed, so a fast playback never runs out of fetched frames.
    if (!fetching && more && lastAt - due < 10000 * speed) { fetchChunk(lastAt + FRAME_MS); }
    if (!buffer.length && !fetching && !more) { goLive(); return; }
    paintTime();
    draw();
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
    jumped();
    live();
    paintTime();
    load();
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
    if (looking && wanted != null) { seek(wanted - d * DAY); } else { draw(); }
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

  // The sheet slides and the phone turns: the strip follows its own size.
  const sized = new ResizeObserver(draw);
  sized.observe(strip);
  const refresh = setInterval(() => { if (!looking && !document.hidden) { load(); } }, 60000);
  const onVisible = () => { if (document.hidden) { pause(); } else if (!looking) { load(); } };
  document.addEventListener('visibilitychange', onVisible);
  paintTime();
  load();

  return {
    get looking() { return looking; },
    /** The moment shown, or null while live. */
    get at() { return looking ? wanted : null; },
    close() {
      closed = true;
      pause();
      clearInterval(refresh);
      sized.disconnect();
      document.removeEventListener('visibilitychange', onVisible);
    }
  };
}

// The controls' own markup, for whoever draws the picture above the strip.
export const CLOCK =
  '<div class="sv-clock">' +
    '<button type="button" class="sv-live" aria-pressed="true" title="Back to what it sees now">Live</button>' +
    '<span class="sv-when"></span>' +
  '</div>';
export const REPLAY =
  '<div class="sv-replay">' +
    '<button type="button" class="sv-play" aria-label="Play" hidden>' +
      '<svg class="i-play" viewBox="0 0 24 24" aria-hidden="true"><path d="M8 5v14l11-7z"/></svg>' +
      '<svg class="i-pause" viewBox="0 0 24 24" aria-hidden="true" hidden><path d="M6 5h4v14H6zM14 5h4v14h-4z"/></svg>' +
    '</button>' +
    '<button type="button" class="sv-speed" aria-label="Playback speed: normal" hidden>1\u00d7</button>' +
  '</div>';
export const STRIP =
  '<div class="sv-striprow">' +
    '<button type="button" class="sv-day" data-day="1" aria-label="The day before">\u2039</button>' +
    '<canvas class="sv-strip" aria-label="The last 24 hours; drag along it to look back"></canvas>' +
    '<button type="button" class="sv-day" data-day="-1" aria-label="The day after" disabled>\u203a</button>' +
  '</div>';
