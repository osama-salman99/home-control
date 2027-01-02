// iOS only applies :active when the page listens for touches.
document.addEventListener('touchstart', function () {}, { passive: true });

(function () {
  'use strict';

  var house = null;
  // What the person signed in may do here, from the login service (/osmosis/me): null until it has said. A guest
  // gets the same page and switches the lights; only someone who may see the whole house gets the sensor, the speaker,
  // the energy, the settings and the phone's notifications. A guest sees those in place, greyed out and empty (html.guest).
  var access = null;
  var scenes = [];
  var csrf = null;
  var built = '';
  var cards = [];
  var sheet = null;
  var es = null;
  var hiddenAt = 0;
  // The lights' estimated use, fetched now and then; it changes slowly, so it is not on the live stream.
  var energy = null;
  var energyCard = null;
  var energySoon = null;
  var energyAskedAt = 0, streamFresh = false;
  // The air over the last hour, day or week, drawn from the sensor's recordings while its sheet is open.
  // The most light the sensor held for a whole minute this week (lux), or null while unknown.
  var brightest = null;
  // The lamps' plan, picked on the Light sheet: by day the share of the brightest the living room is kept at; in the
  // evening and at night a share of full; the evening starts at sunset or at eveningFrom if later (0: at sunset), the
  // night at bedtime (minutes after midnight). part is the part of the day it is now.
  var plan = { day: 75, evening: 50, night: 5, eveningFrom: 1020, bedtime: 0, part: 'DAY' };
  var AIM_CHOICES = [25, 50, 60, 70, 75, 80, 90, 100];
  var EVENING_CHOICES = [20, 30, 40, 50, 60, 70, 80, 100];
  var NIGHT_CHOICES = [1, 2, 3, 5, 8, 10, 15, 20];
  var EVENING_FROM_CHOICES = [0, 960, 1020, 1080, 1140, 1200];
  var BEDTIME_CHOICES = [1260, 1320, 1380, 0, 60, 120];
  var TARGET = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="8"/><circle cx="12" cy="12" r="3.5"/></svg>';
  var airRange = '1d';
  // The whole home's air and light, worked out from every sensor: the stuffiest room's CO₂ and which room, and the rooms'
  // average light.
  var homeAir = { co2: null, sensor: null, room: null, light: null };
  var airSeries = null;
  // The range the drawn lines are for: the old ones stay up, faded, while a newly picked range loads.
  var airSeriesRange = null;
  var airTimer = null;
  // The speaker, once the Pi has reported one; what the page has just asked of it, until it answers.
  var speaker = null;
  var speakerCard = null;
  var speakerSwitch = null;
  var SPEAKER_TINT = '#6b96d6';
  // The washer and the dryer, as the Pi last reported them; a tile each once one has spoken.
  var laundry = null;
  var laundryCards = {};
  var LAUNDRY = {
    washer: { name: 'Washer', tint: '#6fd3e6', phases: ['weighing', 'wash', 'rinse', 'spin'] },
    dryer: { name: 'Dryer', tint: '#f2b36b', phases: ['dry', 'cool'] }
  };
  // The radar sensor's summary, once it has said anything: who is there, and the air. Its 3D view loads on open.
  var sensor = null;
  var sensorCard = null;
  var planEl = null;
  // The Whole home card of the list of cards (the page when the floor plan could not be fetched).
  var homeCard = null;
  // The area of the floor plan each person the sensors see is in ("LIVING_ROOM", "BEDROOM", ...), one entry a person:
  // every sensor's sightings, joined on the server so someone two sensors hold counts once.
  var where = [];
  // Every sensor in a few words: its room, whether it answers and sees someone, and since when it has been quiet.
  var sensorsNow = [];
  // The flat's floor plan (/flat.js), shared with the 3D view; the card's map is drawn once it has loaded.
  var flat = null;
  // The lights rule: which rooms are on Auto and what it takes each room to be; and what the page has just asked of it,
  // by switch, until the stream confirms.
  var reflex = null;
  var switchAsked = {};
  var CONFIRM_MS = 6000;
  // The rooms an older server can put on Auto, and the name of each one's switch in its state; a newer one lists them.
  var AUTO_KEYS = { 'Living room': 'follow', 'Kitchen': 'kitchen' };
  var saying = null;
  var noted = null;
  // Where the sensors hang (/api/sensor/placement) and every time its readings were corrected.
  var placement = null;
  var placeAll = false;
  // The lights' history (every change and what made it, the last day), fetched while a room's sheet is open.
  var lightLog = null;
  var logSoon = null;
  // A screen big enough to hold the page at its own height (app.css, "A big screen") shows the whole home's history in
  // the room left over, kept fresh like an open sheet's: under the rooms when they are two to a row, else under the tiles.
  var ROOMY = matchMedia('(min-width: 720px) and (min-height: 760px)');
  var WIDE = matchMedia('(min-width: 1180px)');
  var feedEl = null, sideEl = null, roomsEl = null;
  // Beside the plan (the two screens side by side, from 720px wide) the history has a card of its own whatever
  // the height: the page scrolls there.
  function feedShown() { return !!feedEl && (pagerEl ? !NARROW.matches : ROOMY.matches); }
  function placeFeed() {
    if (!feedEl) { return; }
    if (pagerEl) { if (feedEl.parentNode !== pagerEl) { pagerEl.appendChild(feedEl); } return; }
    var into = WIDE.matches || !sideEl ? roomsEl : sideEl;
    if (feedEl.parentNode !== into) { into.appendChild(feedEl); }
  }
  var onRoomy = function () { placeFeed(); if (feedShown()) { if (lightLog) { paintFeed(); } loadLog(); } };
  [ROOMY, WIDE].forEach(function (q) {
    if (q.addEventListener) { q.addEventListener('change', onRoomy); } else if (q.addListener) { q.addListener(onRoomy); }
  });

  // ── The two screens ──
  // The page is two screens, for the owner and a guest alike: the flat's plan standing upright with a round icon
  // in each room, then the house's things (the speaker, the washer and the dryer, the readings, the whole home).
  // Under 720px wide (a phone) they are swiped sideways, with two dots at the bottom. From 720px (a tablet, a
  // computer) both stand side by side, the plan on the left, with the whole home's history under the things,
  // so every size of screen gets the same page. Laid out by
  // width, never by which way the screen is held; the page is rebuilt when the width crosses.
  // A phone held sideways (app.css, "A phone on its side") shows both at once too, however narrow it is.
  var NARROW = matchMedia('(max-width: 559.98px), (max-width: 719.98px) and (min-height: 480.02px), (max-width: 719.98px) and (orientation: portrait)');
  // The plan is drawn from the floor plan's file; without it (it could not be fetched) the phone falls back to the list.
  var flatFailed = false;
  var pagerEl = null;
  // Which screen is showing (0 the plan, 1 the things), kept for this visit like the scroll: when iOS drops the app in
  // the background and loads it again, it opens on the screen it was on.
  var SCREEN_KEY = 'page-screen', screenAt = 0;
  try { screenAt = sessionStorage.getItem(SCREEN_KEY) === '1' ? 1 : 0; } catch (e) {}
  function paged() { return !!access && !flatFailed; }
  // Swiped sideways (a phone), not side by side.
  function swiped() { return NARROW.matches; }
  // The page's styles for the two screens hang on this class; index.html sets it before the first frame, so the
  // placeholders already stand as two screens.
  function setPaged(on) { document.documentElement.classList.toggle('paged', !!on); }

  // The dots follow the finger: the lit one moves with the pager on every scroll, not only once it has landed,
  // as tabs should. The screen more than half in view is the one that is remembered.
  var restSoon = 0;
  function onPagerScroll() {
    var w = pagerEl && swiped() && pagerEl.clientWidth;
    if (!w) { return; }
    var p = Math.max(0, Math.min(1, pagerEl.scrollLeft / w));
    $('dots').style.setProperty('--p', p.toFixed(3));
    markScreen(p >= 0.5 ? 1 : 0);
    // Where the browser does not say when a scroll has ended, it has once no scroll came for a moment.
    if (!('onscrollend' in window)) { clearTimeout(restSoon); restSoon = setTimeout(restPager, 220); }
  }
  function markScreen(at, force) {
    if (at === screenAt && !force) { return; }
    screenAt = at;
    try { sessionStorage.setItem(SCREEN_KEY, String(at)); } catch (e) {}
    Array.prototype.forEach.call($('dots').querySelectorAll('[data-screen]'), function (b) {
      b.setAttribute('aria-selected', String(+b.getAttribute('data-screen') === at));
    });
  }
  // The screen out of view takes no taps and no keyboard or screen-reader focus. Set only once the pager has come to
  // rest, never under a moving finger: the screen being dragged away must stay what the finger holds.
  function restPager() {
    if (!pagerEl) { return; }
    // Side by side, both screens are in view and both take taps.
    Array.prototype.forEach.call(pagerEl.children, function (s, i) { s.inert = swiped() && i !== screenAt; });
  }
  // Puts the pager on the remembered screen at once, with no slide: after a rebuild, a reload, or a turn of the phone.
  function placePager() {
    var p = pagerEl || $('rooms').querySelector('.pager');
    if (!p) { return; }
    if (!swiped()) { p.scrollLeft = 0; restPager(); return; }
    p.scrollLeft = screenAt * p.clientWidth;
    $('dots').style.setProperty('--p', String(screenAt));
    markScreen(screenAt, true);
    restPager();
  }
  // A tap on a dot, or on the laundry square on the plan: the pager slides there by itself (its own snap scroll). With
  // reduced motion nothing slides: the screens cross over with a short fade.
  function goTo(at) {
    var p = pagerEl;
    if (!p) { return; }
    var calm = matchMedia('(prefers-reduced-motion: reduce)').matches;
    // Side by side there is nothing to slide to: the page brings that screen into view if it is scrolled away, and the
    // card the tap was about (the washer and the dryer) lights up for a moment.
    if (!swiped()) {
      var to = at === 1 && washCard ? washCard : p.children[at];
      if (to) {
        to.scrollIntoView({ block: 'nearest', behavior: calm ? 'auto' : 'smooth' });
        to.classList.remove('nod');
        void to.offsetWidth;
        to.classList.add('nod');
        setTimeout(function () { to.classList.remove('nod'); }, 900);
      }
      return;
    }
    var left = at * p.clientWidth;
    if (!calm) { p.scrollTo({ left: left, behavior: 'smooth' }); return; }
    p.classList.add('hop');
    setTimeout(function () { p.scrollLeft = left; p.classList.remove('hop'); onPagerScroll(); restPager(); }, 140);
  }
  var onNarrow = function () {
    // Before the login service has said who this is, only the placeholders follow the width.
    if (!access) { setPaged(remembersWhole()); placePager(); return; }
    built = '';
    render();
  };
  if (NARROW.addEventListener) { NARROW.addEventListener('change', onNarrow); } else if (NARROW.addListener) { NARROW.addListener(onNarrow); }
  window.addEventListener('resize', function () { if (pagerEl) { placePager(); } });
  var NOTED_MS = 4000;
  // Switching on wakes the speaker over the air and waits for it to join the phone, which takes a few seconds.
  var SWITCH_MS = 25000;
  // What the page has just asked for, shown at once and kept for a moment after the finger lifts, so a
  // slider doesn't jump back while the bulbs are still catching up. Then the bulbs' own report wins.
  var asked = [];
  // The scene just tapped in each room, shown as picked until the bulbs say which one they are showing.
  var picked = {};
  // In a room that follows the sensors only they switch the lights: a scene, a colour, a warmth or a level picked there
  // changes the lit bulbs, and a dark bulb keeps it for when it comes on. What was just picked for each dark bulb, shown
  // at once until the app says what it keeps (house.held).
  var keptAsked = {};
  var HOLD_MS = 1500;
  var SEND_EVERY_MS = 150;

  // The few scenes each room shows up front; every scene is one tap further, in the room's panel.
  var FAVOURITES = ['relax', 'concentrate', 'blossom', 'tropical'];
  var COLOURS = ['#ff3b30', '#ff6a2b', '#ff9f1a', '#ffd23f', '#b6f24a', '#3ee07a',
    '#2ee8c9', '#3fb6ff', '#3d5bff', '#8a4dff', '#d24dff', '#ff4fa8'];
  // What a swatch asks the bulbs for: its hue at full strength. The swatch itself is drawn a little softer, as a
  // screen shows it best; a bulb given that softer colour mixes in white, and its red comes out pink.
  function pure(hex) {
    var c = rgb(hex), lo = Math.min(c[0], c[1], c[2]), hi = Math.max(c[0], c[1], c[2]) - lo || 1;
    return '#' + c.map(function (v) { return ('0' + Math.round((v - lo) / hi * 255).toString(16)).slice(-2); }).join('');
  }

  var POWER = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 3v8"/><path d="M6.3 7.2a8 8 0 1 0 11.4 0"/></svg>';
  var SUN = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2 12h2M20 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4"/></svg>';
  var MOON = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 14.5A8.5 8.5 0 1 1 9.5 4a6.8 6.8 0 0 0 10.5 10.5z"/></svg>';
  var SUNSET = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M7 16a5 5 0 0 1 10 0M2 16h20M5 20h14M12 4v3M4.9 8.9l1.4 1.4M19.1 8.9l-1.4 1.4"/></svg>';
  var WORK = '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="7" width="18" height="13" rx="2"/><path d="M9 7V5a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2M3 13h18"/></svg>';
  var CHEVRON = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M9 6l6 6-6 6"/></svg>';
  var GRID = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="6" cy="6" r="2"/><circle cx="12" cy="6" r="2"/><circle cx="18" cy="6" r="2"/><circle cx="6" cy="12" r="2"/><circle cx="12" cy="12" r="2"/><circle cx="18" cy="12" r="2"/><circle cx="6" cy="18" r="2"/><circle cx="12" cy="18" r="2"/><circle cx="18" cy="18" r="2"/></svg>';
  var CLOSE = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M18 6L6 18"/></svg>';
  var PERSON = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="7.5" r="3.6"/><path d="M4.6 20.4c0-4.2 3.3-7 7.4-7s7.4 2.8 7.4 7z"/></svg>';
  // What made a change to the lights: the sensor (a person), the page (a phone), the daylight rule (the sun), a switch or
  // remote at home, a bulb's power cut or back at the wall.
  var PHONE = '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="7" y="2.5" width="10" height="19" rx="2.5"/><path d="M11 18.2h2"/></svg>';
  var SWITCH = '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="5.5" y="3" width="13" height="18" rx="3"/><rect x="9.5" y="7" width="5" height="10" rx="1.6"/><path d="M12 7.5v4"/></svg>';
  var PLUG = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M9 2.5v4.5M15 2.5v4.5M6 7h12v3.5a6 6 0 0 1-12 0zM12 16.5v5"/></svg>';
  var CLOCK = '<svg viewBox="0 0 12 12" aria-hidden="true"><circle cx="6" cy="6" r="4.5"/><path d="M6 3.5V6l1.8 1.2"/></svg>';
  var CHECK = '<svg viewBox="0 0 12 12" aria-hidden="true"><path d="M2.5 6.4l2.3 2.3 4.7-5"/></svg>';
  // The four answers to "Where are you?", each the thing one is near in that room; the last is out of the door.
  var SOFA = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 11V8a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2v3"/><path d="M3 13a2 2 0 0 1 4 0v1h10v-1a2 2 0 0 1 4 0v4a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1z"/><path d="M6 18v2M18 18v2"/></svg>';
  var POT = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 10h16v5a5 5 0 0 1-5 5H9a5 5 0 0 1-5-5z"/><path d="M2 10h2M20 10h2M9.5 6.5c0-1.2 1-1.6 1-2.8M13.5 6.5c0-1.2 1-1.6 1-2.8"/></svg>';
  var BED = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 19V6M3 15h18v4M21 15v-2.5a3 3 0 0 0-3-3h-7V15"/><circle cx="7" cy="12" r="1.9"/></svg>';
  var OUT = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M13 4H6.5a1.5 1.5 0 0 0-1.5 1.5v13A1.5 1.5 0 0 0 6.5 20H13"/><path d="M15.5 8l4 4-4 4M19.5 12H10"/></svg>';
  // Fresh air: three breezes. And a drop for the gauges' warning.
  var BOLT = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M13 2 4 14h7l-1 8 9-12h-7z"/></svg>';
  var SPEAKER = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 9.5h3.5L12 5.5v13l-4.5-4H4z"/><path d="M15.5 9a4.2 4.2 0 0 1 0 6M18.2 6.5a8 8 0 0 1 0 11"/></svg>';
  // The washer: its door with water in it; the dryer: its door with warm air.
  var WASHER = '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="4" y="3" width="16" height="18" rx="2.5"/><path d="M4 7.5h16"/><circle cx="12" cy="14.2" r="4.2"/><path d="M8.6 14.6q1.7-1.3 3.4 0t3.4 0"/></svg>';
  var DRYER = '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="4" y="3" width="16" height="18" rx="2.5"/><path d="M4 7.5h16"/><circle cx="12" cy="14.2" r="4.2"/><path d="M10 12.4q1 .9 0 1.8t0 1.8M13.4 12.4q1 .9 0 1.8t0 1.8"/></svg>';
  // The sensor: a point sending waves out both ways, which says "radar" better than a box would.
  var RADAR = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="1.6" fill="currentColor" stroke="none"/>' +
    '<path d="M8.2 8.2a5.4 5.4 0 0 0 0 7.6M15.8 8.2a5.4 5.4 0 0 1 0 7.6M5.3 5.3a9.5 9.5 0 0 0 0 13.4M18.7 5.3a9.5 9.5 0 0 1 0 13.4"/></svg>';
  var AIR = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 8h10a3 3 0 1 0-3-3M3 12h15a3 3 0 1 1-3 3M3 16h7"/></svg>';
  // The app's own mark, a house with a power sign, for the phone's whole-home power button (the same mark as All off).
  var HOUSE = '<svg class="mark" viewBox="6 8 88 84" aria-hidden="true"><mask id="homemark" maskUnits="userSpaceOnUse" x="0" y="0" width="100" height="100">' +
    '<rect width="100" height="100" fill="#fff"/><path d="M41.5 56.5A13 13 0 1 0 58.5 56.5" fill="none" stroke="#000" stroke-width="8" stroke-linecap="round"/>' +
    '<path d="M50 50V65" fill="none" stroke="#000" stroke-width="8" stroke-linecap="round"/></mask>' +
    '<path mask="url(#homemark)" d="M50 12L90 46H81V82Q81 88 75 88H25Q19 88 19 82V46H10Z" fill="currentColor" stroke="currentColor" stroke-width="5" stroke-linejoin="round"/></svg>';
  // The segments of a room's sheet: a picture, a drop of colour, a bulb, a hand off the switch (it goes by itself), a clock.
  var SCENE = '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="4.5" width="18" height="15" rx="3.5"/><path d="M3.5 16.5l4.8-4.6 4 3.8 3-2.6 5.2 4.4"/><circle cx="15.6" cy="9.2" r="1.5"/></svg>';
  var BULB = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M8.8 16.2c-.3-1.5-2.8-2.9-2.8-6.3a6 6 0 0 1 12 0c0 3.4-2.5 4.8-2.8 6.3z"/><path d="M9.6 19.2h4.8M10.8 21.6h2.4"/></svg>';
  var WAND = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="9" cy="7.2" r="3.2"/><path d="M3 20c0-3.8 2.7-6.3 6-6.3s6 2.5 6 6.3"/><path d="M16.2 4.8a5 5 0 0 1 0 5.6M18.9 2.9a8.6 8.6 0 0 1 0 9.4"/></svg>';
  var PAST = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4.2 8.8A8.5 8.5 0 1 1 3.5 12"/><path d="M3.6 4.6v4.6h4.6M12 7.5V12l3.2 2"/></svg>';
  // Each room's round icon on the phone's plan: the thing one is near in that room.
  var ROOM_ICONS = { LIVING_ROOM: SOFA, BEDROOM: BED, KITCHEN: POT };

  var $ = function (id) { return document.getElementById(id); };

  function esc(s) {
    return String(s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }

  var problemNow = null;     // the problem on screen, in its own words
  function problem(text) {
    // While a sheet is open it covers the page's bar, so it is said inside the sheet. What lasts longer than one change
    // (signed out, no connection) goes to the bar as well, with its way out beside it.
    if (text && sheetNote(text) && [SIGNED_OUT, UNREACHABLE, NO_CONNECTION, NO_ACCESS].indexOf(text) < 0) { return; }
    problemNow = text || null;
    if (text === SIGNED_OUT) { forgetKept(); }
    var p = $('problem');
    p.hidden = !text;
    p.textContent = text || '';
    // A home-screen app has no reload button: the way back to the sign-in page is right here.
    p.classList.toggle('act', text === SIGNED_OUT);
    if (text === SIGNED_OUT) {
      var again = document.createElement('button');
      again.type = 'button';
      again.className = 'btn signin';
      again.textContent = 'Sign in';
      again.addEventListener('click', function () { location.reload(); });
      p.appendChild(again);
    }
    if (text === UNREACHABLE || text === NO_CONNECTION) {
      p.classList.add('act');
      p.appendChild(localControls());
      watchBack();
    }
  }

  // The way to the lights that needs neither the internet nor this server: the Pi's own Wi-Fi (offline.html says how).
  function localControls() {
    var a = document.createElement('a');
    a.className = 'btn local';
    a.href = '/offline.html';
    a.textContent = 'Local controls';
    return a;
  }

  // ── Colours: the white a bulb gives off at a colour temperature, and mixing several bulbs ──

  function miredHex(mired) {
    var t = 1000000 / Math.max(100, mired) / 100;
    var r = t <= 66 ? 255 : 329.698727446 * Math.pow(t - 60, -0.1332047592);
    var g = t <= 66 ? 99.4708025861 * Math.log(t) - 161.1195681661 : 288.1221695283 * Math.pow(t - 60, -0.0755148492);
    var b = t >= 66 ? 255 : t <= 19 ? 0 : 138.5177312231 * Math.log(t - 10) - 305.0447927307;
    return full([r, g, b].map(function (v) { return Math.max(0, Math.min(255, v)); }));
  }

  // The colour a light casts on a pale wall: its own hue made deep enough to show on the light theme, where a warm
  // white bulb's true colour is nearly the page's own. White and near-white turn the amber of a lamp's glow.
  function glowHex(hex) {
    var c = rgb(hex).map(function (v) { return v / 255; });
    var hi = Math.max(c[0], c[1], c[2]), lo = Math.min(c[0], c[1], c[2]), d = hi - lo;
    var h = d < 0.12 ? 36 : hi === c[0] ? 60 * (((c[1] - c[2]) / d) % 6) : hi === c[1] ? 60 * ((c[2] - c[0]) / d + 2) : 60 * ((c[0] - c[1]) / d + 4);
    return 'hsl(' + Math.round((h + 360) % 360) + ' 92% 55%)';
  }

  function rgb(hex) {
    var v = parseInt(hex.slice(1), 16);
    return [(v >> 16) & 255, (v >> 8) & 255, v & 255];
  }

  function full(c) {
    var top = Math.max(c[0], c[1], c[2]) || 1;
    return '#' + c.map(function (v) { return ('0' + Math.round(v / top * 255).toString(16)).slice(-2); }).join('');
  }

  // Up to five of the colours a room is giving off, for its background and its brightness bar.
  function shades(lights) {
    var seen = [];
    lights.forEach(function (l) {
      if (!l.on || !l.shade) { return; }
      var c = rgb(l.shade);
      var near = seen.some(function (s) {
        var d = rgb(s);
        return Math.abs(d[0] - c[0]) + Math.abs(d[1] - c[1]) + Math.abs(d[2] - c[2]) < 40;
      });
      if (!near) { seen.push(l.shade); }
    });
    return seen.slice(0, 5);
  }

  // The colour a bulb gives off, in words: a white by how warm it is, a colour by its hue.
  var HUES = [[12, 'Red'], [38, 'Orange'], [52, 'Amber'], [68, 'Yellow'], [100, 'Lime'], [155, 'Green'], [190, 'Turquoise'],
    [215, 'Sky blue'], [250, 'Blue'], [280, 'Violet'], [315, 'Purple'], [345, 'Pink'], [361, 'Red']];
  function whiteName(mired) {
    var k = 1000000 / Math.max(100, mired || 370);
    return k < 2500 ? 'Candlelight' : k < 3300 ? 'Warm white' : k < 4600 ? 'Neutral white' : 'Daylight';
  }
  function colourName(l) {
    if (l.mode !== 'xy' || !l.shade) { return whiteName(l.warmth); }
    var c = rgb(l.shade).map(function (v) { return v / 255; });
    var hi = Math.max(c[0], c[1], c[2]), lo = Math.min(c[0], c[1], c[2]), d = hi - lo;
    if (d / (hi || 1) < 0.22) { return 'White'; }
    var h = hi === c[0] ? ((c[1] - c[2]) / d + 6) % 6 : hi === c[1] ? (c[2] - c[0]) / d + 2 : (c[0] - c[1]) / d + 4;
    h *= 60;
    return HUES.filter(function (x) { return h < x[0]; })[0][1];
  }
  function bulbShade(l) { return l.shade || miredHex(l.warmth || 370); }

  // What a lit room is showing, as one chip: a dot per lit bulb in the colour it is giving off, then the scene's name,
  // or else the colour's own ("Warm white", "Pink"). Off, it is the plain state chip.
  function colourChip(s, sceneName) {
    var lit = s.lights.filter(function (l) { return l.on && l.online !== false; });
    var names = [];
    lit.forEach(function (l) { var n = colourName(l); if (names.indexOf(n) < 0) { names.push(n); } });
    var text = sceneName || (names.length === 1 ? names[0] : names.length === 2 ? names[0] + ' and ' + names[1].toLowerCase() : 'Mixed colours');
    var dots = lit.slice(0, 4).map(function (l) { return '<i style="--d:' + bulbShade(l) + '"></i>'; }).join('');
    return '<span class="tag hue"><span class="dots" aria-hidden="true">' + dots + '</span>' + esc(text) + '</span>';
  }

  // A dark room that keeps a look for when it comes on says which, beside "Off": the same chip, ending in "next".
  function keptChip(t) {
    var ls = t.members.map(lightNamed).filter(Boolean).map(effective).filter(function (l) { return l.kept && !l.on && l.online !== false; });
    if (!ls.length) { return ''; }
    // Only a level kept (the dimmer): it comes on in the light for the time of day, at that level.
    if (ls.every(function (l) { return l.kept.warmth == null && l.kept.colour == null && !l.kept.scene; })) {
      var levels = ls.map(function (l) { return l.kept.brightness; }).filter(function (b) { return b != null; });
      return levels.length && levels.every(function (b) { return b === levels[0]; }) ? tag(pct(levels[0]) + ' next') : '';
    }
    var id = keptScene(t), names = [];
    ls.forEach(function (l) { var n = colourName(l); if (names.indexOf(n) < 0) { names.push(n); } });
    var text = id && scene(id) ? scene(id).name : names.length === 1 ? names[0] : names.length === 2 ? names[0] + ' and ' + names[1].toLowerCase() : 'Mixed colours';
    var dots = ls.slice(0, 4).map(function (l) { return '<i style="--d:' + bulbShade(l) + '"></i>'; }).join('');
    return '<span class="tag hue" title="What it comes on in"><span class="dots" aria-hidden="true">' + dots + '</span>' + esc(text) + ' next</span>';
  }

  // ── Scenes ──

  function scene(id) { return scenes.filter(function (s) { return s.id === id; })[0]; }

  // Colours as soft pools of light, the way a scene's tile and a lit room's background look.
  function pools(cs, strength, base) {
    if (cs.every(function (c) { return c === cs[0]; })) {
      return 'radial-gradient(95% 95% at 50% 35%, color-mix(in srgb, ' + cs[0] + ' ' + strength + '%, transparent), transparent 85%)' + (base ? ', ' + base : '');
    }
    var at = ['22% 24%', '80% 22%', '28% 82%', '82% 78%', '52% 50%'];
    return cs.slice(0, 5).map(function (c, i) {
      return 'radial-gradient(60% 60% at ' + at[i % at.length] + ', color-mix(in srgb, ' + c + ' ' + strength + '%, transparent), transparent 72%)';
    }).join(', ') + (base ? ', ' + base : '');
  }

  // Two colours share the space evenly, the first at the start and the second at the end, softly met in the middle.
  function halves(a, b, strength, flow) {
    return 'linear-gradient(' + (flow || 'to bottom') + ', ' + [[a, 15], [b, 85]].map(function (p) {
      return 'color-mix(in srgb, ' + p[0] + ' ' + strength + '%, transparent) ' + p[1] + '%';
    }).join(', ') + ')';
  }

  // A lit button's colours over its first one: pools of two would leave the second as a patch in one corner.
  function mixed(cs) {
    return cs.length < 2 ? 'none' : cs.length === 2 ? halves(cs[0], cs[1], 100) : pools(cs.slice(1).concat(cs[0]), 100);
  }

  // A single colour fills all five places evenly rather than sitting in one corner.
  // The same spread as the server's: a room with as many bulbs as colours runs through them; a smaller one
  // takes them evenly from end to end, so it shows the whole palette.
  function colourFor(cs, i, count) {
    var n = cs.length;
    if (count >= n) { return cs[i % n]; }
    return cs[count === 1 ? Math.floor(n / 2) : Math.round(i * (n - 1) / (count - 1))];
  }

  function spread(cs) {
    return cs.length > 1 ? cs.concat(cs).slice(0, 5) : [cs[0], cs[0], cs[0], cs[0], cs[0]];
  }

  // A scene's look as a tile, dimmer for a dimmer scene.
  function sceneLook(s) {
    var cs = s.colours.length ? s.colours : [miredHex(s.warmth)];
    return pools(spread(cs), Math.round(45 + 55 * Math.sqrt(s.brightness / 254)), '#201412');
  }

  // On a card the tile is the picture alone; the panel has every scene, named, under its mood.
  function tileHtml(s) {
    return '<button class="tile" type="button" data-scene="' + esc(s.id) + '" aria-label="' + esc(s.name) + '">' +
      '<span class="tile-art" style="background:' + sceneLook(s) + '"></span></button>';
  }

  // ── Scenes by mood: what the light is for comes first, its scenes one tap further ──

  var MOODS = [
    ['focus', 'Focus', '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="4"/></svg>'],
    ['cozy', 'Cozy', '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 3c1 3 5 5 5 10a5 5 0 0 1-10 0c0-2 1-3 2-4 0 2 1 3 2 3 0-3-1-5 1-9z"/></svg>'],
    ['night', 'Night', '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 14.5A8 8 0 1 1 9.5 4a6.5 6.5 0 0 0 10.5 10.5z"/></svg>'],
    ['lively', 'Lively', '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M11 4l1.8 5.2L18 11l-5.2 1.8L11 18l-1.8-5.2L4 11l5.2-1.8z"/><path d="M19 16v4M17 18h4"/></svg>'],
    ['fresh', 'Fresh', '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 19C5 11 10 5 20 5c0 10-6 15-14 15"/><path d="M5 19c3-5 7-8 11-10"/></svg>']
  ];
  var MOOD_DOWN = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 9l6 6 6-6"/></svg>';

  // The app says each scene's mood. A list kept from before it did, or a mood this page has never heard of, falls back
  // on what the scene looks like, so no scene is ever left out.
  function moodOf(s) {
    if (MOODS.some(function (m) { return m[0] === s.mood; })) { return s.mood; }
    return s.kind !== 'white' ? 'lively' : s.brightness < 60 ? 'night' : s.brightness < 200 ? 'cozy' : 'focus';
  }

  // A mood's bar: the light of its scenes side by side, each as bright as its scene.
  function moodArt(list) {
    var stops = [];
    list.forEach(function (s) {
      var cs = s.colours.length ? s.colours : [miredHex(s.warmth)], strength = Math.round(45 + 55 * Math.sqrt(s.brightness / 254));
      (cs.length > 1 ? [cs[0], cs[cs.length - 1]] : cs).forEach(function (c) { stops.push('color-mix(in srgb, ' + c + ' ' + strength + '%, #201412)'); });
    });
    return 'linear-gradient(100deg, ' + stops.join(', ') + ')';
  }

  // How many moods have scenes and how many rows the longest has: the room kept for them (app.css), so the sheet stands
  // at one height whichever mood is open. The page of moods carries it, and so does the sheet's body, which keeps that
  // room on a phone.
  function moodRoom() {
    var rows = MOODS.map(function (m) { return Math.ceil(scenes.filter(function (s) { return moodOf(s) === m[0]; }).length / 2); }).filter(Boolean);
    return '--moods:' + rows.length + ';--rows:' + Math.max.apply(null, rows.concat(0));
  }

  // Every mood as a bar, its scenes two to a row under it. One mood is open at a time.
  function moodsHtml() {
    var html = MOODS.map(function (m) {
      var list = scenes.filter(function (s) { return moodOf(s) === m[0]; }), rows = Math.ceil(list.length / 2);
      if (!list.length) { return ''; }
      return '<section class="mood" data-mood="' + m[0] + '">' +
        '<button class="mood-bar" type="button" aria-expanded="false" aria-controls="mood-' + m[0] + '" style="background:' + moodArt(list) + '">' +
          '<span class="mood-name">' + m[2] + m[1] + '</span><span class="mood-turn">' + MOOD_DOWN + '</span></button>' +
        '<div class="mood-clip" id="mood-' + m[0] + '" inert><div class="mood-tiles" role="group" aria-label="' + m[1] + '" style="--rows:' + rows + '">' +
          list.map(function (s) {
            return '<button class="mtile" type="button" data-scene="' + esc(s.id) + '" aria-pressed="false" style="background:' + sceneLook(s) + '">' +
              '<span class="mtile-name">' + esc(s.name) + '</span></button>';
          }).join('') + '</div></div></section>';
    }).join('');
    return '<div class="moods" style="' + moodRoom() + '">' + html + '</div>';
  }

  var MOOD_TURN = { duration: 300, easing: 'cubic-bezier(.2, .8, .2, 1)' };   // --t-panel and --ease, as the sheet itself moves

  // How far up an element is drawn right now, in the middle of a move too.
  function liftOf(el) {
    var m = getComputedStyle(el).transform;
    return m && m !== 'none' ? new DOMMatrixReadOnly(m).m42 : 0;
  }

  // Opens one mood (or none) and shuts the one that was open. Nothing is ever resized on the way: the page takes its new
  // layout at once and every part then glides from where it was seen to where it now is, by transform and opacity alone,
  // which the phone's graphics chip draws without the page's help. A mood's scenes are uncovered from the top down behind
  // an edge that travels with the bar under them (.mood-clip moves one way, its scenes the other, so they stand still).
  // A turn made during another starts from wherever the first one had got to.
  function turnMood(root, key, still) {
    var moods = [].slice.call(root.querySelectorAll('.mood'));
    var to = key ? moods.filter(function (m) { return m.getAttribute('data-mood') === key; })[0] || null : null;
    var glide = !still && !CALM.matches && typeof root.animate === 'function';
    var was = moods.map(function (m) {
      var clip = m.querySelector('.mood-clip'), seen = m.classList.contains('open') || m.classList.contains('closing');
      return { top: m.getBoundingClientRect().top, lift: seen ? liftOf(clip) : null, fade: seen ? parseFloat(getComputedStyle(clip.firstChild).opacity) : 0 };
    });
    moods.forEach(function (m, i) {
      (m.turning || []).forEach(function (a) { a.onfinish = null; a.cancel(); });
      m.turning = [];
      var open = m === to;
      m.classList.toggle('closing', glide && !open && was[i].lift != null);
      m.classList.toggle('open', open);
      m.querySelector('.mood-bar').setAttribute('aria-expanded', String(open));
      m.querySelector('.mood-clip').inert = !open;
    });
    // Its last scenes may now lie under the sheet's lower edge: the page scrolls just far enough, and back up as far as
    // they allow, as part of the same move.
    var scroller = root.closest('.left-col') || root.closest('.seg-page');
    if (to && scroller) {
      var view = scroller.getBoundingClientRect(), box = to.getBoundingClientRect();
      var low = view.bottom - parseFloat(getComputedStyle(scroller).paddingBottom), high = view.top + 12;
      scroller.scrollTop += Math.min(box.bottom - low, box.top - high);
    }
    if (!glide) {
      // Asked to keep still, the phone gets a short fade and no movement.
      if (!still && to && typeof root.animate === 'function') { to.querySelector('.mood-tiles').animate([{ opacity: 0 }, { opacity: 1 }], { duration: 200, easing: 'ease' }); }
      return;
    }
    var now = moods.map(function (m) { return m.getBoundingClientRect().top; });
    moods.forEach(function (m, i) {
      var open = m === to, closing = m.classList.contains('closing'), dy = was[i].top - now[i];
      if (Math.abs(dy) > .5) { m.turning.push(m.animate([{ transform: 'translateY(' + dy + 'px)' }, { transform: 'translateY(0)' }], MOOD_TURN)); }
      if (!open && !closing) { return; }
      var clip = m.querySelector('.mood-clip'), h = clip.offsetHeight, from = was[i].lift == null ? -h : was[i].lift, goal = open ? 0 : -h;
      var how = { duration: MOOD_TURN.duration, easing: MOOD_TURN.easing, fill: closing ? 'forwards' : 'none' };
      var edge = clip.animate([{ transform: 'translateY(' + from + 'px)' }, { transform: 'translateY(' + goal + 'px)' }], how);
      var held = clip.firstChild.animate([{ transform: 'translateY(' + -from + 'px)', opacity: was[i].fade }, { transform: 'translateY(' + -goal + 'px)', opacity: open ? 1 : 0 }], how);
      m.turning.push(edge, held);
      // Shut: its scenes leave the page only now, and only then are the held last frames let go.
      if (closing) { edge.onfinish = function () { m.classList.remove('closing'); edge.cancel(); held.cancel(); }; }
    });
  }

  // A sheet's moods, once it knows what its lights are showing: the mood of the scene that is on (or kept for when the
  // room comes on) stands open, so that scene is seen. With no scene to show none is open: the page picks no mood for anyone.
  function startMoods(panel) {
    var root = panel.querySelector('.moods');
    if (!root || !root.firstChild) { return; }
    var on = root.querySelector('.mtile.picked');
    turnMood(root, on ? on.closest('.mood').getAttribute('data-mood') : null, true);
    root.addEventListener('click', function (e) {
      var bar = e.target.closest('.mood-bar');
      if (!bar) { return; }
      var m = bar.parentNode;
      turnMood(root, m.classList.contains('open') ? null : m.getAttribute('data-mood'));
    });
  }

  function showing(t) {
    var p = picked[t.name];
    if (p && p.until > Date.now()) { return p.id; }
    if (t.kind === 'all') {
      var ids = house.rooms.map(function (r) { return showing({ kind: 'room', name: r.name, members: r.lights }); });
      return ids.length && ids.every(function (id) { return id && id === ids[0]; }) ? ids[0] : null;
    }
    return (house.showing || {})[t.name] || keptScene(t) || null;
  }

  function lightNamed(n) { return house.lights.filter(function (l) { return l.name === n; })[0]; }

  // The look a dark bulb keeps for when it comes on: what was just picked for it here, else what the app says.
  function keptBy(name) {
    var a = keptAsked[name];
    if (a && a.until > Date.now()) { return a.look; }
    return (house.held || {})[name] || null;
  }

  // The scene a dark room keeps: every bulb of it that answers is dark and keeps its part of the same one.
  function keptScene(t) {
    if (t.kind === 'all') {
      var ids = house.rooms.map(function (r) { return keptScene({ kind: 'room', name: r.name, members: r.lights }); });
      return ids.length && ids.every(function (id) { return id && id === ids[0]; }) ? ids[0] : null;
    }
    var ls = (t.members || []).map(lightNamed).filter(function (l) { return l && l.online !== false; });
    var looks = ls.map(function (l) { return !effective(l).on && keptBy(l.name); });
    return ls.length && looks.every(function (k) { return k && k.scene && k.scene === looks[0].scene; }) ? looks[0].scene : null;
  }

  // Whether a look picked now for this bulb would only be kept: it is dark, and its room follows the sensors.
  function keeps(name) {
    var l = lightNamed(name);
    if (!l || l.online === false || effective(l).on) { return false; }
    var room = house.rooms.filter(function (r) { return r.lights.indexOf(name) >= 0; })[0];
    return !!room && !!following(room.name);
  }

  // The rooms a change goes to: the whole home is every room, each picked in its own right.
  function roomsOf(target) {
    return target.kind === 'all' ? house.rooms.map(function (r) { return r.name; }) : [target.name];
  }

  // ── What each bulb is doing, with what the page has just asked for laid over it ──

  // A bulb's signal as phone-style bars; the word joins them only when the signal is fair or weak, the one time it says
  // something worth reading. The bulb it gets through by, when not straight to the hub, is read out and shown on a long
  // press, as it doesn't fit beside the name.
  var SIGNAL_WORDS = ['', 'Weak', 'Fair', 'Good', 'Strong'];
  function signalHtml(bars, via) {
    var svg = '<svg viewBox="0 0 14 10" aria-hidden="true">' + [3, 5, 7.5, 10].map(function (h, i) {
      return '<rect' + (i < bars ? ' class="lit"' : '') + ' x="' + i * 4 + '" y="' + (10 - h) + '" width="2.4" height="' + h + '" rx=".7"/>';
    }).join('') + '</svg>';
    var said = 'Signal ' + SIGNAL_WORDS[bars].toLowerCase() + (via ? ', through ' + via : ', straight to the hub');
    return '<small class="sig s' + bars + '" role="img" aria-label="' + esc(said) + '" title="' + esc(said) + '">' + svg +
      (bars <= 2 ? SIGNAL_WORDS[bars] : '') + '</small>';
  }

  function shortName(light, room) {
    var rest = room && light.indexOf(room + ' ') === 0 ? light.slice(room.length + 1) : light;
    return /^\d+$/.test(rest) ? 'Light ' + rest : rest;
  }

  function effective(light) {
    var l = Object.assign({}, light);
    var now = Date.now();
    // A dark bulb carries the look it keeps, so the sheet shows what was picked and a switch-on shows it at once.
    var k = !light.on && keptBy(light.name);
    if (k) {
      l.kept = k;
      if (k.brightness != null) { l.brightness = k.brightness; }
      if (k.warmth != null) {
        var kw = Math.max(l.warmthMin, Math.min(l.warmthMax, k.warmth));
        l.warmth = kw; l.shade = miredHex(kw); l.mode = 'color_temp';
      }
      if (k.colour != null && l.canColour) { l.shade = k.colour; l.mode = 'xy'; }
    }
    asked.forEach(function (a) {
      if (a.until < now || a.names.indexOf(l.name) < 0) { return; }
      var c = a.change;
      if (c.on != null) { l.on = c.on; }
      if (c.brightness != null) { l.brightness = c.brightness; l.on = true; }
      if (c.warmth != null) {
        var w = Math.max(l.warmthMin, Math.min(l.warmthMax, c.warmth));
        l.warmth = w; l.shade = miredHex(w); l.mode = 'color_temp';
      }
      if (c.colour != null && l.canColour) { l.shade = c.colour; l.mode = 'xy'; }
    });
    return l;
  }

  // Lights that can be set right now: home is reached and at least one bulb in them still answers. A room cut at the
  // wall, or a home out of reach, has nothing to set, so its sheet does not open.
  function settable(t) {
    if (!house || house.link !== 'CONNECTED') { return false; }
    var s = summary(t.members);
    return !(s.total > 0 && s.silent === s.total);
  }

  function summary(members) {
    var lights = members.map(function (n) { return house.lights.filter(function (l) { return l.name === n; })[0]; })
      .filter(Boolean).map(effective);
    // A bulb cut at the wall still carries the last state it reported; it is off now, whatever it said.
    var on = lights.filter(function (l) { return l.on && l.online !== false; });
    var pick = on.length ? on : lights;
    var bris = pick.map(function (l) { return l.brightness; }).filter(function (b) { return b != null; });
    // Bulbs the hub can't hear. A whole room of them going quiet together is its wall switch, and one that was off is dark
    // either way. But a bulb that goes quiet while lit, alone in its room or while the rest of its room still answers, may
    // only have lost the hub's signal: a bulb that reaches the hub through other rooms' bulbs drops out when they are
    // cut at the wall, and stays lit.
    var quiet = lights.filter(function (l) { return l.online === false; });
    var all = lights.length > 0 && quiet.length === lights.length;
    var cut = all && (lights.length > 1 || !quiet.some(function (l) { return l.on; }));
    var warms = pick.map(function (l) { return l.warmth; }).filter(function (w) { return w != null; });
    return {
      lights: lights,
      on: on.length,
      total: lights.length,
      brightness: bris.length ? Math.round(bris.reduce(function (a, b) { return a + b; }, 0) / bris.length) : 254,
      warmth: warms.length ? Math.round(warms.reduce(function (a, b) { return a + b; }, 0) / warms.length) : 370,
      shades: shades(lights),
      silent: quiet.length,
      quiet: all,
      cut: cut,
      lost: cut ? 0 : quiet.filter(function (l) { return l.on; }).length,
      warmMin: Math.min.apply(null, lights.map(function (l) { return l.warmthMin; }).concat([500])),
      warmMax: Math.max.apply(null, lights.map(function (l) { return l.warmthMax; }).concat([153]))
    };
  }

  // ── Talking to the app ──

  var SIGNED_OUT = 'Signed out. Sign in again to keep going.';
  var UNREACHABLE = 'Can\u2019t reach Home Control right now. Trying again\u2026';
  var NO_ACCESS = 'No access. Ask the owner.';
  // A change that never left the phone: nothing retries it, so the words don't promise that.
  var NO_CONNECTION = 'No connection. Nothing was changed.';

  // While the page says it can't reach the app, it keeps asking (3 s, then up to every 15 s, and at once when the
  // phone is back online) and clears the words the moment the app answers.
  var backTimer = null;
  var backMs = 3000;
  function lostTouch() { return problemNow === UNREACHABLE || problemNow === NO_CONNECTION; }
  function watchBack(now) {
    if (backTimer && !now) { return; }
    clearTimeout(backTimer);
    backTimer = setTimeout(function () {
      backTimer = null;
      if (!lostTouch()) { backMs = 3000; return; }
      csrfToken(true).then(function () {
        backMs = 3000;
        if (lostTouch()) { problem(null); }
      }).catch(function (e) {
        if (e.message === SIGNED_OUT) { problem(SIGNED_OUT); return; }
        if (e.message === NO_ACCESS) { shut(NO_ACCESS); return; }
        backMs = Math.min(backMs * 2, 15000);
        watchBack();
      });
    }, now ? 300 : backMs);
  }
  window.addEventListener('online', function () { if (lostTouch()) { watchBack(true); } });

  // Only the login wall's redirect means signed out; a refused or failed request (say, while a new
  // version starts) just means try again.
  function unreachable() { return new Error(UNREACHABLE); }

  function signedOut(r) { return r.type === 'opaqueredirect' || r.status === 401; }

  function csrfToken(force) {
    if (csrf && !force) { return Promise.resolve(csrf); }
    return fetch('/api/csrf', { credentials: 'same-origin', redirect: 'manual' })
      .catch(function () { throw unreachable(); })
      .then(function (r) {
        if (signedOut(r)) { throw new Error(SIGNED_OUT); }
        if (r.status === 403) { throw new Error(NO_ACCESS); }
        if (!r.ok) { throw unreachable(); }
        return r.json();
      })
      .then(function (token) { csrf = token; return token; });
  }

  // Whose page this is, a mark the page came with (Whose.java): what was kept for anyone else is never drawn.
  var whose = (/(?:^|; )home-control-whose=(\w+)/.exec(document.cookie) || [])[1] || null;

  function wholeHouse() { return !!access && access.whole; }

  // A guest gets the owner's page; what they may not use is greyed out, empty and can't be pressed. The look hangs on
  // html.guest (app.css), each such thing carries .locked, and lock() makes it unpressable.
  function setGuest(on) { document.documentElement.classList.toggle('guest', !!on); }
  function guest() { return !!access && !access.whole; }
  function lock(root) {
    Array.prototype.forEach.call(root.querySelectorAll('.locked, .locked button, .locked select'), function (el) {
      if (el.matches('button, select')) { el.disabled = true; }
      el.setAttribute('aria-disabled', 'true');
    });
  }

  // Asked once at the start: the login wall answers who this is and what they hold here.
  var accessRetryMs = 2000;
  // The first answer comes from the request the page's head already sent (window.__boot), the same request made earlier.
  function early(name) {
    var boot = window.__boot, p = boot && boot[name];
    if (boot) { boot[name] = null; }
    return p || null;
  }

  // The stream broke off and is back: somebody else may have signed in meanwhile, and what stands here is not theirs.
  var person = null;
  function samePerson() {
    if (!person) { return; }
    fetch('/osmosis/me', { credentials: 'same-origin', redirect: 'manual', cache: 'no-store' })
      .then(function (r) { return r.ok ? r.json() : null; })
      .then(function (me) {
        if (!me || me.user === person) { return; }
        if (snap) { snap.forget(); }
        keptGone = true;
        location.reload();
      })
      .catch(function () { /* asked again the next time it breaks off */ });
  }

  function loadAccess() {
    (early('me') || fetch('/osmosis/me', { credentials: 'same-origin', redirect: 'manual', cache: 'no-store' }))
      .catch(function () { throw unreachable(); })
      .then(function (r) {
        if (signedOut(r)) { throw new Error(SIGNED_OUT); }
        if (r.status === 403) { throw new Error(NO_ACCESS); }
        if (!r.ok) { throw unreachable(); }
        return r.json();
      })
      .then(function (me) {
        var held = me.privileges || [];
        person = me.user;
        var whole = me.owner === true || held.indexOf('*') >= 0 || held.indexOf('home-control:view') >= 0;
        if (problemNow === UNREACHABLE) { problem(null); }
        keepAs('me', JSON.stringify({ whole: whole, whose: whose }));
        if (access && access.kept) {
          // The page was drawn from the kept picture for the same kind of visitor: nothing to redo, only to let fresh news in.
          if (access.whole === whole) { access = { whole: whole }; meReady = true; letFreshIn(); return; }
          // Someone else on this phone now: start over from nothing kept.
          if (snap) { snap.forget(); }
          location.reload();
          return;
        }
        access = { whole: whole };
        setGuest(!whole);
        loadFlat();
        if (whole) {
          startWholeHouse();
        } else {
          rememberWhole(false);
          $('pushask').hidden = true;
        }
        built = '';
        render();
      })
      .catch(function (e) {
        if (e.message === NO_ACCESS) { shut(NO_ACCESS); return; }
        problem(e.message);
        if (e.message === SIGNED_OUT) { return; }
        setTimeout(loadAccess, accessRetryMs);
        accessRetryMs = Math.min(accessRetryMs * 2, 30000);
      });
  }

  // Nothing here is theirs any more: the lights go from the page and it stops asking.
  var shutFor = null;
  function shut(text) {
    forgetKept();
    shutFor = text;
    if (es) { es.close(); }
    house = null;
    closeSheet();
    cards = [];
    built = '';
    $('rooms').innerHTML = '';
    pagerEl = null;
    setPaged(false);
    $('alloff').hidden = true;
    $('phase').hidden = true;
    problem(text);
  }

  // With the token already known the request leaves right here, before the caller redraws the page, not a turn later.
  // While the app updates it takes no change for a second or two and says when to ask again: the change is sent again.
  function post(path, body, retry, waited) {
    function send(token) {
      var headers = { 'Content-Type': 'application/json' };
      headers[token.headerName] = token.token;
      return fetch(path, { method: 'POST', credentials: 'same-origin', redirect: 'manual', headers: headers, body: JSON.stringify(body) })
        .catch(function () { throw new Error(NO_CONNECTION); });
    }
    var sent = csrf && !retry ? send(csrf) : csrfToken(retry).catch(function (e) {
      throw e.message === UNREACHABLE ? new Error(NO_CONNECTION) : e;
    }).then(send);
    return sent.then(function (r) {
      if (signedOut(r)) { throw new Error(SIGNED_OUT); }
      if (r.status === 403 && !retry) { return post(path, body, true, waited); }
      if (r.status === 503 && r.headers.get('Retry-After') && (waited || 0) < 8) {
        return new Promise(function (go) { setTimeout(go, 1000 * r.headers.get('Retry-After')); })
          .then(function () { return post(path, body, false, (waited || 0) + 1); });
      }
      if (r.status >= 500) { throw new Error('That did not reach the lights. Try again in a moment.'); }
      if (!r.ok) {
        return r.json().catch(function () { return {}; }).then(function (e) {
          // What was refused and the answer's own words, for a caller that goes on from them (the test walk).
          var refused = new Error(e.error || e.message || 'That did not reach the lights (' + r.status + ').');
          refused.status = r.status;
          refused.body = e;
          throw refused;
        });
      }
      problem(null);
      return r.json();
    });
  }

  // Shows the change at once, then sends it. If it is refused, the page goes back to what the bulbs say.
  function change(target, change, hold) {
    var entry = { names: target.members, change: change, until: hold ? Infinity : Date.now() + HOLD_MS };
    asked = asked.filter(function (a) { return a.until >= Date.now(); });
    var looks = (change.warmth != null || change.colour != null) && change.on !== false;
    // The dimmer alone: a level and nothing else.
    var dims = !looks && change.on == null && change.brightness != null;
    if (looks || dims) {
      // The dark bulbs of a room that follows the sensors keep the look or the level; nothing lights.
      var wait = target.members.filter(keeps);
      if (wait.length) {
        var keepUntil = Date.now() + HOLD_MS * 2;
        wait.forEach(function (n) {
          var was = keptBy(n);
          keptAsked[n] = { until: keepUntil, look: dims ? Object.assign({}, was || {}, { brightness: change.brightness })
            : { brightness: change.brightness != null ? change.brightness : was ? was.brightness : null,
              warmth: change.warmth != null ? change.warmth : null, colour: change.colour || null, scene: null } };
        });
        entry.names = target.members.filter(function (n) { return wait.indexOf(n) < 0; });
        setTimeout(render, HOLD_MS * 2 + 50);
      }
    }
    asked.push(entry);
    if (change.warmth != null || change.colour != null) {
      [target.name].concat(roomsOf(target)).forEach(function (n) { delete picked[n]; });
    }
    var body = Object.assign({ target: target.name, kind: target.kind }, change);
    post('/api/set', body).catch(function (e) {
      asked = asked.filter(function (a) { return a !== entry; });
      problem(e.message);
      render();
    });
    render();
    return entry;
  }

  // A scene, shown at once bulb by bulb the way the app will spread it.
  function setScene(target, id) {
    var s = scene(id);
    if (!s) { return; }
    var until = Date.now() + HOLD_MS * 2;
    // The palette starts again in each room, the way the app spreads it.
    var sets = target.kind !== 'all' ? [target.members]
      : house.rooms.map(function (r) { return r.lights; }).concat(target.members
        .filter(function (n) { return !house.rooms.some(function (r) { return r.lights.indexOf(n) >= 0; }); })
        .map(function (n) { return [n]; }));
    var entries = [];
    // Only the bulbs still answering share the palette, the way the app spreads it.
    sets = sets.map(function (names) {
      var here = names.filter(function (n) { var l = house.lights.filter(function (x) { return x.name === n; })[0]; return !l || l.online !== false; });
      return here.length ? here : names;
    });
    sets.forEach(function (names) {
      names.forEach(function (n, i) {
        var c = s.colours.length ? { colour: colourFor(s.colours, i, names.length) } : { warmth: s.warmth };
        // A dark bulb of a room that follows the sensors keeps its part of the scene; nothing lights.
        if (keeps(n)) { keptAsked[n] = { until: until, look: Object.assign({ brightness: s.brightness, scene: id }, c) }; return; }
        entries.push({ names: [n], change: Object.assign({ on: true, brightness: s.brightness }, c), until: until });
      });
    });
    asked = asked.filter(function (a) { return a.until >= Date.now(); }).concat(entries);
    var rooms = [target.name].concat(target.kind === 'all' ? roomsOf(target) : []);
    rooms.forEach(function (n) { picked[n] = { id: id, until: until }; });
    post('/api/scene', { target: target.name, kind: target.kind, scene: id }).catch(function (e) {
      asked = asked.filter(function (a) { return entries.indexOf(a) < 0; });
      rooms.forEach(function (n) { delete picked[n]; });
      problem(e.message);
      render();
    });
    render();
    setTimeout(render, HOLD_MS * 2 + 50);
  }

  function release(entry) {
    if (entry) { entry.until = Date.now() + HOLD_MS; }
    setTimeout(render, HOLD_MS + 50);
  }

  // What each event of the live stream carries, and who takes it. A guest's page hears only the house and whether each
  // room follows the sensor ('follow').
  var HEARD = {
    house: function (d) { take(d); },
    speaker: function (d) { takeSpeaker(d); },
    laundry: function (d) { takeLaundry(d); },
    homeair: function (d) { homeAir = d; paintAirCard(); },
    sensor: function (d) { takeSensor(d); },
    sensors: function (d) {
      sensorsNow = Array.isArray(d) ? d : [];
      // The home has sensors once any of them has spoken: the living room's, whose word used to draw the tiles, may be
      // the one that is unplugged.
      if (!sensor && sensorsNow.length) { takeSensor(sensorsNow[0]); }
      paintSensorCard();
      paintLights();
    },
    reflex: function (d) { takeReflex(d); },
    follow: function (d) { takeReflex(d); },
    air: function (d) { takeLevels(d); },
    daylight: function (d) { takePlan(d); },
    brightest: function (d) { takeBrightest(d); },
    lefton: function (d) { takeLeftOn(d); },
    where: function (d) { takeWhere(d); },
    used: function (d) { mostUsed = Array.isArray(d) ? d : []; }
  };
  function hear(name, e) {
    if (holding) { holdNews(name, e); return; }
    try { HEARD[name](JSON.parse(e.data)); lastSaid[name] = e.data; keepLater(); } catch (err) { /* a half-read message: the next one is whole */ }
    // A stream opens with everything at once; the page is drawn once that has all arrived (the whole house's ends with the
    // daylight plan, a guest's with the follow switches), not once per part, so the floor plan never drops in above
    // rooms already on screen.
    if (opening && (name === 'daylight' || name === 'follow')) { opened(); }
    if (opening && name === 'house' && !openingTimer) { openingTimer = setTimeout(opened, 400); }
  }
  var opening = true, openingTimer = 0;
  function opened() {
    if (!opening) { return; }
    opening = false;
    clearTimeout(openingTimer);
    render();
    // The first tap after opening would otherwise wait a whole round trip for the form token first.
    csrfToken().catch(function () { /* the first tap asks again */ });
  }

  var retryMs = 2000;
  var checkedAt = 0;

  function connect() {
    if (shutFor) { return; }
    if (es) { es.close(); }
    streamFresh = true;
    // The first stream is the one the page's head opened before this script arrived, if it is still open: what it has
    // said so far is read now, in order, and it carries on as the page's own.
    var boot = window.__boot, ready = boot && boot.es, said = [];
    if (boot) { boot.es = null; }
    if (ready && ready.readyState !== 2 && !boot.failed) {
      es = ready;
      said = boot.q || [];
      boot.q = null;
    } else {
      if (ready) { ready.close(); }
      es = new EventSource('/api/events');
    }
    Object.keys(HEARD).forEach(function (name) {
      es.addEventListener(name, function (e) { hear(name, e); });
    });
    said.forEach(function (e) { hear(e.type, e); });
    es.addEventListener('open', function () {
      retryMs = 2000;
      samePerson();
      if (lostTouch()) { problem(null); }
    });
    es.onerror = function () {
      if (es.readyState !== 2) {
        // The browser is retrying by itself. That never ends if the login wall is what stops it, so ask now
        // and then whether we are still signed in.
        if (Date.now() - checkedAt < 10000) { return; }
        checkedAt = Date.now();
        csrfToken(true).catch(function (e) {
          if (e.message === SIGNED_OUT) { es.close(); problem(SIGNED_OUT); }
          if (e.message === NO_ACCESS) { shut(NO_ACCESS); }
          // The app itself is away: say so (unless something more pressing is showing), rather than sit silent.
          if (e.message === UNREACHABLE && $('problem').hidden) { problem(UNREACHABLE); }
        });
        return;
      }
      // Closed for good: either signed out (the login wall turns the stream into a redirect) or the app is
      // briefly away. Ask which, and keep trying until it is back.
      csrf = null;
      csrfToken(true).then(function () { setTimeout(connect, 1000); })
        .catch(function (e) {
          if (e.message === NO_ACCESS) { shut(NO_ACCESS); return; }
          problem(e.message);
          if (e.message === SIGNED_OUT) { return; }
          setTimeout(connect, retryMs);
          retryMs = Math.min(retryMs * 2, 30000);
        });
    };
  }

  document.addEventListener('visibilitychange', function () {
    if (document.hidden) { hiddenAt = Date.now(); keepNow(); return; }
    // A phone freezes a page in the background; a fresh stream starts with the whole house again.
    if (!es || es.readyState === 2 || Date.now() - hiddenAt > 20000) { connect(); loadPlacement(); }
  });

  function take(next) {
    house = next;
    // Once the bulbs say which scene they are showing, that is the answer.
    Object.keys(picked).forEach(function (room) {
      if ((house.showing || {})[room] === picked[room].id) { delete picked[room]; }
    });
    var whole = picked[home().name];
    if (whole && house.rooms.every(function (r) { return (house.showing || {})[r.name] === whole.id; })) { delete picked[home().name]; }
    render();
    if (replaying) { return; }
    logLater();
    // A stream's first house is not a change: the draw is only asked for if no one asked lately (a page coming
    // back after a while). A change moves the draw now; it is asked for a moment later, once the bulbs have settled.
    if (streamFresh) {
      streamFresh = false;
      if (Date.now() - energyAskedAt > 30000) { loadEnergy(); }
      return;
    }
    clearTimeout(energySoon);
    energySoon = setTimeout(loadEnergy, 1500);
  }

  // ── Energy ──

  // What a sheet says when its figures could not be read; it asks again by itself.
  var READ_FAIL = 'Couldn\u2019t be fetched just now. Trying again\u2026';
  var energyFailed = false;

  function loadEnergy() {
    if (document.hidden || !wholeHouse()) { return; }
    energyAskedAt = Date.now();
    fetch('/api/energy', { credentials: 'same-origin' })
      .then(function (r) { return r.ok ? r.json() : null; })
      .catch(function () { return null; })
      .then(function (e) {
        energyFailed = !e;
        if (e) {
          energy = e;
          keepAs('energy', JSON.stringify(e));
          if (!holding) { paintEnergyCard(); }
        }
        if (!sheet || sheet.target.kind !== 'energy') { return; }
        paintEnergy();
        // An open sheet with nothing to show asks again soon, not at the next minute's poll.
        if (!energy) { var open = sheet; setTimeout(function () { if (sheet === open) { loadEnergy(); } }, 5000); }
      });
  }

  function watts(w) { return (w < 10 ? w.toFixed(1) : Math.round(w)) + ' W'; }

  function kwh(wh) { return (wh < 10000 ? (wh / 1000).toFixed(2) : (wh / 1000).toFixed(1)) + ' kWh'; }

  function euro(wh) {
    var e = wh / 1000 * energy.pricePerKwh;
    return e > 0 && e < 0.005 ? 'under €0.01' : '€' + e.toFixed(2);
  }

  // A day of the energy history ("YYYY-MM-DD") as a date. Its own name: the sensor's dayName(ms) further down would
  // replace a function of the same name defined earlier, and the energy readout would say "today" for every day.
  function dateName(date, long) {
    return new Date(date + 'T12:00:00').toLocaleDateString([], long ? { weekday: 'short', day: 'numeric', month: 'short' } : { day: 'numeric', month: 'short' });
  }

  // The use over the last n days, today included.
  function lastDays(n) {
    return energy.days.slice(-n).reduce(function (a, d) { return a + d.wh; }, 0);
  }

  // The Energy tile: today's use big, and the last week as small bars under it, today's in gold.
  var DAYS_ON_CARD = 7;

  function energyCardHtml() {
    return '<button class="gauge use" type="button" data-open aria-label="Energy: each day and each room">' +
      '<span class="gname">' + BOLT + 'Energy</span><span class="gval"><b>\u2013</b><small>kWh today</small></span>' +
      '<span class="days" aria-hidden="true"></span></button>';
  }

  function paintEnergyCard() {
    if (!energyCard) { return; }
    var use = energyCard.querySelector('.use');
    if (!energy) { return; }
    var today = lastDays(1);
    use.querySelector('.gval b').textContent = (today / 1000).toFixed(today < 10000 ? 2 : 1);
    var days = energy.days.slice(-DAYS_ON_CARD);
    var top = Math.max.apply(null, days.map(function (d) { return d.wh; }).concat([1]));
    // Until there is a week to show, empty days pad the left, so today sits at the right-hand end and bars keep their width.
    var pad = '';
    for (var i = days.length; i < 7; i++) { pad += '<i class="none"></i>'; }
    use.querySelector('.days').innerHTML = pad + days.map(function (d, n) {
      return '<i' + (n === days.length - 1 ? ' class="now"' : '') + ' title="' + esc(dateName(d.date, true) + ': ' + kwh(d.wh)) + '"' +
        ' style="--h:' + (d.wh > 0 ? Math.max(6, d.wh / top * 100) : 0).toFixed(1) + '%"></i>';
    }).join('');
    use.title = 'Today ' + kwh(today) + ' (' + euro(today) + '), ' + watts(energy.watts) + ' now';
  }

  // Fewer whole days than this say nothing about a usual one.
  var USUAL_FROM = 3;
  var BARS = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 20v-6M12 20V5M19 20v-9"/></svg>';

  function openEnergy() {
    var panel = $('panel');
    plainPanel(panel);
    var total = function (n, label) { return '<div data-total="' + n + '"><span class="fname">' + label + '</span><b></b><small></small></div>'; };
    // The parts stand from the start and only their figures change: an update never takes the chart from under a finger
    // or the keys, nor grows the bars again.
    panel.innerHTML =
      '<div class="grab" aria-hidden="true"></div>' +
      '<div class="head"><div class="names"><h2 id="panel-title">Energy</h2><p class="sub"></p></div>' +
        '<button class="close" type="button" data-close aria-label="Close">' + CLOSE + '</button></div>' +
      segmentsHtml([['days', BARS, 'Days'], ['rooms', SOFA, 'Rooms']], 'Days or rooms') +
      '<div class="panel-body">' +
        pageHtml('days',
          '<p class="note"></p>' +
          '<section class="part figures">' + total(1, 'Today') + total(7, 'Last 7 days') + total(30, 'Last 30 days') + '</section>' +
          '<section class="part"><div class="readline"><p class="readout"></p><button class="tonow" type="button" hidden>Today</button></div>' +
          // One control for the whole chart, not a button per day (each was a 24 pt sliver): tap or slide along it to pick
          // a day, or step through the days with the arrow keys.
          '<div class="ebars" role="slider" tabindex="0" aria-label="Day" aria-valuemin="0"><span class="eline" aria-hidden="true"></span><div class="edays"></div></div>' +
          '<div class="axis"><span></span><span class="eusual"><i aria-hidden="true"></i><span></span></span><span>Today</span></div></section>',
          'energy-body', 'data-col="left"') +
        pageHtml('rooms', '<section class="part"><h3></h3><div class="shares"></div></section>', 'energy-body') +
      '</div>';
    dressSheet(panel, 'energy');
    panel.querySelector('[data-close]').addEventListener('click', closeSheet);
    swipeToClose(panel);
    sheet = { el: panel, target: { kind: 'energy' }, pick: null, pin: null };
    paintEnergy();
    showSheet();
    startLow(panel);
    requestAnimationFrame(function () { requestAnimationFrame(function () { $('sheet').classList.add('up'); }); });
    wireEnergyDays(panel);
    loadEnergy();
  }

  // The days on the chart, and which of them is picked (today unless another is).
  function energyDays() { return energy.days.slice(-14); }
  function energyPick(days) {
    var k = days.findIndex(function (d) { return d.date === sheet.pick; });
    return k < 0 ? days.length - 1 : k;
  }

  // The usual day: the whole days shown. Today is still going, and the very first day began with the counting.
  function usualDay(days) {
    var whole = days.slice(0, -1).filter(function (d) { return d.date !== energy.since; });
    return whole.length < USUAL_FROM ? 0 : whole.reduce(function (a, d) { return a + d.wh; }, 0) / whole.length;
  }

  function wireEnergyDays(panel) {
    var bars = panel.querySelector('.ebars');
    // The last bar is now: picking it is the same as picking nothing.
    var date = function (k) { var days = energyDays(); return k >= days.length - 1 ? null : days[Math.max(0, k)].date; };
    readAlong(bars, panel.querySelector('.tonow'), {
      ready: function () { return !!energy; },
      at: function (x) { var r = bars.getBoundingClientRect(); return date(Math.floor((x - r.left) / r.width * energyDays().length)); },
      step: function (pick, key) {
        var days = energyDays(), k = energyPick(days);
        var to = { ArrowLeft: k - 1, ArrowDown: k - 1, ArrowRight: k + 1, ArrowUp: k + 1, PageDown: k - 7, PageUp: k + 7, Home: 0, End: days.length }[key];
        return to == null ? undefined : date(to);
      },
      show: paintEnergyDay
    });
  }

  // The picked day over the chart, its bar lit.
  function paintEnergyDay() {
    var days = energyDays(), k = energyPick(days), d = days[k], usual = usualDay(days), el = sheet.el, bars = el.querySelector('.ebars');
    var off = usual > 0 && k < days.length - 1 && d.date !== energy.since ? Math.round((d.wh / usual - 1) * 100) : null;
    setHtml(el.querySelector('.readout'), '<b>' + (k === days.length - 1 ? 'Today' : esc(dateName(d.date, true))) + '</b><b>' + kwh(d.wh) + '</b><span class="also"><span>' + euro(d.wh) + '</span>' +
      (off == null ? '' : '<span>' + (off ? (off > 0 ? '+' : '\u2212') + Math.abs(off) + '% on usual' : 'As usual') + '</span>') + '</span>');
    bars.setAttribute('aria-valuemax', days.length - 1);
    bars.setAttribute('aria-valuenow', k);
    bars.setAttribute('aria-valuetext', dateName(d.date, true) + ': ' + kwh(d.wh));
    [].forEach.call(el.querySelector('.edays').children, function (b, i) { b.classList.toggle('sel', i === k); });
  }

  function paintEnergy() {
    var el = sheet.el;
    el.querySelectorAll('.energy-body').forEach(function (p) { p.classList.toggle('waiting', !energy); });
    if (!energy) { el.querySelector('.energy-body .note').textContent = energyFailed ? READ_FAIL : 'Adding up\u2026'; return; }
    setHtml(el.querySelector('.head .sub'), '<span class="enow"><i aria-hidden="true"></i><span><b>' + watts(energy.watts) + '</b> now</span></span>');
    el.querySelectorAll('[data-total]').forEach(function (t) {
      var wh = lastDays(+t.getAttribute('data-total'));
      t.querySelector('b').textContent = kwh(wh);
      t.querySelector('small').textContent = euro(wh);
    });
    var days = energyDays(), usual = usualDay(days), host = el.querySelector('.edays');
    var top = Math.max.apply(null, days.map(function (d) { return d.wh; }).concat([1]));
    setHtml(host, days.map(function (d, n) { return '<span class="eday' + (n === days.length - 1 ? ' now' : '') + '" data-day="' + esc(d.date) + '"><i></i></span>'; }).join(''));
    days.forEach(function (d, n) { host.children[n].firstChild.style.setProperty('--h', (d.wh > 0 ? Math.max(3, d.wh / top * 100) : 0).toFixed(1) + '%'); });
    var line = el.querySelector('.eline'), key = el.querySelector('.eusual');
    line.hidden = key.hidden = !usual;
    line.style.setProperty('--u', (usual / top * 100).toFixed(1) + '%');
    key.lastChild.textContent = 'Usual ' + kwh(usual);
    el.querySelector('.axis span').textContent = days.length > 1 ? dateName(days[0].date) : '';
    paintEnergyDay();
    paintEnergyRooms();
  }

  function paintEnergyRooms() {
    var el = sheet.el, host = el.querySelector('.shares'), rooms = energy.rooms;
    var used = rooms.reduce(function (a, r) { return a + r.wh; }, 0);
    var most = Math.max.apply(null, rooms.map(function (r) { return r.wh; }).concat([1]));
    el.querySelector('[data-page="rooms"] h3').textContent = energy.days.length >= 30 ? 'Last 30 days' : 'Since ' + dateName(energy.days[0].date);
    setHtml(host, rooms.map(function (r) {
      var room = (SENSOR_ROOMS.filter(function (x) { return x[2] === r.name; })[0] || [])[0];
      return '<div class="share" data-room="' + (room || '') + '"><span class="sname">' + (sensorRoom(room)[1] || BOLT) + esc(r.name) + '</span>' +
        '<span class="sval"><b></b></span><span class="meter"><i></i></span><span class="sfoot"><span></span><span></span><span></span></span></div>';
    }).join(''));
    rooms.forEach(function (r, n) {
      var row = host.children[n], foot = row.querySelector('.sfoot').children;
      row.querySelector('.sval b').textContent = kwh(r.wh);
      row.querySelector('.meter i').style.setProperty('--w', (r.wh / most * 100).toFixed(1) + '%');
      foot[0].textContent = (used > 0 ? Math.round(r.wh / used * 100) : 0) + '% of the total';
      foot[1].textContent = euro(r.wh);
      foot[2].textContent = watts(r.watts) + ' now';
      foot[2].className = r.watts > 0 ? 'on' : '';
    });
  }

  // ── Air and light ──

  // Above this the room is stuffy: time to open a window. The phone is told once the air stays above notifyAt (from 7 am if that happens at night).
  // Both are picked on the Air sheet and kept by the server, which sends them as they change.
  var STUFFY = 1000;
  var levels = { notifyAt: 800, stuffyAt: 1000 };
  var RANGES = [['1h', '1 hour'], ['1d', '1 day'], ['7d', '7 days']];
  // Fresh air outside.
  var OUTSIDE = 420;
  // The charts on the sheet, one per thing the sensor measures; the axis is kept at least this tall, so a steady room is
  // a steady line. Dashed lines mark what a value means; their names stand beside the chart, never on it. A line marked
  // "fit" stretches the axis to show it; any other out of its range leaves its name at that edge, with an arrow.
  var MEASURES = [
    { what: 'co2', label: 'CO₂ level', unit: 'CO₂ in ppm', fmt: co2, least: 200,
      lines: function () { return [{ at: OUTSIDE, name: 'Outside', fit: true }, { at: levels.notifyAt, name: 'Alert' }, { at: STUFFY, name: 'Stuffy' }]; } },
    // Light flickers: a lamp's blink or a passing car would stretch the axis far above the light itself, so it is fitted to
    // its line alone and shown without the band.
    { what: 'light', label: 'Light', unit: 'Light in lux', fmt: lux, least: function (top) { return Math.max(5, top * 0.25); }, spread: false,
      // By day the brightest the room gets, and where the lamps aim to keep it: the picked share of that. Evening and
      // night keep a fixed level, so no aim is drawn then and the brightest is only a mark at the edge.
      // They are the living room's, whose sensor the lamps go by.
      lines: function () {
        if (brightest == null || !lampsTab()) { return []; }
        var day = plan.part === 'DAY';
        var out = [{ at: brightest, name: 'Brightest', now: day, fit: day }];
        if (day) { out.push({ at: brightest * plan.day / 100, name: 'Lamps', now: true, aim: true, fit: true }); }
        return out;
      } }
  ];

  function co2(v) { return ppm(Math.round(v)); }

  // Night is a few lux, a sunny window thousands: tenths only while it is dim.
  function lux(v) { return (v < 10 ? (Math.round(v * 10) / 10) : Math.round(v)) + ' lux'; }

  // Where a CO₂ level sits: fresh up to the notify level, getting close from there, stuffy from the stuffy level.
  function co2Level(v) { return v >= STUFFY ? 'bad' : v >= levels.notifyAt ? 'near' : 'good'; }

  function takeLevels(next) {
    levels = next;
    STUFFY = next.stuffyAt;
    paintAirCard();
    paintAirLevels();
    if (sheet && sheet.target.kind === 'air') { paintAir(); }
  }

  // ── Small chips that set a number: the chip shows it, and a tap opens the phone's own picker ──
  var BELL = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 16V11a6 6 0 0 1 12 0v5l2 2H4z"/><path d="M10 21a2.2 2.2 0 0 0 4 0"/></svg>';
  var DOWN = '<svg class="dd" viewBox="0 0 12 12" aria-hidden="true"><path d="M3 4.5l3 3 3-3"/></svg>';
  var OFF_CHOICES = [1, 2, 3, 5, 10, 30, 60, 120, 300, 600, 1800];
  var NOTIFY_CHOICES = [600, 700, 800, 900, 1000, 1200, 1500];
  var STUFFY_CHOICES = [800, 900, 1000, 1200, 1400, 2000];
  // How long the home stays empty with a light or the speaker on before the phone is told; 0 is never.
  var LEFT_ON_CHOICES = [15, 30, 60, 120, 240, 0];
  var leftOn = { afterMinutes: 60 };

  function setterHtml(key, icon, spoken, cls) {
    return '<label class="set' + (cls ? ' ' + cls : '') + '" data-set="' + key + '">' + icon + '<span class="sv"></span>' + DOWN +
      '<select aria-label="' + esc(spoken) + '"></select></label>';
  }

  // The chip shows the value short; the picker lists each choice in full. A value set some other way joins the list.
  function paintSetter(el, choices, value, short, long) {
    if (!el) { return; }
    var list = choices.indexOf(value) < 0 ? choices.concat([value]).sort(function (a, b) { return a - b; }) : choices;
    var sel = el.querySelector('select');
    if (sel.getAttribute('data-list') !== list.join(',')) {
      sel.innerHTML = list.map(function (o) { return '<option value="' + o + '">' + esc(long(o)) + '</option>'; }).join('');
      sel.setAttribute('data-list', list.join(','));
    }
    el.short = short;
    if (document.activeElement !== sel) { sel.value = String(value); }
    el.querySelector('.sv').textContent = short(value);
  }

  // Shows the picked value at once; the server's next word confirms it, or the old value comes back with the reason.
  function wireSetter(el, send) {
    var sel = el.querySelector('select');
    sel.addEventListener('change', function () {
      var v = Number(sel.value);
      if (el.short) { el.querySelector('.sv').textContent = el.short(v); }
      send(v).catch(function (e) { problem(e.message); render(); paintAirLevels(); paintLeftOn(); });
    });
  }

  function secondsShort(v) { return v % 60 ? v + ' s' : (v / 60) + ' min'; }
  function secondsLong(v) { return v === 1 ? '1 second' : v % 60 ? v + ' seconds' : v === 60 ? '1 minute' : (v / 60) + ' minutes'; }
  function ppm(v) { return v.toLocaleString('en-US') + ' ppm'; }

  function minutesShort(v) { return v === 0 ? 'Never' : v % 60 ? v + ' min' : (v / 60) + ' h'; }

  function takeLeftOn(next) {
    leftOn = next;
    paintLeftOn();
  }

  function paintLeftOn() {
    var el = !guest() && sheet && sheet.target.kind === 'all' && sheet.el.querySelector('[data-set="lefton"]');
    paintSetter(el, LEFT_ON_CHOICES, leftOn.afterMinutes, minutesShort, function (v) {
      return v === 0 ? 'Never tell me' : 'Tell me after ' + (v % 60 ? v + ' minutes' : v === 60 ? '1 hour' : (v / 60) + ' hours');
    });
    // While a quiet sensor is all that keeps the reminder from being sent, the row says which one, as the plan does.
    var under = el && el.closest('.lrow').querySelector('small');
    if (under) {
      var why = leftOnBlind();
      under.textContent = why || 'With nobody home';
      under.classList.toggle('bad', !!why);
    }
  }

  // The server's reason in the plan's few words: "Kitchen sensor not answering".
  function leftOnBlind() {
    var why = String(leftOn.cannotTell || '').replace(/^[^:]*: /, '').replace(/\bthe /g, '').replace(/ (is|are) not answering$/, ' not answering');
    return why ? why.charAt(0).toUpperCase() + why.slice(1) : '';
  }

  function hhmm(m) { return String(Math.floor(m / 60)).padStart(2, '0') + ':' + String(m % 60).padStart(2, '0'); }

  function takePlan(next) {
    plan = next;
    paintAirLevels();
    if (sheet && sheet.target.kind === 'air') { paintAir(); }
  }

  function paintAirLevels() {
    var box = sheet && sheet.target.kind === 'air' && sheet.el.querySelector('.levels');
    if (!box) { return; }
    function pct(v) { return v + '%'; }
    paintSetter(box.querySelector('[data-set="day"]'), AIM_CHOICES, plan.day, pct,
      function (v) { return 'By day, keep the room at ' + v + '% of the brightest'; });
    paintSetter(box.querySelector('[data-set="eveningFrom"]'), EVENING_FROM_CHOICES, plan.eveningFrom,
      function (v) { return v ? hhmm(v) : 'Sunset'; },
      function (v) { return v ? 'Evening from ' + hhmm(v) + ', or sunset if later' : 'Evening from sunset'; });
    paintSetter(box.querySelector('[data-set="evening"]'), EVENING_CHOICES, plan.evening, pct,
      function (v) { return 'In the evening, lamps at ' + v + '%'; });
    paintSetter(box.querySelector('[data-set="bedtime"]'), BEDTIME_CHOICES, plan.bedtime, hhmm,
      function (v) { return 'Night from ' + hhmm(v) + ' until sunrise'; });
    paintSetter(box.querySelector('[data-set="night"]'), NIGHT_CHOICES, plan.night, pct,
      function (v) { return 'At night, lamps at ' + v + '%'; });
    // The part of the day it is now is lit.
    [['day', 'DAY'], ['evening', 'EVENING'], ['night', 'NIGHT']].forEach(function (p) {
      var el = box.querySelector('[data-set="' + p[0] + '"]');
      if (el) { el.classList.toggle('now', plan.part === p[1]); }
    });
    paintSetter(box.querySelector('[data-set="notify"]'), NOTIFY_CHOICES, levels.notifyAt, ppm,
      function (v) { return 'Tell me above ' + ppm(v); });
    paintSetter(box.querySelector('[data-set="stuffy"]'), STUFFY_CHOICES, levels.stuffyAt, ppm,
      function (v) { return 'Stuffy from ' + ppm(v); });
  }

  // The two gauges on the Sensor card: a big number, and a bar for where it sits. CO₂ runs from fresh outside air
  // to well past stuffy, with a tick where stuffy starts; light, which spans a thousandfold, is read against the
  // most the room held this week, on a log scale so dusk and noon both show.
  function paintAirCard() {
    if (!sensorCard || !sensor) { return; }
    var c = homeAir.co2, l = homeAir.light;
    var g = sensorCard.querySelector('[data-air="co2"]');
    var level = c == null ? null : co2Level(c);
    g.querySelector('b').textContent = c == null ? '\u2013' : Math.round(c);
    g.style.setProperty('--w', c == null ? '0%' : (Math.max(0.03, Math.min(1, (c - OUTSIDE) / (1400 - OUTSIDE))) * 100) + '%');
    g.classList.toggle('near', level === 'near');
    g.classList.toggle('bad', level === 'bad');
    g.querySelector('.level em').style.left = Math.min(100, (STUFFY - OUTSIDE) / (1400 - OUTSIDE) * 100) + '%';
    g.title = c == null ? 'Waiting for the sensors' : (roomName(homeAir.room) ? roomName(homeAir.room) + ' is the stuffiest room. ' : '') +
      (level === 'bad' ? 'Stuffy: open a window' : 'Stuffy from ' + STUFFY + ' ppm');
    var t = sensorCard.querySelector('[data-air="light"]');
    var top = Math.max(brightest || 0, l || 0, 50);
    t.querySelector('b').textContent = l == null ? '\u2013' : lux(l).replace(' lux', '');
    t.style.setProperty('--w', l == null ? '0%' : (Math.max(0.03, Math.log10(1 + l) / Math.log10(1 + top)) * 100) + '%');
    t.title = 'How bright the rooms are on average';
    paintSensorCard();
    paintAirHead();
    paintAirFigures();
  }

  // A CO₂ level in words, for the sheet's verdict and each room's figure.
  var VERDICTS = { good: 'Fresh', near: 'Getting stuffy', bad: 'Stuffy' };

  // The picked tab's own line; null while another tab's still stands there, faint, until this one's is read.
  function airLine() { return airSeries && sheet.lineOf === sheet.tab ? airSeries[sheet.target.what] || null : null; }

  // Since when the air shown is stuffy: read back along the line, kept while it stays so (the last hour's line alone may
  // be stuffy from end to end).
  var stuffyFrom = {};
  function stuffySince() {
    var s = airLine(), tab = sheet.tab;
    if (!s) { return stuffyFrom[tab]; }
    var k = s.mean.length - 1, first = null;
    while (k >= 0 && (s.mean[k] == null || s.mean[k] >= STUFFY)) { if (s.mean[k] != null) { first = k; } k--; }
    if (first == null) { delete stuffyFrom[tab]; } else if (k >= 0 || !stuffyFrom[tab]) { stuffyFrom[tab] = k >= 0 ? s.from + s.step * first : 0; }
    return stuffyFrom[tab];
  }

  // The time while it is within the day, else the day.
  function sinceWhen(lead, at) {
    if (!at) { return lead; }
    return Date.now() - new Date(at) < 72000000 ? lead + ' since ' + airTime(at, '1d') : offSince(lead, at);
  }

  // What the picked tab reads now: the whole home's figure, or its own sensor's; null while there is none.
  function airNow(what) {
    var of = sheet.tab && sensorOf(sheet.tab);
    return !sheet.tab ? homeAir[what] : of && of.now && of.now.online ? of.now[what] : null;
  }

  // The sheet's answer, beside its name: how the air is in a word and its figure, or how light it is and what the lamps
  // do now; and beside the name, which room that is.
  function paintAirHead() {
    var sub = sheet && sheet.target.kind === 'air' && sheet.el.querySelector('.head .sub');
    if (!sub) { return; }
    var air = sheet.target.what === 'co2', v = airNow(sheet.target.what), of = sheet.tab && sensorOf(sheet.tab), room = of && of.room;
    var html = '';
    if (of && of.now && !of.now.online) {
      html = state(sinceWhen('Sensor off', of.now.quietSince));
    } else if (v == null) {
      html = state('No reading');
    } else if (air) {
      var level = co2Level(v);
      html = '<span class="tag state on verdict ' + level + '">' + esc(level === 'bad' ? sinceWhen('Stuffy', stuffySince()) : VERDICTS[level]) + '</span><b class="fig">' + co2(v) + '</b>';
      if (level !== 'bad') { delete stuffyFrom[sheet.tab]; }
    } else {
      html = '<b class="fig">' + lux(v) + '</b>' + lampsNow(v);
    }
    var whose = sheet.tab ? of && esc(sensorName(of)) : !air ? 'Average of the rooms' : '';
    if (!sheet.tab && air && v != null && roomName(homeAir.room)) {
      room = homeAir.room;
      whose = esc(roomName(room)) + (sensorsWith('co2').length > 1 ? ' is stuffiest' : '');
    }
    setHtml(sub, html);
    var by = sheet.el.querySelector('.whose');
    by.setAttribute('data-room', room || '');
    setHtml(by, (sensorRoom(room)[1] || '') + '<span>' + (whose || '') + '</span>');
  }

  // What the lamps do now. By day that is their aim (the picked share of the brightest), its icon gold once the room is
  // within 8% of it, as near as the lamps go; in the evening and at night it is the fixed level, with the part's icon.
  function lampsNow(v) {
    var day = plan.part === 'DAY', aim = day && lampsTab() && brightest != null ? brightest * plan.day / 100 : null;
    if (day && aim == null) { return ''; }
    if (day) { return '<span class="lamps' + (Math.abs(v - aim) <= Math.max(aim * 0.08, 0.2) ? ' there' : '') + '">' + TARGET + 'Lamps aim for ' + lux(aim) + '</span>'; }
    return '<span class="lamps">' + (plan.part === 'NIGHT' ? MOON : SUNSET) + 'Lamps come on at ' + (plan.part === 'NIGHT' ? plan.night : plan.evening) + '%</span>';
  }

  // Three figures under the chart: on All each room now, on a room's own tab the picked time's lowest, average and
  // highest, with when.
  function paintAirFigures() {
    var box = sheet && sheet.target.kind === 'air' && sheet.el.querySelector('.figures');
    if (!box) { return; }
    var m = shownMeasures()[0], s = airLine(), rooms = sensorsWith(m.what), cells;
    if (!sheet.tab && rooms.length > 1) {
      cells = rooms.map(function (r) {
        var v = r.now && r.now.online ? r.now[m.what] : null, level = m.what === 'co2' && v != null ? co2Level(v) : '';
        return ['<span data-room="' + (r.room || '') + '">' + (sensorRoom(r.room)[1] || '') + '</span>' + esc(sensorName(r)), v == null ? '\u2013' : m.fmt(v),
          level ? '<span class="verdict ' + level + '">' + VERDICTS[level] + '</span>' : r.now && r.now.online === false ? 'Off' : ''];
      });
    } else {
      var low = null, high = null, sum = 0, n = 0, over = { '1h': 'Last hour', '1d': 'Last day', '7d': 'Last 7 days' }[airSeriesRange];
      var lows = s && (m.spread === false ? s.mean : s.low), highs = s && (m.spread === false ? s.mean : s.high);
      (s ? s.mean : []).forEach(function (v, k) {
        if (v == null) { return; }
        n++; sum += v;
        if (low == null || lows[k] < lows[low]) { low = k; }
        if (high == null || highs[k] > highs[high]) { high = k; }
      });
      var when = function (k) { return k == null ? '' : esc(airTime(s.from + s.step * k, airSeriesRange)); };
      cells = [['Lowest', n ? m.fmt(lows[low]) : '\u2013', when(low)], ['Average', n ? m.fmt(sum / n) : '\u2013', n ? over : ''], ['Highest', n ? m.fmt(highs[high]) : '\u2013', when(high)]];
    }
    setHtml(box, cells.map(function (c) { return '<div><span class="fname">' + c[0] + '</span><b>' + c[1] + '</b>' + (c[2] ? '<small>' + c[2] + '</small>' : '') + '</div>'; }).join(''));
  }

  // The brightest daytime minute comes on the live stream, before the daylight plan that ends its opening, so the light
  // tile's bar is drawn against it from the first frame; it is sent again whenever a brighter minute comes along.
  function takeBrightest(b) {
    brightest = b.day;
    paintAirCard();
    if (sheet && sheet.target.kind === 'air' && airSeries) { paintAir(); }
  }

  // ── Reading a moment off a chart, the same on every sheet ──
  // A finger or the mouse along it, or the arrow keys, picks what is under it; `back` (the Now or Today button) shows
  // while something is picked and lets go of it. The listeners sit on `el`, which stays while its drawing is made anew,
  // so an update never takes the chart from under a finger or the keys. The sheet's `pick` is what is shown, its `pin`
  // what stays once the mouse has left; null is now.
  // c.at(x) gives what is at that place on the screen, c.step(pick, key) what a key moves to (undefined for a key that
  // does nothing here), c.show() draws the pick.
  function readAlong(el, back, c) {
    var mine = sheet, held = null, before = null, from = null;
    function pick(v, stay) {
      if (sheet !== mine) { return; }
      mine.pick = v;
      if (stay) { mine.pin = v; }
      back.hidden = mine.pin == null;
      c.show();
    }
    el.addEventListener('pointerdown', function (e) {
      if (e.button > 0 || !c.ready()) { return; }
      held = e.pointerId;
      before = mine.pin;
      from = e.pointerType === 'mouse' ? null : { x: e.clientX, y: e.clientY };
      try { el.setPointerCapture(held); } catch (err) { /* already lifted */ }
      pick(c.at(e.clientX), true);
    });
    el.addEventListener('pointermove', function (e) {
      if (!c.ready()) { return; }
      if (held !== e.pointerId) { if (e.pointerType === 'mouse') { pick(c.at(e.clientX), false); } return; }
      // A finger that goes up or down first is scrolling, or pulling the sheet: it reads nothing.
      if (from) {
        var dx = Math.abs(e.clientX - from.x), dy = Math.abs(e.clientY - from.y);
        if (dy > 8 && dy > dx * 1.5) { held = null; pick(before, true); return; }
        if (dx > 8) { from = null; }
      }
      pick(c.at(e.clientX), true);
    });
    el.addEventListener('pointerup', function () { held = null; });
    el.addEventListener('pointercancel', function (e) { if (held === e.pointerId) { held = null; pick(before, true); } });
    el.addEventListener('pointerleave', function (e) { if (e.pointerType === 'mouse' && held == null) { pick(mine.pin, false); } });
    el.addEventListener('keydown', function (e) {
      var to = c.ready() ? c.step(mine.pick, e.key) : undefined;
      if (to === undefined) { return; }
      e.preventDefault();
      pick(to, true);
    });
    back.addEventListener('click', function () { pick(null, true); el.focus({ preventScroll: true }); });
  }

  // The measure an open air sheet shows.
  function shownMeasures() { return MEASURES.filter(function (m) { return sheet && m.what === sheet.target.what; }); }

  // A named line of settings: what it is, then the capsule that sets it, and for the evening and the night the one that
  // says from when.
  function levelRow(icon, name, setters, small) {
    return '<div class="lrow"><span class="lname">' + icon + '<span>' + name + (small ? '<small>' + small + '</small>' : '') + '</span></span>' + setters + '</div>';
  }

  // Opened on All, or on the room of the sensor numbered `tab`.
  function openAir(what, tab) {
    var m = MEASURES.filter(function (x) { return x.what === what; })[0];
    var panel = $('panel');
    plainPanel(panel);
    // One page and so no row of segments: as a page it opens tall enough to be seen whole, and stands beside its chart
    // on a wide window.
    panel.innerHTML =
      '<div class="grab" aria-hidden="true"></div>' +
      '<div class="head airhead"><div class="names"><h2 id="panel-title">' + (what === 'co2' ? 'Air' : 'Light') + '</h2><p class="whose"></p><p class="sub"></p></div>' +
        '<button class="close" type="button" data-close aria-label="Close">' + CLOSE + '</button></div>' +
      '<div class="stabs" role="tablist" aria-label="Which room" hidden></div>' +
      segmentsHtml([['now', what === 'co2' ? AIR : SUN, 'Now']], 'Part') +
      '<div class="panel-body">' + pageHtml('now',
        '<section class="part air-body" data-col="left">' +
          '<div class="readline"><p class="readout"></p><button class="tonow" type="button" hidden>Now</button></div>' +
          '<div class="plot" role="slider" tabindex="0" aria-label="' + m.label + ', a moment" aria-valuemin="0"></div>' +
          '<div class="ranges" role="group" aria-label="How far back">' +
            RANGES.map(function (r) { return '<button type="button" data-range="' + r[0] + '" aria-pressed="false">' + r[1] + '</button>'; }).join('') +
          '</div></section>' +
        '<section class="part figures"></section>' +
        (what === 'co2' ? '<section class="part levels"><h3>Alerts</h3>' +
          levelRow(BELL, 'Tell me at', setterHtml('notify', '', 'Tell me when the air stays above; at night it waits until 7 am')) +
          levelRow(AIR, 'Stuffy from', setterHtml('stuffy', '', 'Where stuffy starts')) + '</section>'
          : '<section class="part levels"><h3>Lamp levels</h3>' +
          levelRow(SUN, 'Day', setterHtml('day', '', 'How bright the lamps keep the living room by day'), 'Living room only') +
          levelRow(SUNSET, 'Evening', setterHtml('evening', '', 'How bright the lamps come on in the evening') + '<span class="from">from</span>' +
            setterHtml('eveningFrom', '', 'When the evening starts at the earliest')) +
          levelRow(MOON, 'Night', setterHtml('night', '', 'How bright the lamps come on at night') + '<span class="from">from</span>' +
            setterHtml('bedtime', '', 'When the night starts')) + '</section>')) + '</div>';
    dressSheet(panel, 'air');
    panel.querySelector('[data-close]').addEventListener('click', closeSheet);
    // A refused value goes back to the one that stands, in the picker too, so the same one can be picked again.
    panel.querySelectorAll('.levels [data-set]').forEach(function (el) {
      var key = el.getAttribute('data-set'), air = { notify: 'notifyAt', stuffy: 'stuffyAt' }[key];
      wireSetter(el, function (v) {
        var body = {};
        body[air || key] = v;
        return post(air ? '/api/air/levels' : '/api/daylight/plan', body)
          .catch(function (e) { el.querySelector('select').value = String(air ? levels[air] : plan[key]); throw e; });
      });
    });
    panel.querySelectorAll('[data-range]').forEach(function (b) {
      b.addEventListener('click', function () {
        if (airRange === b.getAttribute('data-range')) { return; }
        airRange = b.getAttribute('data-range');
        letGoOfPick();
        paintRanges();
        airWaiting(!!airSeries);
        loadAir();
      });
    });
    swipeToClose(panel);
    sheet = { el: panel, target: { kind: 'air', what: what }, pick: null, pin: null, tab: 0, lineOf: 0, showTab: showAirTab, drawTab: drawAirTab };
    airSeries = null;
    airKept = {};
    if (!sensorList.length) { sensorList = expectedSensors(); }
    if (tab && sensorOf(tab)) { sheet.tab = tab; }
    paintAirTabs();
    paintAirLevels();
    paintAir();
    showSheet();
    startLow(panel);
    requestAnimationFrame(function () { requestAnimationFrame(function () { $('sheet').classList.add('up'); }); });
    wireAirChart(panel);
    loadAir();
    loadAirSensors();
    clearInterval(airTimer);
    // The newest point keeps moving: fresh lines every 15 seconds while the sheet is open.
    airTimer = setInterval(function () {
      if (!sheet || sheet.target.kind !== 'air') { clearInterval(airTimer); airTimer = null; return; }
      loadAir();
      loadAirSensors();
    }, 15000);
  }

  function letGoOfPick() {
    sheet.pick = sheet.pin = null;
    sheet.el.querySelector('.tonow').hidden = true;
  }

  function airWaiting(on) { sheet.el.querySelector('.air-body').classList.toggle('loading', on); }

  // The picked moment is kept as a time, not as a place on the line: the line moves on under it.
  function wireAirChart(panel) {
    var plot = panel.querySelector('.plot');
    var line = function () { return airSeries && airSeries[sheet.target.what]; };
    var timeAt = function (k) { var s = line(); return s.from + s.step * k; };
    readAlong(plot, panel.querySelector('.tonow'), {
      ready: function () { return !!(sheet && sheet.choose && sheet.lineOf === sheet.tab); },
      at: function (x) { var k = chartPlace(plot.querySelector('svg'), x, line().mean.length); return k >= lastOf(line().mean) ? null : timeAt(k); },
      step: function (pick, key) {
        var mean = line().mean, last = lastOf(mean), k = pick == null ? last : placeOf(line(), pick);
        var way = { ArrowLeft: -1, ArrowDown: -1, PageDown: -12, ArrowRight: 1, ArrowUp: 1, PageUp: 12 }[key];
        if (key === 'Home') { return timeAt(mean.findIndex(function (v) { return v != null; })); }
        if (key === 'End') { return null; }
        if (!way) { return undefined; }
        for (k += way; k > 0 && k < last && mean[k] == null; k += way < 0 ? -1 : 1) { /* over a gap */ }
        return k >= last ? null : timeAt(Math.max(0, k));
      },
      show: function () { if (sheet.choose) { sheet.choose(sheet.pick == null ? null : placeOf(line(), sheet.pick)); } }
    });
    // Drawn in the screen's own points, so its words keep their size: anew when its width changes (a phone turned, a
    // window made wider).
    if (window.ResizeObserver) {
      var wide = plot.clientWidth, look = new ResizeObserver(function () {
        if (!sheet || sheet.el !== panel || !panel.contains(plot) || Math.abs(plot.clientWidth - wide) < 1) { return; }
        wide = plot.clientWidth;
        paintAir();
      });
      look.observe(plot);
      sheet.dispose = function () { look.disconnect(); };
    }
  }

  function lastOf(vals) { for (var k = vals.length - 1; k > 0 && vals[k] == null; k--) { /* back to the newest */ } return k; }
  function placeOf(s, at) { return Math.max(0, Math.min(s.mean.length - 1, Math.round((at - s.from) / s.step))); }

  // The sheet's tabs, as on the Sensors sheet: All, then each room whose sensor measures this (the
  // kitchen's has no CO₂ part). The home's line is the stuffiest room's CO₂, or the rooms' average light.
  var airKept = {};

  // What each sensor measured when it last answered, kept on the device: one that is off keeps its tab, and says so there.
  var airParts = {};
  try { airParts = JSON.parse(localStorage.getItem('airParts')) || {}; } catch (e) { /* none kept */ }

  function measures(s, what) {
    if (s.now && s.now[what] != null || airKept[what + s.number]) { return true; }
    // Never asked on this device: taken to measure it until the answer is in.
    return airParts[s.number] ? airParts[s.number][what] : !!s.now && s.now[what] === undefined;
  }
  function sensorsWith(what) { return sensorList.filter(function (s) { return measures(s, what); }); }

  // Before the sensors have answered for the first time: the ones the page hears of, so the tabs stand there from the
  // first frame and nothing moves once the answer is in.
  function expectedSensors() {
    return inOrder(sensorsNow.map(function (s) {
      return { number: s.number, room: s.room, now: { online: s.online, present: s.present, quietSince: s.quietSince } };
    }));
  }

  // Whether the tab shown is the one the lamps' plan goes by: the living room's sensor.
  function lampsTab() {
    var s = sheet && sheet.target.kind === 'air' && sensorOf(sheet.tab);
    return !!(s && s.followed);
  }

  function paintAirTabs() {
    var bar = sheet && sheet.target.kind === 'air' && sheet.el.querySelector('.stabs');
    if (!bar) { return; }
    var list = sensorList.filter(function (s) { return s.number === sheet.tab || measures(s, sheet.target.what); });
    paintTabs(bar, list, showAirTab);
  }

  function showAirTab(n, still) {
    if (!sheet || sheet.target.kind !== 'air' || sheet.tab === n) { return; }
    if (!still) { stopPaging(); }
    putAirTab(n);
    loadAir();
  }

  // The tab beside the one shown, drawn for a swipe: the line that is shown stays the sheet's.
  function drawAirTab(n) {
    var line = airSeries, range = airSeriesRange;
    try { putAirTab(n); } finally { airSeries = line; airSeriesRange = range; }
  }

  function putAirTab(n) {
    sheet.tab = n;
    letGoOfPick();
    // Its line from last time at once, else the last tab's stays, faint, until this one's is read.
    var had = airKept[sheet.target.what + n];
    airWaiting(!had || had.range !== airRange);
    if (had) { airSeries = had.series; airSeriesRange = had.range; sheet.lineOf = n; }
    paintAirTabs();
    paintAir();
  }

  // Which sensors there are and what each reads now, for the tabs and each room's own figure.
  function loadAirSensors() {
    if (document.hidden) { return; }
    fetch('/api/sensors', { credentials: 'same-origin', cache: 'no-store' })
      .then(function (r) { return r.ok ? r.json() : Promise.reject(new Error('no answer')); })
      .then(function (list) {
        sensorList = inOrder(list);
        list.forEach(function (s) { if (s.now && s.now.online) { airParts[s.number] = { co2: s.now.co2 != null, light: s.now.light != null }; } });
        try { localStorage.setItem('airParts', JSON.stringify(airParts)); } catch (e) { /* not kept */ }
        if (sheet && sheet.target.kind === 'air') { paintAirTabs(); paintAir(); }
      })
      .catch(function () { /* the last answer stays */ });
  }

  function loadAir() {
    if (document.hidden) { return; }
    var range = airRange;
    var tab = sheet.tab, measures = shownMeasures();
    var mine = sheet, key = measures[0].what + tab;
    learnSpan(key, '/api/sensors/' + (tab ? tab + '/' : '') + 'air?what=' + measures[0].what + '&range=7d', function (moved) {
      if (sheet !== mine || sheet.tab !== tab || shownMeasures()[0] !== measures[0]) { return; }
      paintRanges();
      if (moved) { letGoOfPick(); airWaiting(!!airSeries); loadAir(); }
    });
    Promise.all(measures.map(function (m) {
      return fetch('/api/sensors/' + (tab ? tab + '/' : '') + 'air?what=' + m.what + '&range=' + range, { credentials: 'same-origin' })
        .then(function (r) { return r.ok ? r.json() : null; })
        .catch(function () { return null; });
    })).then(function (all) {
      if (range !== airRange || !sheet || sheet.target.kind !== 'air' || sheet.tab !== tab) { return; }
      if (all.indexOf(null) >= 0) {
        // Nothing drawn yet: say so, rather than "Reading the recordings…" for good. The 15-second look asks again.
        if (!airSeries) { sheet.failed = true; paintAir(); }
        return;
      }
      if (shownMeasures()[0] !== measures[0]) { return; }
      airSeries = {};
      airSeriesRange = range;
      sheet.lineOf = tab;
      measures.forEach(function (m, i) { airSeries[m.what] = all[i]; });
      airKept[measures[0].what + tab] = { range: range, series: airSeries, at: Date.now() };
      airWaiting(false);
      paintAir();
      readAirBeside();
    });
  }

  // The tabs on either side, read ahead: a swipe draws the next one beside this one, so its line has to be there already.
  function readAirBeside() {
    var what = sheet.target.what, range = airRange, mine = sheet;
    var tabs = [0].concat(sensorsWith(what).map(function (s) { return s.number; })), here = tabs.indexOf(sheet.tab);
    [tabs[here - 1], tabs[here + 1]].forEach(function (n) {
      if (here < 0 || n == null) { return; }
      var key = what + n, had = airKept[key];
      var ask = function (range) {
        return fetch('/api/sensors/' + (n ? n + '/' : '') + 'air?what=' + what + '&range=' + range, { credentials: 'same-origin' })
          .then(function (r) { return r.ok ? r.json() : null; })
          .catch(function () { return null; });
      };
      if (airSpan[key] == null) { ask('7d').then(function (week) { if (week && week.mean) { keepSpan(key, week); } }); }
      if (had && had.range === range && Date.now() - had.at < 60000) { return; }
      ask(range).then(function (s) {
        if (!s || sheet !== mine || sheet.tab === n) { return; }
        var series = {};
        series[what] = s;
        airKept[key] = { range: range, series: series, at: Date.now() };
      });
    });
  }

  // A moment on the chart: the time, with the day too over a week; under the axis, a week's needs only the day.
  function airTime(at, range, short) {
    var d = new Date(at);
    var time = d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    if (range !== '7d') { return time; }
    var day = d.toLocaleDateString([], { weekday: 'short' });
    return short ? day : day + ' ' + time;
  }

  // Round gridlines around the values, as tight as they go: a step of 1, 2, 2.5 or 5 times a power of ten, two to
  // four steps tall, and never less than the least height (so a quiet night isn't blown up into a mountain range).
  function airAxis(lo, hi, least) {
    var mag = Math.pow(10, Math.floor(Math.log10(Math.max(hi - lo, least) / 4)));
    for (var m = mag; ; m *= 10) {
      for (var f = 0, fs = [1, 2, 2.5, 5]; f < fs.length; f++) {
        var step = fs[f] * m, y0 = Math.floor(lo / step) * step, y1 = Math.max(Math.ceil(hi / step) * step, y0 + 2 * step);
        if ((y1 - y0) / step <= 4 && y1 - y0 >= least) {
          var ticks = [];
          for (var v = y0; v <= y1 + step / 2; v += step) { ticks.push(v); }
          return ticks;
        }
      }
    }
  }

  // A line with anything shorter than its window smoothed away: each point becomes the middle value of the points up to
  // k either side of it. A step (a window opened) stays a step; a needle goes.
  function calmed(vals, k) {
    return vals.map(function (v, i) {
      if (v == null) { return null; }
      var near = [];
      for (var j = Math.max(0, i - k); j <= Math.min(vals.length - 1, i + k); j++) { if (vals[j] != null) { near.push(vals[j]); } }
      near.sort(function (a, b) { return a - b; });
      return near[Math.floor((near.length - 1) / 2)];
    });
  }

  function paintRanges() {
    offerRanges(sheet.el.querySelectorAll('.air-body [data-range]'), sheet.target.what + sheet.tab);
  }

  // How far back each chart's readings go, in ms, by what it shows and its tab ('co2' + 0 is every room's CO₂). A
  // longer range is only offered once there is more than the shorter one holds: with half an hour of readings a week
  // is one sliver at the right edge.
  var airSpan = {};
  var RANGE_MS = { '1h': 3600000, '1d': 86400000, '7d': 604800000 };

  // Whether the range at place i in RANGES is offered for the chart with this key. Until the span is known, the
  // picked range and the shorter ones are, so nothing shown is taken away again.
  function rangeOffered(i, key) {
    if (i === 0) { return true; }
    var span = airSpan[key];
    if (span == null) { return i <= RANGES.findIndex(function (r) { return r[0] === airRange; }); }
    return span > RANGE_MS[RANGES[i - 1][0]];
  }

  function offerRanges(buttons, key) {
    buttons.forEach(function (b) {
      var range = b.getAttribute('data-range');
      b.hidden = !rangeOffered(RANGES.findIndex(function (r) { return r[0] === range; }), key);
      b.setAttribute('aria-pressed', String(range === airRange));
    });
  }

  // The week's line says how far back the readings go: from the end of its first point that holds one (a point
  // covers half an hour, so a range appears at most that much late, never early).
  function keepSpan(key, week) {
    var first = week.mean.findIndex(function (v) { return v != null; });
    airSpan[key] = first < 0 ? 0 : Math.max(0, Date.now() - (week.from + (first + 1) * week.step));
  }
  // Keeps that of the tab shown. True when the picked range is no longer offered and a shorter one was picked for it.
  function noteSpan(key, week) {
    if (!week || !week.mean) { return false; }
    keepSpan(key, week);
    var at = RANGES.findIndex(function (r) { return r[0] === airRange; });
    if (rangeOffered(at, key)) { return false; }
    while (at > 0 && !rangeOffered(at, key)) { at--; }
    airRange = RANGES[at][0];
    return true;
  }

  // Asks for the week's line of a chart once per opening of its tab, to learn its span; the picked range's own
  // answer does when it is the week.
  var spanAsked = {};
  function learnSpan(key, url, then) {
    if (spanAsked[key] && Date.now() - spanAsked[key] < 600000) { return; }
    spanAsked[key] = Date.now();
    fetch(url, { credentials: 'same-origin' })
      .then(function (r) { return r.ok ? r.json() : null; })
      .catch(function () { return null; })
      .then(function (week) { if (week) { then(noteSpan(key, week)); } else { spanAsked[key] = 0; } });
  }

  function paintAir() {
    paintRanges();
    paintAirHead();
    paintAirFigures();
    var m = shownMeasures()[0], box = sheet.el.querySelector('.air-body'), plot = box.querySelector('.plot'), s = airSeries && airSeries[m.what];
    sheet.choose = paintChart(box, Object.assign({ read: readAir }, m), s, airSeriesRange, function () { });
    plot.tabIndex = sheet.choose ? 0 : -1;
    if (!s && sheet.failed) { plot.firstChild.textContent = READ_FAIL; }
    if (!sheet.choose) { return; }
    plot.setAttribute('aria-valuemax', s.mean.length - 1);
    sheet.choose(sheet.pick == null ? null : placeOf(s, sheet.pick));
  }

  // The line over the chart: what it shows, or the picked moment with its value; the whole home's CO₂ is one room's at
  // each moment: which. The header keeps saying how it is now.
  function readAir(readout, m, s, range, k, now) {
    var of = s.sensor && s.sensor[k] != null && sensorOf(s.sensor[k]), when = airTime(s.from + s.step * k, range), plot = sheet.el.querySelector('.plot');
    setHtml(readout, now ? '<span>' + m.unit + '</span>' : '<b>' + esc(when) + '</b><b>' + m.fmt(s.mean[k]) + '</b>' + (of ? '<span>' + esc(sensorName(of)) + '</span>' : ''));
    plot.setAttribute('aria-valuenow', k);
    plot.setAttribute('aria-valuetext', (now ? 'Now' : when) + ', ' + m.fmt(s.mean[k]) + (of ? ', ' + sensorName(of) : ''));
  }

  // Which point of a drawn chart is nearest a place on the screen.
  function chartPlace(svg, clientX, n) {
    var r = svg.getBoundingClientRect(), at = svg.plotAt;
    return Math.max(0, Math.min(n - 1, Math.round(((clientX - r.left) / r.width * at.w - at.left) / at.wide * (n - 1))));
  }

  // A finger or the mouse on a chart picks the moment under it.
  function touchChart(svg, n, choose) {
    svg.addEventListener('pointermove', function (e) { choose(chartPlace(svg, e.clientX, n)); });
    svg.addEventListener('pointerdown', function (e) { choose(chartPlace(svg, e.clientX, n)); });
    svg.addEventListener('pointerleave', function (e) { if (e.pointerType === 'mouse') { choose(null); } });
  }

  // One measure's chart: its band and line, and a function that puts the crosshair on a point (null for the latest).
  // Draws one series and hands back what picks a moment on it (null for the latest); keep is told each pick. The words
  // over it are m.read's to write, when the sheet has its own way to say them.
  function paintChart(el, m, s, range, keep) {
    var plot = el.querySelector('.plot');
    var readout = el.querySelector('.readout');
    if (!s) { readout.innerHTML = ''; plot.innerHTML = '<p class="note">Reading the recordings…</p>'; return null; }
    var n = s.mean.length;
    if (!s.mean.some(function (v) { return v != null; })) { readout.innerHTML = ''; plot.innerHTML = '<p class="note">Nothing recorded in this time yet.</p>'; return null; }
    var spread = m.spread !== false;
    var least = Math.min.apply(null, (spread ? s.low : s.mean).filter(function (v) { return v != null; }));
    var most = Math.max.apply(null, (spread ? s.high : s.mean).filter(function (v) { return v != null; }));
    var lo = least, hi = most;
    // A spike of a few minutes (a breath on the sensor, a hand over it) would stretch the axis far beyond everything
    // else, and a day's air became a flat line under one needle. So the axis follows the line with anything shorter
    // than ten minutes smoothed away, and the latest value; a spike that would take more than a third of the chart is
    // cut at the edge instead, with a mark where it leaves. Touching it still gives its real value.
    var last = n - 1;
    while (last > 0 && s.mean[last] == null) { last--; }
    var calm = calmed(s.mean, Math.max(1, Math.round(600000 / s.step))).concat(s.mean[last]).filter(function (v) { return v != null; });
    var calmLo = Math.min.apply(null, calm), calmHi = Math.max.apply(null, calm);
    var tall = typeof m.least === 'function' ? m.least(calmHi) : m.least, calmSpan = Math.max(calmHi - calmLo, tall);
    if (hi - calmHi > calmSpan / 2) { hi = calmHi + calmSpan * 0.1; }
    if (calmLo - lo > calmSpan / 2) { lo = calmLo - calmSpan * 0.1; }
    var marks = m.lines();
    marks.forEach(function (r) { if (r.fit) { lo = Math.min(lo, r.at); hi = Math.max(hi, r.at); } });
    var ticks = airAxis(lo, hi, tall), y0 = ticks[0], y1 = ticks[ticks.length - 1];
    // Drawn at its own size on the screen, so its words are as large on a computer as on the phone. The lines' names
    // stand in a margin of their own at the right.
    var W = Math.max(240, plot.clientWidth || 340), H = Math.round(W * 160 / 340);
    var beyondTop = marks.some(function (r) { return r.at > y1; });
    var L = 40, R = marks.length ? 14 + 6.4 * Math.max.apply(null, marks.map(function (r) { return r.name.length + (r.at > y1 || r.at < y0 ? 1.8 : 0); })) : 8;
    var T = beyondTop ? 20 : 10, B = 22, pw = W - L - R, ph = H - T - B;
    var x = function (i) { return L + (n > 1 ? i / (n - 1) : 0) * pw; };
    var y = function (v) { return T + (1 - (v - y0) / (y1 - y0)) * ph; };
    var line = '', band = '', run = [];
    var flush = function () {
      if (!run.length) { return; }
      if (spread) { band += '<path class="band" d="M' + run.map(function (i) { return x(i).toFixed(1) + ' ' + y(s.high[i]).toFixed(1); }).join('L') +
        'L' + run.slice().reverse().map(function (i) { return x(i).toFixed(1) + ' ' + y(s.low[i]).toFixed(1); }).join('L') + 'Z"/>'; }
      line += 'M' + run.map(function (i) { return x(i).toFixed(1) + ' ' + y(s.mean[i]).toFixed(1); }).join('L');
      run = [];
    };
    for (var i = 0; i < n; i++) { if (s.mean[i] == null) { flush(); } else { run.push(i); } }
    flush();
    // Where the line leaves the chart: one small arrow per spike, at its peak. Two spikes a few pixels apart (the
    // whole home's line takes each room's) share the taller one's arrow.
    var off = '';
    [true, false].forEach(function (up) {
      var of = up ? (spread ? s.high : s.mean) : (spread ? s.low : s.mean), peaks = [], peak = null;
      var beyond = function (a, c) { return up ? of[a] > of[c] : of[a] < of[c]; };
      for (var i = 0; i <= n; i++) {
        if (i < n && of[i] != null && (up ? of[i] > y1 : of[i] < y0)) {
          if (peak == null || beyond(i, peak)) { peak = i; }
        } else if (peak != null) {
          var before = peaks[peaks.length - 1];
          if (before != null && x(peak) - x(before) < 12) { if (beyond(peak, before)) { peaks[peaks.length - 1] = peak; } } else { peaks.push(peak); }
          peak = null;
        }
      }
      var edge = up ? T - 2 : T + ph + 2, tip = up ? T - 6 : T + ph + 6;
      peaks.forEach(function (k) {
        off += '<path class="off" d="M' + (x(k) - 4).toFixed(1) + ' ' + edge + 'L' + x(k).toFixed(1) + ' ' + tip + 'L' + (x(k) + 4).toFixed(1) + ' ' + edge + '">' +
          '<title>' + esc(m.fmt(of[k])) + '</title></path>';
      });
    });
    var grid = ticks.map(function (v) {
      return '<line class="grid" x1="' + L + '" x2="' + (W - R) + '" y1="' + y(v).toFixed(1) + '" y2="' + y(v).toFixed(1) + '"/>' +
        '<text x="' + (L - 6) + '" y="' + (y(v) + 4).toFixed(1) + '" text-anchor="end">' + (Math.round(v * 10) / 10).toLocaleString('en-US') + '</text>';
    }).join('');
    // The names in the margin, from the highest down, each at its line and clear of the one above it; then back up from
    // the foot, so the lowest stays on the chart. One out of range stands at the edge it lies beyond, with an arrow.
    var names = marks.map(function (r) { return { r: r, out: r.at > y1 ? 1 : r.at < y0 ? -1 : 0 }; }).sort(function (a, b) { return b.r.at - a.r.at; });
    names.forEach(function (a, k) {
      a.y = Math.max(a.out > 0 ? 10 : a.out ? T + ph + 4 : y(a.r.at) + 4, k ? names[k - 1].y + 14 : 0);
    });
    for (var k = names.length - 1, foot = T + ph + 6; k >= 0; k--) { names[k].y = foot = Math.min(names[k].y, foot); foot -= 14; }
    var refs = names.map(function (a) {
      var r = a.r, cls = (r.now ? ' now' : '') + (r.aim ? ' aim' : ''), gx = W - R + 8, tip = a.out > 0 ? -1 : 1;
      return (a.out ? '<path class="edge" d="M' + gx + ' ' + (a.y - 4 - tip * 2) + 'l3.5 ' + tip * 4 + 'l3.5 ' + -tip * 4 + '"/>'
        : '<line class="ref' + cls + '" x1="' + L + '" x2="' + (W - R + 4) + '" y1="' + y(r.at).toFixed(1) + '" y2="' + y(r.at).toFixed(1) + '"/>') +
        '<text class="ref-name' + cls + '" x="' + (gx + (a.out ? 11 : 0)) + '" y="' + a.y.toFixed(1) + '"><title>' + esc(r.name + ': ' + m.fmt(r.at)) + '</title>' + esc(r.name) + '</text>';
    }).join('');
    var axis = '<text x="' + L + '" y="' + (H - 4) + '">' + esc(airTime(s.from, range, true)) + '</text>' +
      '<text x="' + (L + pw / 2) + '" y="' + (H - 4) + '" text-anchor="middle">' + esc(airTime(s.from + s.step * n / 2, range, true)) + '</text>' +
      '<text x="' + (W - R) + '" y="' + (H - 4) + '" text-anchor="end">Now</text>';
    var clip = 'plot-' + m.what;
    plot.innerHTML = '<svg viewBox="0 0 ' + W + ' ' + H + '" role="img" aria-label="' + esc(m.label + ', ' + m.fmt(least) + ' to ' + m.fmt(most)) + '">' +
      '<clipPath id="' + clip + '"><rect x="' + L + '" y="' + (T - 1.5) + '" width="' + pw + '" height="' + (ph + 3) + '"/></clipPath>' +
      grid + refs + '<g clip-path="url(#' + clip + ')">' + band + '<path class="line" d="' + line + '"/></g>' + off + axis +
      '<line class="cross" y1="' + T + '" y2="' + (T + ph) + '" hidden/><circle class="dot" r="4" hidden/>' +
      '<rect class="hit" x="' + L + '" y="0" width="' + pw + '" height="' + H + '"/></svg>';
    var svg = plot.querySelector('svg');
    svg.plotAt = { w: W, left: L, wide: pw };
    var cross = svg.querySelector('.cross'), dot = svg.querySelector('.dot');
    var latest = last;
    // The nearest point with something recorded, either side of where the finger is.
    return function (k) {
      if (!sheet) { return; } // closed while its chart was still settling
      if (k == null || k >= n) { k = latest; }
      for (var d = 0; d < n; d++) {
        if (k - d >= 0 && s.mean[k - d] != null) { k -= d; break; }
        if (k + d < n && s.mean[k + d] != null) { k += d; break; }
      }
      if (s.mean[k] == null) { return; }
      keep(k === latest ? null : k);
      if (m.read) { m.read(readout, m, s, range, k, k === latest); }
      // The latest one is only "now" while the sensor still speaks; otherwise it says when that was.
      // One number: the faint band around the line already shows how far it swung.
      else { readout.innerHTML = '<b>' + (k === latest && n - latest < 4 ? m.now || 'Now' : esc(airTime(s.from + s.step * k, range))) + '</b><span>' + m.fmt(s.mean[k]) + '</span>' +
        // The whole home's CO₂ is one room's: which.
        (s.sensor && s.sensor[k] != null && sensorOf(s.sensor[k]) ? '<span>' + esc(sensorName(sensorOf(s.sensor[k]))) + '</span>' : ''); }
      cross.setAttribute('x1', x(k).toFixed(1)); cross.setAttribute('x2', x(k).toFixed(1)); cross.toggleAttribute('hidden', !!m.read && k === latest);
      dot.setAttribute('cx', x(k).toFixed(1)); dot.setAttribute('cy', Math.max(T, Math.min(T + ph, y(s.mean[k]))).toFixed(1)); dot.removeAttribute('hidden');
    };
  }

  // ── The speaker ──

  function takeSpeaker(next) {
    speaker = next;
    // It has done what was asked, or said why it couldn't.
    if (speakerSwitch && (!speaker.available || speaker.on === speakerSwitch.on || speaker.error)) { speakerSwitch = null; }
    render();
  }

  // ── The washer and the dryer ──
  function takeLaundry(next) {
    laundry = (next || []).filter(function (m) { return LAUNDRY[m.id]; });
    unsayMachine(false);
    render();
  }

  // A tile says how the machine is doing: the time left while it runs, its stage and when it ends below; lit in its
  // colour while it runs or holds clean laundry. Off or out of reach is normal for a machine: calm, never red.
  // The whole tile is one button that opens the machine's sheet.
  function laundryCardHtml(id) {
    var m = LAUNDRY[id];
    return '<button class="gauge wash" type="button" data-open>' +
      '<span class="gname">' + (id === 'washer' ? WASHER : DRYER) + m.name + '</span>' +
      '<span class="gval"><b>\u2013</b><small></small></span>' +
      '<span class="sub"></span></button>';
  }

  // What the machine's own fault code means, in a word or two (the full list is in its manual).
  var FAULTS = { DC: 'Door', DE: 'Door', DS: 'Door', DL: 'Door', UB: 'Uneven load', UE: 'Uneven load',
    '4C': 'No water', '4E': 'No water', '5C': 'Not draining', '5E': 'Not draining', OE: 'Too much water',
    OF: 'Too much water', HE: 'Heater', HC: 'Heater', TE: 'Heat sensor', LE: 'Water leak', LC: 'Water leak' };

  // How a machine is doing, worked out once for its tile, its drawing and the plan's laundry square: off or out of
  // reach, running, paused or holding finished laundry (the dryer tumbling it now and then, its Wrinkle Prevent, until
  // the door opens); how far along (0 to 1: the machine's own figure during a cycle,
  // else the place of its stage among its stages); when it ends; and its fault in a word or two.
  function machineNow(m) {
    var info = LAUNDRY[m.id], reach = !!m.available;
    var running = reach && m.state === 'running', paused = reach && m.state === 'paused';
    var done = reach && m.state === 'finished';
    var busy = running || paused;
    var at = info.phases.indexOf(m.phase);
    var own = busy && m.detail && m.detail.progress != null ? m.detail.progress / 100 : null;
    var progress = done ? 1 : !busy ? 0 : own != null ? own : at < 0 ? 0 : (at + 0.5) / info.phases.length;
    return {
      reach: reach, off: !reach || m.state === 'off', idleWord: !reach ? 'Out of reach' : m.state === 'off' ? 'Off' : 'Ready', running: running, paused: paused, done: done, busy: busy, at: at,
      tumbling: done && !!(m.detail && m.detail.wrinklePrevent),
      progress: Math.max(0, Math.min(1, progress)),
      ends: busy && m.finishAt ? new Date(m.finishAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }) : '',
      fault: reach && m.error ? (FAULTS[String(m.error).toUpperCase()] || 'Error ' + m.error) : ''
    };
  }

  // A machine as a few thin lines, drawn after the real one so it is known at a glance. The washer (a
  // front loader): the detergent drawer top left with its grip, the dial, the display with its row of keys, the big
  // door with its dark ring, the drain filter's cover bottom right. The dryer (a heat pump): the
  // water tank's drawer top left, the dial, the display, the door, the heat exchanger's flap bottom left. The ring
  // round the door fills as the cycle runs (the --p its holder carries, see paintMachineArt); a tick fills the door
  // once the laundry is done. Lines only, in the colour of the text around it: the holder's state colours it.
  // Shared with the machine's own sheet: 'washer' or 'dryer' in, the drawing out.
  function machineArt(id) {
    var washer = id === 'washer';
    return '<svg class="mart mart-' + id + '" viewBox="0 0 120 168" aria-hidden="true">' +
      '<rect x="3" y="3" width="114" height="162" rx="9"/><path d="M3 38h114"/>' +
      '<rect x="11" y="11" width="34" height="19" rx="3"/>' +
      (washer ? '<path d="M19 24.5h18"/>'
        : '<path d="M28 15.5c-2.3 2.7-3.4 4.5-3.4 5.9a3.4 3.4 0 0 0 6.8 0c0-1.4-1.1-3.2-3.4-5.9z"/>') +
      '<circle cx="62" cy="20.5" r="9.5"/><path d="M62 14.5v4.5"/>' +
      '<rect x="80" y="11" width="29" height="12" rx="2.5"/>' +
      '<path class="m-keys" d="' + (washer ? 'M82.5 30h.01M90 30h.01M97.5 30h.01M105 30h.01' : 'M86 30h.01M94.5 30h.01M103 30h.01') + '"/>' +
      '<circle cx="60" cy="100" r="44"/><circle class="m-track" cx="60" cy="100" r="37.5"/>' +
      '<path class="m-ring" pathLength="100" d="M60 62.5a37.5 37.5 0 1 1-.01 0"/>' +
      '<circle class="m-door" cx="60" cy="100" r="31"/><path class="m-check" d="M47 101l9 9 17-19"/>' +
      (washer ? '<rect x="93" y="151" width="15" height="7" rx="2"/>'
        : '<rect x="11" y="148" width="30" height="10" rx="2"/><path d="M16 153h9"/>') +
      '</svg>';
  }

  // Sets a machine's state on whatever holds its drawing: is-off (off or out of reach: greyed), is-running, is-paused,
  // is-done (is-tumbling too while the dryer's Wrinkle Prevent turns the load), is-fault, the machine's colour (--c) and how far along it is (--p, 0 to 1), which the ring is drawn from.
  function paintMachineArt(el, m) {
    var n = machineNow(m);
    el.classList.toggle('is-off', n.off);
    el.classList.toggle('is-running', n.running);
    el.classList.toggle('is-paused', n.paused);
    el.classList.toggle('is-done', n.done);
    el.classList.toggle('is-tumbling', n.tumbling);
    el.classList.toggle('is-fault', !!n.fault);
    el.style.setProperty('--c', LAUNDRY[m.id].tint);
    el.style.setProperty('--p', n.progress.toFixed(3));
  }

  // The phone's laundry card: the dryer above the washer, as the two are often stacked. Each is its drawing with the minutes
  // left in the door, and under it its name and how it is doing (when it ends, Paused, Done, a fault). A tap opens the
  // machine's own sheet (openMachine): a sheet, never another page, so the way back is a swipe.
  var washCard = null;
  function machHtml(id) {
    return '<button type="button" class="mach" data-machine="' + id + '" aria-label="' + LAUNDRY[id].name + '">' +
      '<span class="mdraw"><span class="mfig">' + machineArt(id) + '<span class="mleft" hidden></span></span></span>' +
      '<span class="minfo"><span class="mname">' + LAUNDRY[id].name + '</span><span class="mnow"></span></span></button>';
  }

  // The machines as they stand: the dryer first, on top of the washer.
  function stacked() {
    return (laundry || []).slice().sort(function (a, b) { return (a.id === 'dryer' ? 0 : 1) - (b.id === 'dryer' ? 0 : 1); });
  }

  function paintWash() {
    var tints = [], done = true;
    stacked().forEach(function (m) {
      var el = laundryCards[m.id];
      if (!el) { return; }
      var n = machineNow(m), left = n.busy && m.minutesLeft != null;
      paintMachineArt(el.querySelector('.mfig'), m);
      setHtml(el.querySelector('.mleft'), left ? leftHtml(m.minutesLeft) : '');
      el.querySelector('.mleft').hidden = !left;
      el.querySelector('.mleft').classList.toggle('long', left && m.minutesLeft >= 600);
      setHtml(el.querySelector('.mnow'), n.fault ? tag(n.fault, true)
        : n.paused ? tag('Paused')
        : n.running ? (n.ends ? '<span class="ends">' + CLOCK + esc(n.ends) + '</span>' : state('Running', true))
        : n.tumbling ? state('Wrinkle Prevent', true) : n.done ? state('Done', true) : state(n.idleWord));
      el.classList.toggle('faulty', !!n.fault);
      el.style.setProperty('--c', LAUNDRY[m.id].tint);
      if (n.running || n.done) { tints.push(LAUNDRY[m.id].tint); done = done && n.done; }
    });
    var lit = tints.length > 0;
    washCard.style.setProperty('--c', lit ? tints[0] : 'var(--soft)');
    washCard.style.setProperty('--glow', lit ? '0.45' : '0');
    // With both lit, each colour stands behind its own machine: --flow (app.css) runs the way the two are laid out.
    var theme = !lit ? 'none' : tints.length < 2 ? pools(spread(tints), done ? 40 : 55)
      : halves(tints[0], tints[1], done ? 40 : 55, 'var(--flow)');
    if (washCard.themeKey !== theme) { washCard.themeKey = theme; washCard.style.setProperty('--theme', theme); }
    washCard.classList.toggle('lit', lit);
    washCard.classList.toggle('afar', stacked().some(function (m) { return !m.available; }));
  }

  // The laundry square on the plan, where the machines stand: lit in their colour while one runs or holds finished
  // laundry, grey glass otherwise.
  function paintWashSpot() {
    var b = planEl && planEl.querySelector('.pwash');
    if (!b) { return; }
    var tints = stacked().filter(function (m) { if (!LAUNDRY[m.id]) { return false; } var n = machineNow(m); return n.running || n.done; })
      .map(function (m) { return LAUNDRY[m.id].tint; });
    b.classList.toggle('lit', tints.length > 0);
    if (tints.length) { litLook(b, tints, 160); }
  }

  function paintLaundry() {
    paintWashSpot();
    if (washCard) { paintWash(); return; }
    (laundry || []).forEach(function (m) {
      var el = laundryCards[m.id];
      if (!el) { return; }
      var info = LAUNDRY[m.id], n = machineNow(m);
      setHtml(el.querySelector('.gval'), n.busy && m.minutesLeft != null ? leftHtml(m.minutesLeft)
        : '<b>' + (n.busy ? '\u2013' : n.done ? 'Done' : n.idleWord) + '</b>');
      // The stages as a strip, the one it is in lit: a glance says how far along it is.
      var steps = '<span class="steps" aria-hidden="true">' + info.phases.map(function (p, i) {
        return '<i' + (i < n.at ? ' class="past"' : i === n.at ? ' class="now"' : '') + '></i>';
      }).join('') + '</span>';
      var sub = n.fault ? tag(n.fault, true)
        : n.paused ? steps + tag('Paused')
        : n.running ? steps + (n.ends ? '<span class="ends">' + CLOCK + esc(n.ends) + '</span>' : '')
        : n.tumbling ? tag('Wrinkle Prevent') : '';
      setHtml(el.querySelector('.sub'), sub);
      var lit = n.running || n.done;
      el.style.setProperty('--c', lit ? info.tint : 'var(--soft)');
      el.style.setProperty('--glow', lit ? '0.45' : '0');
      var theme = lit ? pools(spread([info.tint]), n.done ? 40 : 55) : 'none';
      if (el.themeKey !== theme) { el.themeKey = theme; el.style.setProperty('--theme', theme); }
      el.classList.toggle('lit', lit);
      el.classList.toggle('away', n.off);
      el.querySelector('.gauge').classList.toggle('bad', !!n.fault);
    });
  }

  // ── The washer's and the dryer's sheet ──
  // A tap on a machine's tile opens everything about it, in three segments: Now (how it is doing, start and stop, what
  // it needs from you), Programs (the presets, the settings of what is on its dial, every program) and Care (cleaning,
  // what the cycles used, the machine's own settings). It opens on Programs while there is something to pick and on Now
  // otherwise; in a wide window Now stands at the left all the time. It is built once when it
  // opens; every report from the machine after that (one a minute while it runs) only changes what is already there, so
  // a finger on a button is never cut off and nothing that is moving starts again.

  // The machine with this id as it last reported, or null once it has gone from the list.
  function machine(id) { return (laundry || []).filter(function (m) { return m.id === id; })[0] || null; }

  var PLAY = '<svg viewBox="0 0 12 12" aria-hidden="true"><path d="M3 1.6v8.8L10.4 6z"/></svg>';
  var PAUSE = '<svg viewBox="0 0 12 12" aria-hidden="true"><rect x="2.2" y="1.8" width="2.8" height="8.4" rx=".9"/><rect x="7" y="1.8" width="2.8" height="8.4" rx=".9"/></svg>';
  var STOP = '<svg viewBox="0 0 12 12" aria-hidden="true"><rect x="2.2" y="2.2" width="7.6" height="7.6" rx="1.6"/></svg>';
  var THERMO = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 3a2.2 2.2 0 0 0-2.2 2.2v8.3a4.2 4.2 0 1 0 4.4 0V5.2A2.2 2.2 0 0 0 12 3z"/><path d="M12 9.5v6.2"/></svg>';
  var SPIN = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 12a8 8 0 1 1-2.5-5.8"/><path d="M20.2 3.8v4.6h-4.6"/></svg>';
  var WAVES = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 9.2q3-2.8 6 0t6 0 6 0M3 15.6q3-2.8 6 0t6 0 6 0"/></svg>';
  var DROP = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 3.4c3.2 3.8 5.4 6.6 5.4 9.6a5.4 5.4 0 0 1-10.8 0c0-3 2.2-5.8 5.4-9.6z"/></svg>';
  var HOURS = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="8.5"/><path d="M12 7.4V12l3 2"/></svg>';
  var SHIRT = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M8.6 3.6 3.8 6.4l1.9 3.5L8 8.8V20h8V8.8l2.3 1.1 1.9-3.5-4.8-2.8a3.4 3.4 0 0 1-6.8 0z"/></svg>';
  // On a preset's tile: a drop for the detergent and a flower for the softener (each crossed out where none goes in),
  // and a weight for the most it takes.
  var PETALS = '<path d="M12 11C9.4 9.4 9.4 5 12 3.4c2.6 1.6 2.6 6 0 7.6z"/><path d="M13 12c1.6-2.6 6-2.6 7.6 0-1.6 2.6-6 2.6-7.6 0z"/>' +
    '<path d="M12 13c2.6 1.6 2.6 6 0 7.6-2.6-1.6-2.6-6 0-7.6z"/><path d="M11 12c-1.6 2.6-6 2.6-7.6 0 1.6-2.6 6-2.6 7.6 0z"/>';
  var FLOWER = '<svg viewBox="0 0 24 24" aria-hidden="true">' + PETALS + '</svg>';
  var NO_DROP = '<svg viewBox="0 0 24 24" aria-hidden="true"><g opacity=".45"><path d="M12 3.4c3.2 3.8 5.4 6.6 5.4 9.6a5.4 5.4 0 0 1-10.8 0c0-3 2.2-5.8 5.4-9.6z"/></g><path d="M4.6 19.4 19.4 4.6"/></svg>';
  var NO_FLOWER = '<svg viewBox="0 0 24 24" aria-hidden="true"><g opacity=".45">' + PETALS + '</g><path d="M4.6 19.4 19.4 4.6"/></svg>';
  var WEIGHT = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M7.6 9.4h8.8l2.8 10.2H4.8z"/><path d="M9.5 9.4a2.5 2.5 0 1 1 5 0"/></svg>';
  var SPIRAL = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M10 13.5a2 2 0 0 1 4 0a4.5 4.5 0 0 1-9 0a7 7 0 0 1 14 0"/></svg>';
  // The sheet's segments: a dial for the programs, a shine for looking after the machine (Now wears the machine itself).
  var KNOB = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="13" r="6.5"/><path d="M12 13V8.8M12 3v.01M4.9 5.9v.01M19.1 5.9v.01"/></svg>';
  var SHINE = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M10 5.5c.9 4 2.5 5.6 6.5 6.5-4 .9-5.6 2.5-6.5 6.5-.9-4-2.5-5.6-6.5-6.5 4-.9 5.6-2.5 6.5-6.5zM18.5 3v4M16.5 5h4M19 16.5v3M17.5 18h3"/></svg>';
  // The "More" fold's own small arrow, pointing down. It has its own name: as a second CHEVRON it replaced the arrow
  // beside every card's and sheet's heading with this one.
  var MORE_DOWN = '<svg viewBox="0 0 12 12" aria-hidden="true"><path d="M2.8 4.4 6 7.6l3.2-3.2"/></svg>';
  // How dry a dryer preset dries, as one, two or three bars rather than a word.
  function levelBars(n) {
    var bar = function (i, x, y, h) { return '<rect' + (i > n ? ' class="o"' : '') + ' x="' + x + '" y="' + y + '" width="5" height="' + h + '" rx="1.2"/>'; };
    return '<svg class="bars" viewBox="0 0 24 24" aria-hidden="true">' + bar(1, 2.5, 13, 7) + bar(2, 9.5, 8.5, 11.5) + bar(3, 16.5, 4, 16) + '</svg>';
  }
  // A preset's picture, by the name the server gives it: line drawings in a 48-unit box, drawn 44 points large. "t" is
  // a tinted fill (a coloured shirt is told from a white one by its filled body, not by a colour), "f" a solid one.
  var TEE = 'M17 8 6 14.5l4 7.5 4-2V40h20V20l4 2 4-7.5L31 8a7 7 0 0 1-14 0z';
  var BOLT_MARK = '<path class="f" d="M43 1l-6.5 8.5H41L39 16l7-9h-4.5z"/>';
  var picture = function (inner) { return '<svg viewBox="0 0 48 48" aria-hidden="true">' + inner + '</svg>'; };
  var PRESET_ICONS = {
    towel: picture('<path d="M40 13H14a5.5 5.5 0 0 0 0 11h26M14 24a5.5 5.5 0 0 0 0 11h26V13"/><path d="M30 13v22M35 13v22"/>'),
    tee: picture('<path d="' + TEE + '"/>'),
    'tee-quick': picture('<g transform="translate(-3 5)"><path d="' + TEE + '"/></g>' + BOLT_MARK),
    'tee-colour': picture('<path class="t" d="' + TEE + '"/><path d="' + TEE + '"/>'),
    'tee-colour-quick': picture('<g transform="translate(-3 5)"><path class="t" d="' + TEE + '"/><path d="' + TEE + '"/></g>' + BOLT_MARK),
    underwear: picture('<path d="M8 13h32v9c-7.5 1-11.5 6-12.5 14h-7C19.5 28 15.5 23 8 22z"/><path d="M8 18h32"/>'),
    rinse: picture('<path d="M22 31a3.25 3.25 0 0 1 6.5 0a6.5 6.5 0 0 1-13 0a9.75 9.75 0 0 1 19.5 0a12 12 0 0 1-24 0"/>' +
      '<path d="M15 5c2.2 2.7 3.6 4.7 3.6 6.6a3.6 3.6 0 0 1-7.2 0c0-1.9 1.4-3.9 3.6-6.6z"/><path d="M32 4c2.2 2.7 3.6 4.7 3.6 6.6a3.6 3.6 0 0 1-7.2 0c0-1.9 1.4-3.9 3.6-6.6z"/>'),
    bed: picture('<path d="M6 11v27M6 31h36v7M42 31v-5a4 4 0 0 0-4-4H21v9"/><rect x="10" y="23.5" width="8" height="5" rx="2"/>'),
    jersey: picture('<path d="M15 6c0 6.5 2.5 9 9 9s9-2.5 9-9h5c0 5 1.2 8.2 4 10v24H6V16c2.8-1.8 4-5 4-10z"/><path d="M20.5 24h7L23 35"/>'),
    mat: picture('<rect x="9" y="15" width="30" height="18" rx="2"/><rect x="14" y="20" width="20" height="8" rx="1"/><path d="M9 18H5M9 24H5M9 30H5M39 18h4M39 24h4M39 30h4"/>'),
    shoe: picture('<path d="M6 15h8.5l3 5.5 11 5c7.5 1.2 12.5 3.3 13.5 6.5v4H6z"/><path d="M6 31.5h35.5M19.5 21.5 17 25M24 23.5 21.5 27"/>'),
    // "The same again", for a program that is none of the presets: a circular arrow.
    again: picture('<path d="M40 24a16 16 0 1 1-5-11.6"/><path d="M40.4 7.6v9.2h-9.2"/>')
  };
  // Small marks inside a chip: a clock for "since when", a padlock for the child lock.
  var SINCE = '<svg viewBox="0 0 12 12" aria-hidden="true"><circle cx="6" cy="6" r="4.4" fill="none" stroke="currentColor" stroke-width="1.4"/>' +
    '<path d="M6 3.6V6l1.7 1.1" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"/></svg>';
  var PADLOCK = '<svg viewBox="0 0 12 12" aria-hidden="true"><rect x="2.4" y="5.2" width="7.2" height="5.4" rx="1.3"/>' +
    '<path d="M3.9 5.2V3.9a2.1 2.1 0 0 1 4.2 0v1.3" fill="none" stroke="currentColor" stroke-width="1.4"/></svg>';

  // The time a cycle has left, as a machine's door and tile show it: "45m", "2h 05m", "1h 00m". The minutes keep two
  // digits once there are hours, so the width holds still as it counts down. Hours and minutes are a group each, so a
  // small door can stack them (app.css).
  function leftHtml(min) {
    var h = Math.floor(min / 60), m = min % 60;
    return (h ? '<span><b>' + h + '</b><small>h</small></span>' : '') +
      '<span><b>' + (h ? ('0' + m).slice(-2) : m) + '</b><small>m</small></span>';
  }
  // How long something takes, worded as the time left is: "45m", "1h", "1h 30m", "2h 05m"; and the same for a screen reader.
  function hoursMinutes(min) {
    return min < 60 ? min + 'm' : Math.floor(min / 60) + 'h' + (min % 60 ? ' ' + ('0' + min % 60).slice(-2) + 'm' : '');
  }
  function spokenTime(min) {
    var h = Math.floor(min / 60), m = min % 60;
    return (h ? h + (h === 1 ? ' hour' : ' hours') : '') + (h && m ? ' ' : '') + (m || !h ? m + (m === 1 ? ' minute' : ' minutes') : '');
  }
  // A moment as the clock time; with the day in front once it is not today ("Sat 14:32"), or the date after a week.
  function whenShort(ms) {
    var d = new Date(ms), now = new Date();
    var time = d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    if (d.toDateString() === now.toDateString()) { return time; }
    if (now - d < 6 * 864e5) { return d.toLocaleDateString([], { weekday: 'short' }) + ' ' + time; }
    return d.toLocaleDateString([], { day: 'numeric', month: 'short' });
  }
  // The machines word their choices as one run of letters ("RinseHold"): spaced and in lower case for a person.
  function plainWord(v) {
    var s = String(v).replace(/([a-z])([A-Z])/g, '$1 $2');
    return s.charAt(0) + s.slice(1).toLowerCase();
  }
  // What a cycle used: watt-hours while it is still little, then kWh with one decimal.
  function cycleEnergy(wh) { return wh < 100 ? Math.round(wh) + ' Wh' : (wh / 1000).toFixed(1) + ' kWh'; }

  // Each setting of a program: its name, a small picture, and its choices worded for a person.
  var MACHINE_SETTINGS = {
    temperature: { name: 'Temperature', icon: THERMO, word: function (v) { return /^\d+$/.test(v) ? v + '°' : plainWord(v); } },
    spin: { name: 'Spin', unit: 'rpm', icon: SPIRAL, word: plainWord },
    rinses: { name: 'Rinses', icon: WAVES, word: plainWord },
    dryLevel: { name: 'Dryness', icon: DROP, word: plainWord },
    // "00:00:00" is the machine's way of saying the program decides how long.
    dryTime: { name: 'Time', icon: HOURS, word: function (v) {
      var p = /^(\d+):(\d+):(\d+)$/.exec(v);
      if (!p) { return plainWord(v); }
      var min = +p[1] * 60 + +p[2];
      return min ? hoursMinutes(min) : 'Auto';
    } },
    wrinklePrevent: { name: 'Anti-crease', icon: SHIRT, word: plainWord }
  };
  // The machine's own settings, which stay whatever program is on; shown in this order, and only the ones known here.
  var MACHINE_OPTIONS = {
    stayConnect: { name: 'Stay connected', word: plainWord },
    // Minutes after the end at which the machine reminds that the laundry is still inside; 0 is no reminder.
    takeOut: { name: 'Take-out reminder', word: function (v) { return /^\d+$/.test(v) ? (+v ? hoursMinutes(+v) : 'Off') : plainWord(v); } },
    sound: { name: 'Button sound', word: function (v) { return v === 'Med' ? 'Medium' : plainWord(v); } },
    melody: { name: 'Finish melody', word: plainWord },
    dampAlert: { name: 'Damp alert', word: plainWord },
    drumLight: { name: 'Drum light', word: plainWord },
    welcome: { name: 'Welcome lighting', word: plainWord },
    bubbleSoak: { name: 'Bubble soak', word: plainWord },
    preWash: { name: 'Pre-wash', word: plainWord },
    intensive: { name: 'Intensive', word: plainWord }
  };
  var MACHINE_OPTION_ORDER = ['stayConnect', 'takeOut', 'sound', 'melody', 'dampAlert', 'drumLight', 'welcome', 'bubbleSoak', 'preWash', 'intensive'];
  // A cycle's stages by name, and what the machine is doing in each.
  var STAGE_NAMES = { weighing: 'Weigh', wash: 'Wash', rinse: 'Rinse', spin: 'Spin', dry: 'Dry', cool: 'Cool' };
  var STAGE_DOING = { weighing: 'Weighing', wash: 'Washing', rinse: 'Rinsing', spin: 'Spinning', dry: 'Drying', cool: 'Cooling' };

  // A preset is a program together with its settings, picked for one kind of load. It counts as the one on the machine
  // while the machine's program is the preset's and every setting the preset fixes stands at the preset's value.
  function presetOn(p, d) {
    if (!d || !d.course || String(d.course).toUpperCase() !== String(p.code).toUpperCase()) { return false; }
    return (p.uses || []).every(function (u) {
      var s = (d.settings || []).filter(function (x) { return x.key === u.key; })[0];
      return !!s && s.value === u.value;
    });
  }

  // What the page has just asked of each machine and the machine has not yet shown in a report: an action, a preset,
  // a program, a setting, the rinse switch, "cleaned", on or off. Shown with a waiting look, never as if it had already
  // happened; each ask ends when the machine's report shows it, or after PENDING_MS. A preset is a program and then
  // its settings, one after the other, so the machine takes longer to show all of it.
  // Switched on or off, the dryer can take some seconds to say so.
  var PENDING_MS = 8000, PRESET_MS = 15000, POWER_MS = 30000;
  var machineAsks = {};
  function asks(id) {
    return machineAsks[id] || (machineAsks[id] = { act: null, preset: null, program: null, set: {}, rinse: null, cleaned: null, power: null });
  }

  // The dryer turning its finished load on Wrinkle Prevent, for hours if nobody comes: it can be stopped, and lets go
  // of it (some 5 seconds) before it takes anything else.
  function tumbling(m) { return m.available && m.state === 'finished' && !!(m.detail && m.detail.wrinklePrevent); }

  function settleAsks(m) {
    var a = asks(m.id), now = Date.now(), d = m.detail;
    var busy = m.available && (m.state === 'running' || m.state === 'paused');
    if (a.act && (now > a.act.until || !m.available ||
        (a.act.what === 'stop' ? !busy && !tumbling(m) : a.act.what === 'pause' ? m.state !== 'running' : m.state === 'running'))) { a.act = null; }
    if (a.program && (now > a.program.until || (d && d.course && d.course.toUpperCase() === a.program.code.toUpperCase()))) { a.program = null; }
    if (a.preset) {
      var asked = (m.presets || []).concat(m.again ? [m.again] : []).filter(function (p) { return p.id === a.preset.id; })[0];
      if (now > a.preset.until || !asked || presetOn(asked, d)) { a.preset = null; }
    }
    if (a.power && (now > a.power.until || (m.available && m.state !== 'off') === a.power.value)) { a.power = null; }
    var all = ((d && d.settings) || []).concat((d && d.options) || []);
    Object.keys(a.set).forEach(function (k) {
      var s = all.filter(function (x) { return x.key === k; })[0];
      if (now > a.set[k].until || (s && s.value === a.set[k].value)) { delete a.set[k]; }
    });
    if (a.rinse && (now > a.rinse.until || m.rinseAfter === a.rinse.value)) { a.rinse = null; }
    if (a.cleaned && (now > a.cleaned.until || !(m.care && m.care.due))) { a.cleaned = null; }
    return a;
  }

  function repaintMachine() { if (sheet && sheet.target.kind === 'machine') { paintMachine(); } }

  // The last refusal from a machine, while the banner still shows it.
  var machineSaid = null, MACHINE_SAID_MS = 15000;
  function machineKey(m) { return m ? [m.available, m.state, m.phase, m.program].join('|') : ''; }
  function unsayMachine(now) {
    if (!machineSaid) { return; }
    var p = $('problem');
    if (p.hidden || p.textContent !== machineSaid.text) { machineSaid = null; return; }
    if (now || machineKey(machine(machineSaid.id)) !== machineSaid.was) {
      machineSaid = null;
      problem(null);
    }
  }

  // Sends one thing to a machine: `put` notes it as waiting, `drop` takes that note back if the server refuses, and
  // the reason is shown. The sheet is looked at again when the wait runs out, so a machine that never answers does
  // not leave its button waiting for good.
  // A refusal is about the machine as it was at the tap: it goes away once the machine's report moves on (it let go
  // of its cycle, started, switched off) or after MACHINE_SAID_MS, never left standing over a machine that runs again.
  function tellMachine(id, body, put, drop, wait) {
    put();
    post('/api/laundry/' + id, body).catch(function (e) {
      drop();
      var said = String(e.message).replace('the lights', 'the ' + id);
      problem(said);
      var note = machineSaid = { id: id, text: said, was: machineKey(machine(id)) };
      setTimeout(function () { if (machineSaid === note) { unsayMachine(true); } }, MACHINE_SAID_MS);
      repaintMachine();
    });
    setTimeout(repaintMachine, (wait || PENDING_MS) + 60);
    repaintMachine();
  }

  // A tap on any button in the sheet's body.
  function machineTap(id, b) {
    var m = machine(id), a = asks(id), entry;
    if (!m) { return; }
    var turning = tumbling(m), until = Date.now() + (turning ? POWER_MS : PENDING_MS);
    if (b.hasAttribute('data-more')) {
      // Unfolds or folds the less used presets; nothing is sent.
      sheet.more = !sheet.more;
      repaintMachine();
    } else if (b.hasAttribute('data-fold')) {
      // Unfolds or folds the settings of the program on the dial ("sets") or the machine's own ("own"); nothing is sent.
      var part = b.getAttribute('data-fold');
      sheet[part] = !sheet[part];
      repaintMachine();
    } else if (b.hasAttribute('data-play')) {
      // The play button on the square the machine stands on. Without Smart Control on at the machine nothing can be
      // started from here: the line that says so answers instead of a question.
      if (!m.remoteStart) { nudgeHelp(id); return; }
      var stands = sheet.playing;
      if (stands) { askStart(id, stands, b); }
    } else if (b.hasAttribute('data-act') && b.getAttribute('data-act') !== 'stop' && !turning && m.state !== 'running' && m.state !== 'paused') {
      // Start, under what is on the dial: the same question as the square's play button, for the preset the machine
      // stands on, else for the program on the dial.
      askStart(id, sheet.playing || dialAsPreset(m), b);
    } else if (b.hasAttribute('data-act')) {
      // Resume is the machine's "start" again.
      var what = turning || b.getAttribute('data-act') === 'stop' ? 'stop' : m.state === 'running' ? 'pause' : 'start';
      entry = { what: what, until: until,
        label: what === 'stop' ? 'Stopping…' : what === 'pause' ? 'Pausing…' : m.state === 'paused' ? 'Resuming…' : 'Starting…' };
      tellMachine(id, { action: what }, function () { a.act = entry; }, function () { if (a.act === entry) { a.act = null; } }, until - Date.now());
    } else if (b.hasAttribute('data-preset')) {
      var pid = b.getAttribute('data-preset');
      // The square tapped last is the one that gets the play button when two stand for the same thing.
      sheet.tapped = pid;
      // The preset already on the machine, or the one already being waited for: nothing to send.
      if (a.preset ? a.preset.id === pid : b.getAttribute('aria-pressed') === 'true') { repaintMachine(); return; }
      var takes = turning ? POWER_MS : PRESET_MS;
      entry = { id: pid, until: Date.now() + takes };
      // "Same again" needs no name: the server knows what the machine last ran.
      tellMachine(id, pid === 'again' ? { action: 'again' } : { action: 'preset', code: pid },
        function () { a.preset = entry; }, function () { if (a.preset === entry) { a.preset = null; } }, takes);
    } else if (b.hasAttribute('data-code')) {
      var code = b.getAttribute('data-code');
      // The program already on the dial, or the one already being waited for: nothing to send.
      if (a.program ? a.program.code === code : b.getAttribute('aria-pressed') === 'true') { return; }
      entry = { code: code, until: until };
      tellMachine(id, { action: 'program', code: code }, function () { a.program = entry; }, function () { if (a.program === entry) { a.program = null; } }, until - Date.now());
    } else if (b.hasAttribute('data-value')) {
      var key = b.parentNode.getAttribute('data-key'), value = b.getAttribute('data-value');
      if (a.set[key] ? a.set[key].value === value : b.getAttribute('aria-pressed') === 'true') { return; }
      entry = { value: value, until: until };
      tellMachine(id, { action: 'set', setting: key, value: value }, function () { a.set[key] = entry; }, function () { if (a.set[key] === entry) { delete a.set[key]; } });
    } else if (b.hasAttribute('data-cleaned')) {
      if (a.cleaned) { return; }
      entry = { until: until };
      tellMachine(id, { action: 'cleaned' }, function () { a.cleaned = entry; }, function () { if (a.cleaned === entry) { a.cleaned = null; } });
    } else if (b.hasAttribute('data-rinse')) {
      // A switch shows where it was put at once, as the app's other switches do, and goes back if that is refused.
      var to = !(a.rinse ? a.rinse.value : m.rinseAfter === true);
      entry = { value: to, until: until };
      tellMachine(id, { action: 'rinseAfter', value: to ? 'on' : 'off' }, function () { a.rinse = entry; }, function () { if (a.rinse === entry) { a.rinse = null; } });
    }
  }

  // The power button in the sheet's head, on a machine that can be switched on and off from afar.
  function machinePower(id) {
    var m = machine(id), a = asks(id);
    if (!m || a.power) { return; }
    // In the middle of a cycle the machine takes no switching off: said here at once rather than refused after the wait.
    if (m.available && (m.state === 'running' || m.state === 'paused')) { sheetNote('Stop the ' + id + ' first'); return; }
    var entry = { value: !(m.available && m.state !== 'off'), until: Date.now() + POWER_MS };
    tellMachine(id, { action: 'power', value: entry.value ? 'on' : 'off' }, function () { a.power = entry; }, function () { if (a.power === entry) { a.power = null; } }, POWER_MS);
  }

  // What a preset sets on the machine, each as a small picture with its number on the button and in words for a
  // screen reader. A setting not listed here is left off the button rather than guessed at.
  var PRESET_SETS = {
    temperature: function (v) { return /^\d+$/.test(v) ? [THERMO + v + '°', v + ' degrees'] : [THERMO + esc(plainWord(v)), plainWord(v).toLowerCase() + ' wash']; },
    spin: function (v) { return [SPIRAL + esc(plainWord(v)), /^\d+$/.test(v) ? v + ' spin' : plainWord(v).toLowerCase()]; },
    rinses: function (v) { return [WAVES + esc(v), v + (v === '1' ? ' rinse' : ' rinses')]; },
    dryLevel: function (v) {
      var n = { Less: 1, Normal: 2, More: 3 }[v];
      return [n ? levelBars(n) : DROP + esc(plainWord(v)), 'dryness ' + plainWord(v).toLowerCase()];
    },
    // "01:30:00" as 1:30.
    dryTime: function (v) {
      var p = /^(\d+):(\d+):(\d+)$/.exec(v), min = p ? +p[1] * 60 + +p[2] : 0;
      return min ? [HOURS + Math.floor(min / 60) + ':' + p[2], spokenTime(min)] : null;
    },
    wrinklePrevent: function (v) { return v === 'On' ? [SHIRT, 'anti-crease'] : null; }
  };

  // What a preset sets and what goes in, as small pictures with their numbers and no words: the settings on one row;
  // with doses, the amounts on a second (the most it takes, the detergent, the softener; a struck picture where none
  // goes in). `line` is all of it in one row, `say` the same in words for a screen reader.
  function presetFacts(p) {
    var sets = '', amounts = '', say = [];
    var item = function (inner) { return '<span>' + inner + '</span>'; };
    if (p.program && p.program !== p.name) { say.push(p.program); }
    (p.uses || []).forEach(function (u) {
      var made = PRESET_SETS[u.key] && u.value != null && u.value !== 'None' ? PRESET_SETS[u.key](String(u.value)) : null;
      if (made) { sets += item(made[0]); say.push(made[1]); }
    });
    if (p.load) { amounts += item(WEIGHT + esc(p.load)); say.push('up to ' + p.load); }
    var doses = p.detergent != null || p.softener != null;
    if (p.detergent === 'None') { amounts += item(NO_DROP); say.push('no detergent'); }
    else if (p.detergent) { amounts += item(DROP + esc(p.detergent)); say.push(p.detergent + ' detergent'); }
    if (p.softener === 'None') { amounts += item(NO_FLOWER); say.push('no softener'); }
    else if (p.softener) { amounts += item(FLOWER + esc(p.softener)); say.push(p.softener + ' softener'); }
    // The note ("No heat") is said, not drawn: on the button the struck picture already says it.
    if (p.note && say.join(' ').toLowerCase().indexOf(p.note.toLowerCase()) < 0) { say.push(p.note); }
    return { rows: doses ? [sets, amounts] : [sets + amounts], line: sets + amounts, say: say };
  }
  // A preset's picture by its name; one the page does not know gets the machine's own.
  function presetPicture(p, id) { return PRESET_ICONS[p.icon] || (id === 'washer' ? WASHER : DRYER); }

  // A preset's square: a button over all of it (its picture, its name under it, its rows of settings at the bottom)
  // that puts the preset on the machine, and over the picture a round play button that only shows once the machine
  // stands on this preset. "Same again" (what the machine last ran) is built the same, with a small arrow in its corner.
  function presetHtml(p, id, last) {
    var f = presetFacts(p), again = p.id === 'again';
    var label = (again || last ? 'Same again: ' : '') + p.name + (f.say.length ? ': ' + f.say.join(', ') : '');
    return '<div class="m-preset">' +
      '<button class="m-pbtn" type="button" data-preset="' + esc(p.id) + '" aria-pressed="false" aria-label="' + esc(label) + '">' +
        '<span class="m-pic">' + presetPicture(p, id) + '</span><b>' + esc(p.name) + '</b>' +
        '<span class="m-pfs">' + f.rows.map(function (r) { return r ? '<span class="m-pf">' + r + '</span>' : ''; }).join('') + '</span></button>' +
      // (When its picture is the arrow itself, the corner needs none.)
      (last || again && PRESET_ICONS[p.icon] && p.icon !== 'again' ? '<span class="m-again" aria-hidden="true">' + SPIN + '</span>' : '') +
      '<button class="m-play" type="button" data-play disabled aria-label="Start ' + esc(p.name) + '">' + PLAY + '<span class="m-sc">' + PHONE + '</span></button></div>';
  }

  // ── Asking before a start ──
  // A start is asked about first: a small card over the sheet with what is about to run, Start and Cancel. Cancel,
  // Escape and a tap beside the card put it away; the keyboard stays inside it (all else in the sheet is inert while it
  // asks) and goes back to where it came from.
  // `p` is shaped like a preset (name, picture, settings); `from` is the button that asked.
  function askStart(id, p, from) {
    var panel = sheet.el, info = LAUNDRY[id];
    if (sheet.ask) { return; }
    var f = presetFacts(p);
    var box = document.createElement('div');
    box.className = 'm-ask';
    box.innerHTML = '<div class="m-ask-card" role="dialog" aria-modal="true" aria-label="Start ' + esc(p.name) + ' on the ' + id + '?" style="--tint:' + info.tint + '">' +
      '<span class="m-pic">' + presetPicture(p, id) + '</span><h3 class="m-ask-name">' + esc(p.name) + '</h3>' +
      (f.line ? '<p class="m-pf">' + f.line + '</p>' : '') +
      // When it is to be done: as soon as it can, unless a later time is picked; the machine then waits by itself.
      '<label class="m-when"><span>Done at</span><input type="time" class="m-at" step="300" aria-label="Done at"></label>' +
      '<div class="m-ask-btns"><button class="btn m-ask-no" type="button">Cancel</button>' +
        '<button class="btn m-ask-yes" type="button">' + PLAY + '<span>Start</span></button></div></div>';
    var rest = [].slice.call(panel.children);
    panel.appendChild(box);
    // Everything under the card is out of reach of a finger, Tab and a screen reader while it asks.
    rest.forEach(function (el) { el.inert = true; });
    var yes = box.querySelector('.m-ask-yes'), no = box.querySelector('.m-ask-no'), at = box.querySelector('.m-at');
    var mm = machine(id), soonest = '';
    if (mm && mm.minutesLeft != null) {
      // The earliest it can be done, to the next five minutes.
      var t = new Date(Math.ceil((Date.now() + mm.minutesLeft * 60000) / 300000) * 300000);
      soonest = ('0' + t.getHours()).slice(-2) + ':' + ('0' + t.getMinutes()).slice(-2);
    }
    at.value = soonest;
    var close = function (send) {
      if (!sheet || sheet.ask !== asking) { return; }
      sheet.ask = null;
      rest.forEach(function (el) { el.inert = false; });
      box.classList.remove('up');
      setTimeout(function () { if (box.parentNode) { box.parentNode.removeChild(box); } }, 200);
      if (send) {
        // Started: what matters next is how it is doing.
        showNow(panel);
        panel.focus({ preventScroll: true });
      } else if (from && from.isConnected && !from.disabled) { from.focus({ preventScroll: true }); }
      if (send) {
        var a = asks(id), entry = { what: 'start', until: Date.now() + PENDING_MS, label: 'Starting…' };
        // A time other than the earliest one: the machine is told to be done then.
        var later = at.value && at.value !== soonest ? at.value : null;
        tellMachine(id, later ? { action: 'start', value: later } : { action: 'start' },
          function () { a.act = entry; }, function () { if (a.act === entry) { a.act = null; } });
      }
    };
    var asking = { close: close };
    sheet.ask = asking;
    yes.addEventListener('click', function () { close(true); });
    no.addEventListener('click', function () { close(false); });
    box.addEventListener('click', function (e) { if (e.target === box) { close(false); } });
    box.addEventListener('keydown', function (e) {
      if (e.key === 'Escape') {
        // Only the card goes, not the sheet under it.
        e.stopPropagation();
        close(false);
      }
    });
    requestAnimationFrame(function () { requestAnimationFrame(function () { box.classList.add('up'); }); });
    yes.focus({ preventScroll: true });
  }

  // What to do at the machine, the answer to a tap on a play button that cannot start anything yet: the line that says
  // so is lit for a moment where it is in view (a wide window), else it is said over the page.
  function nudgeHelp(id) {
    var help = sheet.el.querySelector('.m-help');
    if (!help.closest('.seg-page').classList.contains('shown')) { sheetNote('Press Smart Control on the ' + id); return; }
    help.classList.remove('nudge');
    // (Read once so the browser starts the light-up again on a second tap.)
    void help.offsetWidth;
    help.classList.add('nudge');
  }

  // The page to watch a cycle on. Where Now stands at the left anyway, Care (what the cycle uses) goes beside it rather
  // than programs that cannot be picked just now.
  function showNow(panel) {
    panel.shell.show('now');
    if (panel.shell.now() !== 'now') { panel.shell.show('care'); }
  }

  // What stands on the machine's dial, shaped like a preset, for a start that no preset's square stands for.
  function dialAsPreset(m) {
    var uses = ((m.detail && m.detail.settings) || []).map(function (s) { return { key: s.key, value: s.value }; });
    return { id: 'dial', name: m.program || LAUNDRY[m.id].name, icon: null, uses: uses };
  }

  function openMachine(id) {
    var m = machine(id), info = LAUNDRY[id];
    if (!m || !info) { return; }
    var washer = id === 'washer';
    var slot = function (cls, inner) { return '<div class="m-slot ' + cls + '"><div class="m-in">' + inner + '</div></div>'; };
    var fact = function (cls, icon) { return '<span class="m-fact ' + cls + '">' + icon + '<b></b></span>'; };
    // Beside a heading: why what is under it cannot be changed just now.
    var lock = '<span class="tag m-lock" hidden></span>';
    var fold = function (part, title, inner) {
      return '<h3><button class="m-fold" type="button" data-fold="' + part + '" aria-expanded="false" aria-controls="m-' + part + '-in">' +
        '<span>' + title + '</span>' + lock + MORE_DOWN + '</button></h3>' +
        '<div class="m-slot m-setsin" id="m-' + part + '-in"><div class="m-in">' + inner + '</div></div>';
    };
    // Each page carries the machine's state and colour by itself, as Now may stand apart from the others.
    var page = function (name, inner, attrs) { return pageHtml(name, inner, 'machine-body m-p-' + name, 'data-mode="off" style="--tint:' + info.tint + '"' + (attrs || '')); };
    var panel = $('panel');
    plainPanel(panel);
    panel.innerHTML =
      '<div class="grab" aria-hidden="true"></div>' +
      '<div class="head m-head"><div class="names"><h2 id="panel-title">' + info.name + '</h2><p class="sub"></p></div>' +
        // Only on a machine that can be switched on and off from afar; lit in the machine's colour while it is on.
        '<button class="power m-power" type="button" hidden style="--c:' + info.tint + '" aria-label="' + info.name + ' on or off">' + POWER + '</button>' +
        '<button class="close" type="button" data-close aria-label="Close">' + CLOSE + '</button></div>' +
      segmentsHtml([['now', washer ? WASHER : DRYER, 'Now'], ['programs', KNOB, 'Programs'], ['care', SHINE, 'Care']], 'About the ' + id) +
      '<div class="panel-body">' +
        // Now: the machine's picture, and beside it one of three readouts laid over each other (a cycle under way,
        // between cycles, switched off), so going from one to the other fades and the block keeps its size. Under them,
        // from the start of a cycle until its load is taken out, how far along it is: its stages by name.
        page('now', '<section class="m-now" aria-label="Now">' +
          '<div class="m-art">' + machineArt(id) + '</div>' +
          '<div class="m-read">' +
            '<div class="m-layer m-busy"><span class="m-cap"></span><span class="m-left"></span>' +
              '<span class="m-facts">' + fact('m-ends', CLOCK) + '</span></div>' +
            '<div class="m-layer m-idle"><span class="m-cap"></span><span class="m-name"></span>' +
              '<span class="m-facts">' + fact('m-takes', CLOCK) + '</span></div>' +
            '<div class="m-layer m-off"><span class="m-note"></span></div>' +
          '</div>' +
          slot('m-way', '<ol class="m-stages" aria-label="Stages">' + info.phases.map(function (p) {
            return '<li><i></i><span>' + STAGE_NAMES[p] + '</span></li>';
          }).join('') + '</ol>') +
        '</section>' +
        // Pause and Stop, or Resume and Stop, while a cycle is under way; Start between cycles (the square of the preset
        // the machine stands on carries a play button as well). Under them what to do at the machine while it won't listen.
        slot('m-acts', '<div class="m-btns">' +
            '<button class="btn m-btn m-go" type="button" data-act="go"><span class="m-ic"></span><span class="m-lb"></span></button>' +
            '<button class="btn m-btn m-stop" type="button" data-act="stop"><span class="m-ic">' + STOP + '</span><span class="m-lb">Stop</span></button>' +
          '</div>') +
        slot('m-help', '<p>' + PHONE + 'Press Smart Control on the ' + id + '</p>') +
        slot('m-kids', '<p>' + PADLOCK + 'Child lock is on</p>') +
        // Only while the machine needs its care: what is due, and the button that says it was done.
        slot('m-care', '<div class="m-due"><span class="tag warn">' + (washer ? 'Drum clean due' : 'Clean the lint filter') + '</span>' +
          '<button class="btn m-done" type="button" data-cleaned>Done</button></div>'), ' data-col="left"') +
        // Programs. What gets tapped most comes first: the presets, each a program with its settings for one kind of
        // load, as big square buttons; the less used ones unfold under "More". Then the settings of whatever is on the
        // machine, folded (a preset already carries its own), and every program it has.
        page('programs', slot('m-why', '<p>' + PADLOCK + '<span></span></p>') +
          '<section class="m-presets" aria-label="Presets" hidden><div class="m-pgrid m-shown"></div>' +
            '<div class="m-slot m-extra" id="m-extra"><div class="m-in"><div class="m-pgrid"></div></div></div>' +
            // What the amounts on the washer's tiles are for.
            (washer ? '<p class="m-pcap">Doses for a standard liquid, soft water</p>' : '') + '</section>' +
          '<section class="m-sets" hidden>' + fold('sets', 'Settings', '<div class="m-rows"></div>') + '</section>' +
          '<section class="m-progs" hidden><h3><span class="m-ptitle">Programs</span></h3><div class="m-grid"></div></section>') +
        // Care: what wants cleaning and when, what the cycles used, and the machine's own settings, rarely touched.
        page('care', '<section class="m-drum" hidden><h3><span class="names"><span>' + (washer ? 'Drum clean' : 'Lint filter') + '</span><span class="m-count"></span></span>' +
              '<button class="btn m-done" type="button" data-cleaned hidden>Done</button></h3>' +
            (washer ? '<div class="m-meter" aria-hidden="true"></div>' : '') + '</section>' +
          // The app's own rule, for the washer: after each wash it puts Rinse+Spin on and starts it, which the washer
          // only takes while Smart Control is on at its panel; the line under the name says so while that is missing.
          (washer ? '<div class="m-rinse" hidden><span class="names"><span class="bname">Rinse+Spin after each wash</span>' +
            '<small hidden>Needs Smart Control on</small></span>' +
            '<button class="sw" type="button" role="switch" data-rinse aria-label="Rinse and spin after each wash"></button></div>' : '') +
          '<section class="m-cycle" hidden><h3><span class="m-which"></span><span class="tag m-ended" hidden></span></h3><div class="m-stats"></div></section>' +
          '<section class="m-machine" hidden>' + fold('own', 'Machine settings', '<div class="m-rows"></div>') + '</section>' +
          '<p class="m-life" hidden></p>') +
      '</div>';
    panel.querySelector('.segs').style.setProperty('--tone', info.tint);
    panel.querySelector('[data-close]').addEventListener('click', closeSheet);
    panel.querySelector('.m-power').addEventListener('click', function () {
      if (sheet && sheet.target.kind === 'machine') { machinePower(sheet.target.id); }
    });
    // One listener a page for every button in it, so chips and tiles drawn later need none of their own.
    [].forEach.call(panel.querySelectorAll('.machine-body'), function (el) {
      el.addEventListener('click', function (e) {
        var b = e.target.closest ? e.target.closest('button') : null;
        if (b && !b.disabled && sheet && sheet.target.kind === 'machine') { machineTap(sheet.target.id, b); }
      });
    });
    var shell = dressSheet(panel, 'machine');
    swipeToClose(panel);
    // `more`: whether the less used presets are unfolded, decided at the first report that carries presets. `sets`, `own`:
    // whether the program's and the machine's settings are. `tapped`: the square tapped last. `playing`: the preset
    // whose square shows the play button. `ask`: the open question.
    sheet = { el: panel, target: { kind: 'machine', id: id }, more: null, sets: false, own: false, tapped: null, playing: null, ask: null };
    // With something to pick it opens on the presets; with a cycle to watch, a load to take out or nothing to do, on Now.
    var toPick = (m.presets || []).length > 0 && (m.available && m.state === 'ready' || m.available && m.state === 'off' && m.power === true);
    if (toPick) { shell.show('programs'); } else { showNow(panel); }
    paintMachine();
    showSheet();
    startLow(panel);
    // Opened low on the presets, it comes up as far as the squares go, so none of them is cut, nor under the bar of tabs
    // where that stands at the sheet's lower edge.
    if (toPick && panel.classList.contains('half')) {
      var box = panel.getBoundingClientRect(), bar = footBar(panel);
      var foot = panel.querySelector('.m-presets').getBoundingClientRect().bottom - box.top + (bar ? box.bottom - bar.getBoundingClientRect().top + 24 : 12);
      panel.style.height = Math.round(Math.max(parseFloat(panel.style.height), Math.min(foot, sheetSizes(panel).full))) + 'px';
    }
    // The next frame, so it slides up rather than appearing.
    requestAnimationFrame(function () { requestAnimationFrame(function () { $('sheet').classList.add('up'); }); });
  }

  // A button's picture, words and whether it can be pressed, written only when they change. `busy` is the look of a
  // button whose action is on its way to the machine: it says what it is doing and cannot be pressed again.
  function setMachineButton(b, icon, label, off, busy) {
    setHtml(b.querySelector('.m-ic'), icon);
    var lb = b.querySelector('.m-lb');
    if (lb.textContent !== label) { lb.textContent = label; }
    if (b.disabled !== off) { b.disabled = off; }
    if (busy) { b.setAttribute('aria-busy', 'true'); } else { b.removeAttribute('aria-busy'); }
  }

  // One setting's row: its name, and its choices as chips in a sunk strip, the one in use raised. The chips are drawn
  // again only when the choices themselves change (another program offers other temperatures).
  function paintMachineSetting(row, s, can, asked) {
    var meta = MACHINE_SETTINGS[s.key] || MACHINE_OPTIONS[s.key];
    // "None" is the machine's word for a setting this program doesn't have: it stays in its place, greyed, and says so.
    var none = s.value == null || s.value === 'None';
    var list = (s.choices || []).filter(function (c) { return c !== 'None'; });
    // A value set some other way (at the machine) joins the choices, so what is in use is always shown.
    if (!none && list.indexOf(s.value) < 0) { list = list.concat([s.value]); }
    var strip = row.querySelector('.m-strip'), key = list.join('|');
    if (strip.__list !== key) {
      strip.__list = key;
      // Up to seven choices share one row; more are split over two rows of equal length, and so are the longer times.
      var two = list.length > (s.key === 'dryTime' ? 4 : 7);
      strip.classList.toggle('m-rows2', two);
      strip.style.setProperty('--n', String(two ? Math.ceil(list.length / 2) : Math.max(1, list.length)));
      strip.innerHTML = list.map(function (c) {
        return '<button type="button" data-value="' + esc(c) + '" aria-pressed="false">' + esc(meta.word(c)) + '</button>';
      }).join('');
      strip.hidden = !list.length;
    }
    row.classList.toggle('na', none);
    row.querySelector('.m-na').hidden = !none;
    [].forEach.call(strip.children, function (b) {
      var v = b.getAttribute('data-value'), off = !can || none;
      b.setAttribute('aria-pressed', String(!none && v === s.value));
      if (b.disabled !== off) { b.disabled = off; }
      b.classList.toggle('m-wait', !!asked && asked.value === v);
    });
  }

  // A list of settings as rows, each row built once and then only repainted.
  function paintMachineRows(rows, list, can, ask) {
    var keys = list.map(function (s) { return s.key; }).join();
    if (rows.__keys !== keys) {
      rows.__keys = keys;
      rows.innerHTML = list.map(function (s) {
        var meta = MACHINE_SETTINGS[s.key] || MACHINE_OPTIONS[s.key];
        return '<div class="m-set" data-setting="' + s.key + '"><div class="m-set-name">' + (meta.icon || '') + '<span>' + meta.name + '</span>' +
          (meta.unit ? '<small>' + meta.unit + '</small>' : '') + '<span class="m-na" hidden>Not on this program</span></div>' +
          '<div class="m-strip" role="group" aria-label="' + meta.name + '" data-key="' + s.key + '"></div></div>';
      }).join('');
    }
    list.forEach(function (s) { paintMachineSetting(rows.querySelector('[data-setting="' + s.key + '"]'), s, can, ask.set[s.key]); });
  }

  // Lets a grid's last tile take what is left of its row, whether two or three stand in one (app.css picks which), so no
  // row of squares ends in a gap. "More" alone in its row is a line, beside squares a tile as tall as they are.
  function fillRows(grid) {
    var n = grid.children.length, last = grid.lastElementChild;
    if (!last) { return; }
    [2, 3].forEach(function (c) {
      var span = c - (n - 1) % c;
      last.style.setProperty('--span' + c, String(span));
      last.classList.toggle('m-long' + c, span > 1);
      last.classList.toggle('m-line' + c, span === c);
    });
  }

  // A part folded behind its heading: open or not, and beside the heading why what is in it cannot be changed.
  function paintMachineFold(part, open, has, why) {
    var b = part.querySelector('.m-fold'), t = part.querySelector('.m-lock');
    open = !!open && has;
    if (b.getAttribute('aria-expanded') !== String(open)) { b.setAttribute('aria-expanded', String(open)); }
    part.querySelector('.m-setsin').classList.toggle('open', open);
    if (t.textContent !== why) { t.textContent = why; }
    t.hidden = !why;
  }

  // Puts the machine's latest report into the open sheet, in place.
  function paintMachine() {
    var id = sheet.target.id, m = machine(id), el = sheet.el, info = LAUNDRY[id];
    var bodies = el.querySelectorAll('.machine-body');
    if (!m || !bodies.length) { return; }
    var q = function (s) { return el.querySelector(s); };
    var d = m.detail || null, cyc = m.cycle || null, care = m.care || null;
    // Nothing can be sent to a machine that is off or out of reach, but the two are told apart.
    var on = m.available && m.state !== 'off';
    var running = on && m.state === 'running', paused = on && m.state === 'paused', done = on && m.state === 'finished';
    var busy = running || paused, idle = on && !busy, turning = tumbling(m);
    var ask = settleAsks(m);
    var fault = on && m.error ? (FAULTS[String(m.error).toUpperCase()] || 'Error ' + m.error) : '';

    // The head: what is wrong with it, if anything, and its state, each as a chip on the one line there is.
    var chips = (fault ? tag(fault, true) : '') +
      (ask.power ? state(ask.power.value ? 'Switching on…' : 'Switching off…') : !m.available ? state('Out of reach') : !on ? state('Off')
        : running ? state(STAGE_DOING[m.phase] || 'Running', true) : paused ? state('Paused')
        : done ? state(d && d.wrinklePrevent ? 'Wrinkle Prevent' : 'Done', true) : state('Ready'));
    setHtml(el.querySelector('.head .sub'), chips);
    // The power button, where the machine can be switched from afar and is within reach.
    var pw = el.querySelector('.m-power'), remote = m.available && m.power === true;
    if (pw.hidden !== !remote) { pw.hidden = !remote; }
    // Lit or not as asked, dimmed until the machine says so itself.
    var lamp = ask.power ? ask.power.value : on;
    pw.classList.toggle('on', lamp);
    pw.setAttribute('aria-pressed', String(lamp));
    pw.classList.toggle('busy', !!ask.power);
    if (pw.disabled !== !!ask.power) { pw.disabled = !!ask.power; }
    // Programs and presets can be put on between cycles, and on a machine that is off if it can be switched on from here.
    var pick = idle || (remote && !on);
    // Why something cannot be changed just now: `locked` for the programs, `fixed` for the settings.
    var locked = !m.available ? 'Out of reach' : running ? 'Machine is already running' : paused ? 'Machine is paused'
      : !pick ? 'Switch it on at the ' + id : '';
    var fixed = locked || (turning ? 'Stop Wrinkle Prevent first' : !on ? 'Machine is off' : '');

    // Lit in the machine's colour while it runs or holds clean laundry, as its tile is.
    var lit = running || done;
    el.style.setProperty('--c', lit ? info.tint : 'var(--soft)');
    el.style.setProperty('--glow', lit ? '0.45' : '0');
    var theme = lit ? pools(spread([info.tint]), done ? 40 : 55) : 'none';
    if (el.themeKey !== theme) { el.themeKey = theme; el.style.setProperty('--theme', theme); }
    var mode = busy ? 'busy' : idle ? 'idle' : 'off';
    [].forEach.call(bodies, function (b) {
      if (b.getAttribute('data-mode') !== mode) { b.setAttribute('data-mode', mode); }
      b.classList.toggle('m-running', running);
    });

    // Now. Only the readout that is showing is written, so the one fading out keeps its last words until it is gone.
    paintMachineArt(q('.m-art'), m);
    if (busy) {
      var left = m.minutesLeft;
      q('.m-busy .m-cap').textContent = m.program || 'Time left';
      setHtml(q('.m-left'), left == null ? '<b>–</b>' : leftHtml(left) + (m.program ? '<small>left</small>' : ''));
      // When it ends is only known while it runs; paused, the clock is standing still.
      var ends = running && m.finishAt ? new Date(m.finishAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }) : '';
      q('.m-ends').hidden = !ends;
      q('.m-ends b').textContent = ends;
    } else if (idle) {
      var takes = m.minutesLeft > 0 ? hoursMinutes(m.minutesLeft) : '';
      // A machine holding finished laundry says since when; otherwise what the name under it is.
      q('.m-idle .m-cap').textContent = done && cyc && cyc.endedAt ? 'Finished ' + whenShort(cyc.endedAt)
        : m.program ? 'On the dial' : takes ? 'The program takes' : '';
      q('.m-name').textContent = m.program || takes || '–';
      q('.m-takes').hidden = !(m.program && takes);
      q('.m-takes b').textContent = takes;
    } else {
      var note = !m.available ? 'Off at its button, or off the Wi-Fi' : remote ? 'Pick a program to switch it on' : 'Switch it on at the ' + id;
      if (q('.m-note').textContent !== note) { q('.m-note').textContent = note; }
    }
    // The stages: the ones behind it filled, the one it is in lit; all filled once it is done.
    q('.m-way').classList.toggle('open', busy || done);
    var at = busy ? info.phases.indexOf(m.phase) : -1;
    var along = busy && d && d.progress != null ? 'Stages, ' + d.progress + '% done' : 'Stages';
    if (q('.m-stages').getAttribute('aria-label') !== along) { q('.m-stages').setAttribute('aria-label', along); }
    [].forEach.call(q('.m-stages').children, function (li, i) {
      var cls = done || (busy && i < at) ? 'past' : i === at ? 'now' : '';
      if (li.className !== cls) { li.className = cls; }
      if (i === at) { li.setAttribute('aria-current', 'step'); } else { li.removeAttribute('aria-current'); }
    });

    // Care: the bar shows only while something is due, and the Care segment carries a dot for as long.
    var due = !!(care && care.due), tab = q('[data-seg="care"]');
    q('.m-care').classList.toggle('open', due);
    tab.classList.toggle('m-dot', due);
    if (due) { tab.setAttribute('aria-label', 'Care, ' + (id === 'washer' ? 'drum clean due' : 'clean the filter')); } else { tab.removeAttribute('aria-label'); }
    [].forEach.call(el.querySelectorAll('.m-done'), function (b) {
      if (b.disabled !== !!ask.cleaned) { b.disabled = !!ask.cleaned; }
      if (ask.cleaned) { b.setAttribute('aria-busy', 'true'); } else { b.removeAttribute('aria-busy'); }
    });
    q('.m-kids').classList.toggle('open', !!(on && d && d.kidsLock));
    // Why no program can be put on just now, over the squares.
    q('.m-why').classList.toggle('open', !!locked);
    if (locked && q('.m-why span').textContent !== locked) { q('.m-why span').textContent = locked; }

    // Presets: the one the machine stands on marked; a tap puts its program and settings on.
    var presets = m.presets || [], pgrid = q('.m-shown'), xgrid = q('.m-extra .m-pgrid');
    // "Same again" (what the machine last ran) comes first; the less used ones (the server marks them) wait folded
    // under "More".
    // When what it last ran is exactly one of the squares always in view, that square is "Same again" (it carries
    // the small arrow) rather than a second square with the same name next to it.
    var twin = !m.again ? null : presets.filter(function (p) {
      // (The server gives what last ran the preset's own name and picture when it was that preset.)
      return !p.more && m.again.icon !== 'again' && p.code === m.again.code && p.name === m.again.name;
    })[0] || null;
    var shown = (m.again && !twin ? [m.again] : []).concat(presets.filter(function (p) { return !p.more; }));
    var extra = presets.filter(function (p) { return !!p.more; });
    var listed = shown.concat(extra);
    q('.m-presets').hidden = !listed.length;
    var prkey = JSON.stringify(listed) + (twin ? twin.id : '');
    if (pgrid.__list !== prkey) {
      pgrid.__list = prkey;
      // "More" is the row's last tile where the squares leave a gap, else a line of its own under them.
      pgrid.innerHTML = shown.map(function (p) { return presetHtml(p, id, p === twin); }).join('') + (!extra.length ? '' :
        '<button class="m-more" type="button" data-more aria-expanded="false" aria-controls="m-extra"><span>More</span>' + MORE_DOWN + '</button>');
      xgrid.innerHTML = extra.map(function (p) { return presetHtml(p, id, false); }).join('');
      fillRows(pgrid);
      fillRows(xgrid);
    }
    // Folded each time the sheet opens, unless the preset the machine stands on is only among the folded ones.
    var stands = listed.filter(function (p) { return on && presetOn(p, d); });
    var standsShown = stands.filter(function (p) { return shown.indexOf(p) >= 0; });
    if (sheet.more == null && listed.length) {
      sheet.more = !standsShown.length && extra.some(function (p) { return stands.indexOf(p) >= 0; });
    }
    var more = q('.m-more'), unfolded = !!sheet.more && extra.length > 0;
    if (more) {
      more.setAttribute('aria-expanded', String(unfolded));
      if (more.firstChild.textContent !== (unfolded ? 'Less' : 'More')) { more.firstChild.textContent = unfolded ? 'Less' : 'More'; }
    }
    q('.m-extra').classList.toggle('open', unfolded);
    // The play button: between cycles, on one square the machine stands on. Where two stand for the same thing
    // ("Same again" and the preset it was) both are marked alike and the button goes to the one tapped last, else to
    // the first one in sight (one folded under "More" sits far down the sheet). A square folded away shows nothing.
    var can = on && m.remoteStart, act = ask.act, stopping = !!act && act.what === 'stop';
    var plays = !idle || turning ? null : stands.filter(function (p) { return p.id === sheet.tapped; })[0] ||
      standsShown[0] || stands[0] || null;
    if (plays && !unfolded && extra.indexOf(plays) >= 0) { plays = null; }
    sheet.playing = plays;
    var starting = !!act && act.what === 'start';
    [].forEach.call(el.querySelectorAll('.m-preset'), function (box, i) {
      var p = listed[i], b = box.querySelector('.m-pbtn'), play = box.querySelector('.m-play'), has = p === plays;
      b.setAttribute('aria-pressed', String(stands.indexOf(p) >= 0));
      if (b.disabled !== !pick) { b.disabled = !pick; }
      box.classList.toggle('on', stands.indexOf(p) >= 0);
      box.classList.toggle('off', !pick);
      // Waiting: for the machine to show this preset, or, once Start was said, to show that it runs.
      box.classList.toggle('m-wait', (!!ask.preset && ask.preset.id === p.id) || (has && starting));
      box.classList.toggle('play', has);
      // Without Smart Control on at the machine the button is there, dimmed: a tap says what to do.
      box.classList.toggle('needs', has && !can);
      if (play.disabled !== (!has || starting)) { play.disabled = !has || starting; }
      if (has && !can) { play.setAttribute('aria-disabled', 'true'); } else { play.removeAttribute('aria-disabled'); }
    });
    // A question still open is put away once it can no longer be answered with a start.
    if (sheet.ask && !(idle && can && !turning)) { sheet.ask.close(false); }

    // The actions only work while Smart Control is on at the machine; a machine that is off has none. Between cycles
    // Start is always here, right under what is on the dial, whether or not a square carries the play button too. On
    // Wrinkle Prevent the same button is Stop.
    q('.m-acts').classList.toggle('open', busy || idle);
    var go = q('.m-go');
    var kind = turning ? 'stop' : running ? 'pause' : 'start';
    if (go.getAttribute('data-kind') !== kind) { go.setAttribute('data-kind', kind); }
    var ending = turning && stopping;
    setMachineButton(go, turning ? STOP : running ? PAUSE : PLAY,
      act && (!stopping || ending) ? act.label : turning ? 'Stop' : running ? 'Pause' : paused ? 'Resume' : 'Start',
      !can || !!act || !!ask.power, !!act && (!stopping || ending));
    setMachineButton(q('.m-stop'), STOP, stopping ? act.label : 'Stop', !can || !!act || !busy, stopping);
    q('.m-help').classList.toggle('open', on && !m.remoteStart);

    // Settings of the program on the dial: set between cycles; during one they show what it is using.
    // The dryer's anti-crease is always on (the server puts it back after every load), so it is no choice to show.
    var sets = ((d && d.settings) || []).filter(function (s) { return MACHINE_SETTINGS[s.key] && s.key !== 'wrinklePrevent'; });
    q('.m-sets').hidden = !sets.length;
    // Folded each time the sheet opens. (Why no program can be put on is said over the squares and not again here.)
    paintMachineFold(q('.m-sets'), sheet.sets, sets.length > 0, locked ? '' : fixed);
    paintMachineRows(q('.m-sets .m-rows'), sets, idle && !turning, ask);
    // The machine's own settings, in the order they are listed here.
    var opts = MACHINE_OPTION_ORDER.map(function (k) {
      return ((d && d.options) || []).filter(function (o) { return o.key === k; })[0];
    }).filter(Boolean);
    q('.m-machine').hidden = !opts.length;
    paintMachineFold(q('.m-machine'), sheet.own, opts.length > 0, fixed);
    paintMachineRows(q('.m-machine .m-rows'), opts, idle && !turning, ask);
    var rinse = q('.m-rinse'), hasRinse = !!rinse && typeof m.rinseAfter === 'boolean';
    if (rinse) {
      rinse.hidden = !hasRinse;
      var rinseOn = ask.rinse ? ask.rinse.value : m.rinseAfter === true;
      var sw = rinse.querySelector('.sw');
      sw.classList.toggle('on', rinseOn);
      sw.setAttribute('aria-checked', String(rinseOn));
      rinse.classList.toggle('busy', !!ask.rinse);
      rinse.querySelector('small').hidden = !(rinseOn && on && !m.remoteStart);
    }

    // Programs: the one on the dial marked; a tap puts another on, between cycles only.
    var progs = m.programs || [], grid = q('.m-grid');
    q('.m-progs').hidden = !progs.length;
    var ptitle = presets.length ? 'All programs' : 'Programs';
    if (q('.m-ptitle').textContent !== ptitle) { q('.m-ptitle').textContent = ptitle; }
    var pkey = progs.map(function (p) { return p.code + '=' + p.name; }).join('|');
    if (grid.__list !== pkey) {
      grid.__list = pkey;
      grid.innerHTML = progs.map(function (p) {
        return '<button class="m-prog" type="button" data-code="' + esc(p.code) + '" aria-pressed="false">' + esc(p.name).replace(/\//g, '/<wbr>') + '</button>';
      }).join('');
    }
    var course = d && d.course ? String(d.course).toUpperCase() : null;
    [].forEach.call(grid.children, function (b, i) {
      var p = progs[i];
      b.setAttribute('aria-pressed', String(on && (course ? p.code.toUpperCase() === course : !!m.program && p.name === m.program)));
      if (b.disabled !== !pick) { b.disabled = !pick; }
      b.classList.toggle('m-wait', !!ask.program && ask.program.code === p.code);
    });
    // This cycle, or the last one: only what is known.
    var open = busy && !!cyc && cyc.endedAt == null, stats = [];
    var stat = function (icon, name, value) { return '<div class="m-stat"><span>' + icon + name + '</span><b>' + esc(value) + '</b></div>'; };
    if (cyc) {
      if (cyc.energyWh != null) { stats.push(stat(BOLT, 'Energy', cycleEnergy(cyc.energyWh))); }
      if (id === 'washer' && cyc.waterLitres != null) { stats.push(stat(DROP, 'Water', cyc.waterLitres + ' L')); }
      if (open && cyc.startedAt) { stats.push(stat(HOURS, 'Started', whenShort(cyc.startedAt))); }
      if (!open && cyc.startedAt && cyc.endedAt) {
        stats.push(stat(HOURS, 'Took', hoursMinutes(Math.max(1, Math.round((cyc.endedAt - cyc.startedAt) / 60000)))));
      }
    }
    // When the last one ended; a machine that has just finished already says so in its readout.
    var ended = cyc && !open && cyc.endedAt && !done && !busy ? whenShort(cyc.endedAt) : '';
    q('.m-cycle').hidden = !stats.length && !ended;
    q('.m-which').textContent = open ? 'This cycle' : 'Last cycle';
    q('.m-ended').hidden = !ended;
    setHtml(q('.m-ended'), ended ? SINCE + esc(ended) : '');
    setHtml(q('.m-stats'), stats.join(''));
    q('.m-stats').hidden = !stats.length;

    // What wants cleaning: the washer counts its washes towards the next drum clean, the dryer's filter wants it after
    // every load.
    var drum = q('.m-drum'), counts = !!care && care.every > 0 && care.count != null;
    drum.hidden = !(id === 'washer' ? counts : care);
    if (!drum.hidden) {
      setHtml(q('.m-count'), (due ? tag(id === 'washer' ? 'Due' : 'Clean it', true) : '') +
        (counts ? tag(care.count + ' of ' + care.every + ' washes') : due ? '' : '<span class="tag">' + CHECK + 'Clean</span>'));
      drum.querySelector('.m-done').hidden = !due;
      drum.classList.toggle('due', due);
    }
    if (counts && id === 'washer') {
      var got = Math.max(0, Math.min(care.every, care.count)), meter = q('.m-meter'), mkey = got + '/' + care.every;
      if (meter.__key !== mkey) {
        meter.__key = mkey;
        meter.style.setProperty('--n', String(care.every));
        var steps = '';
        for (var n = 0; n < care.every; n++) { steps += n < got ? '<i class="got"></i>' : '<i></i>'; }
        meter.innerHTML = steps;
      }
    }

    // What the machine has used since it was new, and how many cycles the app has seen it finish, small.
    var life = '';
    if (care && care.total > 0) { life += '<span>' + SPIN + care.total + (care.total === 1 ? ' cycle' : ' cycles') + '</span>'; }
    if (d && d.energyWh != null) { life += '<span>' + BOLT + (d.energyWh / 1000).toFixed(d.energyWh < 100000 ? 1 : 0) + ' kWh</span>'; }
    if (d && id === 'washer' && d.waterLitres != null) { life += '<span>' + DROP + d.waterLitres + ' L</span>'; }
    q('.m-life').hidden = !life;
    setHtml(q('.m-life'), life ? '<span class="m-lead">Since new</span>' + life : '');
  }

  // ── Sensor ──
  function takeSensor(next) {
    var first = !sensor;
    sensor = next;
    if (first) { render(); return; }
    paintAirCard();
  }

  function takeWhere(next) {
    where = next || [];
    paintSensorCard();
    paintLights();
  }

  // The floor plan the card's map and the 3D view share. Its own version in the address, like the 3D view's.
  function version() { return encodeURIComponent((($('osmosis-ver') || {}).textContent || '').trim()); }
  var flatAsked = false;
  function loadFlat() {
    if (flatAsked) { return; }
    flatAsked = true;
    var load = function () { return import('/flat.js?v=' + version()); };
    (early('flat') || load()).catch(load).then(function (m) { flat = m; paintMap(); if (testWalkOnOpen && sensorCard) { openForTestWalk(); } })
      .catch(function () { flatFailed = true; /* the wide screen's map stays empty; the phone gets the list of rooms */ })
      .then(function () {
        // The phone's two screens wait for the plan (render): they are drawn now, also from the kept picture, which
        // otherwise only fresh news would redraw.
        var held = holding;
        holding = false;
        render();
        holding = held;
        if (mapIn) { mapIn(); mapIn = null; if (snap) { snap.drawn(); } }
      });
  }

  // The sensor's two readings, each a tile of its own: light, and the air.
  function sensorCardHtml() {
    return '<section class="card mini">' + gaugeHtml('light', SUN, 'Light', 'lux', 'Light: how bright it is over time') + '</section>' +
      '<section class="card mini">' + gaugeHtml('co2', AIR, 'CO\u2082', 'ppm', 'Air: the CO\u2082 level over time') + '</section>';
  }

  function gaugeHtml(what, icon, name, unit, spoken) {
    return '<button class="gauge" type="button" data-air="' + what + '" aria-label="' + spoken + '">' +
      '<span class="gname">' + icon + name + '</span><span class="gval"><b>\u2013</b><small>' + unit + '</small></span>' +
      '<span class="level"><i></i>' + (what === 'co2' ? '<em style="left:' + Math.min(100, (STUFFY - OUTSIDE) / (1400 - OUTSIDE) * 100) + '%"></em>' : '') + '</span>' +
      (what === 'co2' ? '<span class="hint"><span class="tag warn">Open a window</span></span>' : '') + '</button>';
  }

  // The plan at the top of the page: the flat on its side, each room a button lit in the colours its bulbs are giving
  // off, as brightly as they shine, a dot for each person the sensor sees, the walls, and the sensor with the floor it
  // can see. One look says which rooms are lit, in what, and where people are; a tap on a room opens it.
  // On the phone of someone who sees the whole house the plan stands upright and fills the first screen (upright): each room carries a round icon
  // instead of its name, a small square marks the washer and the dryer, and the sensor's button (its 3D view) and the whole home's
  // power button stand beside it rather than on it.
  var upright = false;
  function planHtml(phone) {
    if (phone) {
      return '<div class="plan-box" data-start-whole><div class="plan-rooms"></div><div class="plan-art"></div>' +
        '<div class="plan-icons"></div></div><p class="plan-note"></p>' +
        '<div class="plan-side">' +
        (sensor || guest() ? '<button class="plan-sensor' + (guest() ? ' locked' : '') + '" type="button" aria-label="Sensor: what it sees">' + RADAR + '</button>' : '') +
        '<button class="phome" type="button" data-home-sheet aria-label="Whole home: every setting">Home</button>' +
        '<button class="pall" id="homepower" type="button" aria-label="Switch every light off">' + HOUSE + '</button></div>';
    }
    return '<div class="plan-box"><div class="plan-rooms"></div><div class="plan-art"></div>' +
      '<button class="plan-sensor" type="button" aria-label="Sensor: what it sees">' + RADAR + '</button></div><p class="plan-note"></p>';
  }

  // A rectangle of the floor (x0, z0, x1, z1) as a share of the plan. Upright, the plan is drawn the same way up as in the
  // sensor's 3D view, so the living room and bedroom are at the top and the entrance at the bottom: x runs left to
  // right and z downwards. Turned on its side (the wide screen's card), z runs left to right and x upwards.
  function onPlan(r) {
    var w = flat.DEPTH + 0.2, h = flat.WIDTH + 0.2;
    if (upright) {
      return 'left:' + ((r[0] + 0.1) / h * 100).toFixed(3) + '%;top:' + ((r[1] + 0.1) / w * 100).toFixed(3) + '%;' +
        'width:' + ((r[2] - r[0]) / h * 100).toFixed(3) + '%;height:' + ((r[3] - r[1]) / w * 100).toFixed(3) + '%';
    }
    return 'left:' + ((r[1] + 0.1) / w * 100).toFixed(3) + '%;top:' + ((flat.WIDTH - r[2] + 0.1) / h * 100).toFixed(3) + '%;' +
      'width:' + ((r[3] - r[1]) / w * 100).toFixed(3) + '%;height:' + ((r[2] - r[0]) / h * 100).toFixed(3) + '%';
  }
  // One spot on the floor (x, z) as a share of the upright plan.
  function spotOn(at) {
    return 'left:' + ((at[0] + 0.1) / (flat.WIDTH + 0.2) * 100).toFixed(3) + '%;top:' + ((at[1] + 0.1) / (flat.DEPTH + 0.2) * 100).toFixed(3) + '%';
  }

  // A room on the plan was tapped (its floor or its icon): its sheet opens; a room with no lights of its own shows
  // what the sensor sees instead.
  // A tap on a room opens its sheet; two in a row switch every other room off and leave this one as it is. The sheet
  // waits WAIT_TWICE ms for a second tap, and only while another room is lit: otherwise there is nothing to wait for. A
  // slower second tap, up to TWICE ms after the first, finds the sheet already coming up: it goes away again.
  var WAIT_TWICE = 230, TWICE = 420;
  var roomTap = null, secondTap = null;
  function roomTaps(b, name) {
    b.addEventListener('click', function (e) {
      // From the keyboard it opens at once.
      if (e.detail === 0 || !otherRooms(name).length) { openRoom(name); return; }
      if (roomTap) { clearTimeout(roomTap.timer); }
      roomTap = { name: name, at: e.timeStamp, x: e.clientX, y: e.clientY, timer: setTimeout(function () { openRoom(name); }, WAIT_TWICE) };
    });
  }
  // Heard on the window, before anything on the sheet that may lie under the second tap by now.
  window.addEventListener('pointerdown', function (e) {
    var t = roomTap;
    roomTap = secondTap = null;
    if (!t) { return; }
    var near = Math.abs(e.clientX - t.x) < 40 && Math.abs(e.clientY - t.y) < 40;
    if (e.timeStamp - t.at < TWICE && near && e.isPrimary && e.button === 0) {
      clearTimeout(t.timer);
      secondTap = t.name;
      if (sheet) { e.stopPropagation(); }
    } else if (!sheet) { clearTimeout(t.timer); }
  }, true);
  window.addEventListener('click', function (e) {
    var name = secondTap;
    secondTap = null;
    // Held rather than tapped, the ring has opened on it.
    if (!name || e.detail === 0 || (menu && menu.open)) { return; }
    e.stopPropagation();
    e.preventDefault();
    closeSheet();
    onlyRoom(name);
  }, true);
  // The other rooms with a light on.
  function otherRooms(name) {
    return cards.map(function (c) { return c.target; }).filter(function (t) {
      return t.kind === 'room' && t.name !== name && settable(t) && summary(t.members).on > 0;
    });
  }
  function onlyRoom(name) { otherRooms(name).forEach(function (t) { change(t, { on: false }); }); }

  function openRoom(name) {
    var card = cards.filter(function (c) { return c.target.kind === 'room' && c.target.name === name; })[0];
    if (!card) { if (sensor && !guest()) { openSensorSheet(); } } else if (settable(card.target)) { openSheet(card.target); }
  }

  function paintMap() {
    if (!planEl || !flat) { return; }
    var tall = upright;
    planEl.querySelector('.plan-box').style.aspectRatio = tall ? (flat.WIDTH + 0.2) + ' / ' + (flat.DEPTH + 0.2)
      : (flat.DEPTH + 0.2) + ' / ' + (flat.WIDTH + 0.2);
    // Upright, the floors are plain areas to tap and the icons are the buttons (one control per room for a screen
    // reader); on its side each floor is the button and carries the room's name.
    planEl.querySelector('.plan-rooms').innerHTML = flat.AREAS.map(function (a) {
      return tall ? '<div class="proom" aria-hidden="true" data-room="' + esc(a.name) + '" data-area="' + a.id + '" style="' + onPlan(a.rect) + '"></div>'
        : '<button class="proom" type="button" data-room="' + esc(a.name) + '" data-area="' + a.id + '" style="' + onPlan(a.rect) + '">' +
          '<span class="pname">' + esc(a.name) + '</span><span class="pnow"></span></button>';
    }).join('');
    if (tall) {
      // Each icon hangs on a point of the plan, with who is there and "off in" under it. Icons take no scrolling
      // gesture (touch-action in app.css): a press held on one opens the round menu.
      planEl.querySelector('.plan-icons').innerHTML = flat.AREAS.map(function (a) {
        return '<div class="pspot" data-area="' + a.id + '" style="' + spotOn(a.icon || a.at) + '">' +
          '<button class="picon" type="button" data-room="' + esc(a.name) + '" aria-label="' + esc(a.name) + '">' + (ROOM_ICONS[a.id] || SUN) + '</button><i class="pauto" aria-hidden="true" hidden>A</i>' +
          '<span class="punder"><span class="pwho" aria-hidden="true"></span><span class="pnow"></span></span></div>';
      }).join('') + ((laundry && laundry.length || guest()) && flat.MACHINES
        ? '<div class="pspot wash' + (guest() ? ' locked' : '') + '" style="' + spotOn(flat.MACHINES) + '"><button class="pwash" type="button" aria-label="Washer and dryer">' + WASHER + '</button></div>' : '');
      var wash = planEl.querySelector('.pwash');
      if (wash && !guest()) { wash.addEventListener('click', function () { goTo(1); }); }
      lock(planEl);
    }
    planEl.querySelectorAll('.proom, .picon').forEach(function (b) {
      roomTaps(b, b.getAttribute('data-room'));
    });
    attachHoldMenus(planEl);
    var box = planEl.querySelector('.plan-art');
    // The outer walls run to the flat's outer edge; drawn thinner than they are, their square ends would stick out past
    // each other at the corners, so here they stop on the outer walls' centre lines, where the others meet them.
    var edge = function (v, max) { return Math.min(Math.max(v, 0.125), max - 0.125); };
    var line = function (w, cls) {
      if (cls === 'wall') { w = [edge(w[0], flat.WIDTH), edge(w[1], flat.DEPTH), edge(w[2], flat.WIDTH), edge(w[3], flat.DEPTH), w[4]]; }
      return '<line class="' + cls + '" x1="' + w[0] + '" y1="' + w[1] + '" x2="' + w[2] + '" y2="' + w[3] + '"' +
        (w[4] ? ' stroke-width="' + Math.max(tall ? 0.045 : 0.06, w[4] * (tall ? 0.45 : 0.6)).toFixed(3) + '"' : '') + '/>';
    };
    box.innerHTML = '<svg viewBox="-0.1 -0.1 ' + (tall ? (flat.WIDTH + 0.2) + ' ' + (flat.DEPTH + 0.2) : (flat.DEPTH + 0.2) + ' ' + (flat.WIDTH + 0.2)) + '" aria-hidden="true">' +
      '<g transform="' + (tall ? 'translate(0 0)' : 'matrix(0 -1 1 0 0 ' + flat.WIDTH + ')') + '">' +
      (flat.SHARED ? '<rect class="shared" x="' + flat.SHARED[0] + '" y="' + flat.SHARED[1] + '" width="' +
        (flat.SHARED[2] - flat.SHARED[0]).toFixed(3) + '" height="' + (flat.SHARED[3] - flat.SHARED[1]).toFixed(3) + '"/>' : '') +
      '<g class="walls">' + flat.WALLS.map(function (w) { return line(w, 'wall'); }).join('') + '</g>' +
      flat.GLAZING.map(function (g) { return line(g, 'glass'); }).join('') +
      '<g class="people"></g><circle class="eye" r="' + (tall ? '.16' : '.2') + '"/></g></svg>';
    paintMapSensor();
    paintSensorCard();
    paintPlan();
    paintWashSpot();
  }

  // Each room on the plan in its own light: the colours its bulbs give off, as strong as they shine; dark while off or
  // cut at the wall. An auto room counting down to off shows when, inside the room. On the phone the room's icon says
  // the same: filled with the room's light while on, plain glass while off, dimmed with an ember dot while its bulbs
  // can't be reached.
  function paintPlan() {
    if (!planEl || !house) { return; }
    var up = house.link === 'CONNECTED';
    planEl.querySelectorAll('.proom').forEach(function (b) {
      var name = b.getAttribute('data-room');
      var t = cards.filter(function (c) { return c.target.kind === 'room' && c.target.name === name; })[0];
      var s = t ? summary(t.target.members) : null;
      var cut = !!(s && up && s.quiet);
      var lit = !!(s && up && !cut && s.on > 0);
      var c = lit ? (s.shades.length ? s.shades : [miredHex(s.warmth)]) : null;
      var theme = lit ? pools(spread(c), 85) : 'none';
      if (b.themeKey !== theme) { b.themeKey = theme; b.style.setProperty('--theme', theme); }
      b.style.setProperty('--glow', lit ? (0.45 + 0.55 * s.brightness / 254).toFixed(2) : '0');
      b.style.setProperty('--c', lit ? c[0] : 'var(--soft)');
      b.style.setProperty('--g', lit ? glowHex(c[0]) : 'transparent');
      b.classList.toggle('lit', lit);
      b.classList.toggle('cut', cut);
      b.classList.toggle('shut', !!t && (!up || cut));
      var said = name + (!t ? '' : !up ? ', can\u2019t be reached' : cut ? (s.cut ? ', switched off' : ', out of reach') : lit ? ', on' : ', off') +
        (t && following(name) ? ', on Auto' : '') + (b.classList.contains('here') ? ', someone here' : '');
      var spot = upright && planEl.querySelector('.pspot[data-area="' + b.getAttribute('data-area') + '"]');
      if (!spot) {
        b.setAttribute('aria-label', said);
        setHtml(b.querySelector('.pnow'), lit && t && following(name) ? offIn(name) : '');
        return;
      }
      var icon = spot.querySelector('.picon');
      icon.setAttribute('aria-label', said);
      spot.querySelector('.pauto').hidden = !(t && following(name));
      icon.classList.toggle('lit', lit);
      icon.classList.toggle('none', !t);
      // A room with no lights of its own opens what the sensor sees, which a guest may not.
      var off = !t && guest();
      if (icon.disabled !== off) { icon.classList.toggle('locked', off); icon.disabled = off; if (off) { icon.setAttribute('aria-disabled', 'true'); } else { icon.removeAttribute('aria-disabled'); } }
      icon.classList.toggle('shut', !!t && (!up || cut));
      // Switched off at the wall on purpose is calm; bulbs that simply stopped answering get the ember dot.
      icon.classList.toggle('lost', !!t && (!up || (cut && !s.cut)));
      if (lit) { litLook(icon, c, s.brightness); }
      setHtml(spot.querySelector('.pnow'), lit && t && following(name) ? offIn(name) : '');
    });
  }

  // Where the sensors stand on the map, from the living room one's placement and the home file.
  function paintMapSensor() {
    var svg = planEl && planEl.querySelector('.plan-art svg');
    if (!svg || !placement || !placement.placement) { return; }
    var p = placement.placement;
    var eye = svg.querySelector('.eye');
    eye.setAttribute('cx', p.x);
    eye.setAttribute('cy', p.z);
    // The other sensors, where the home file says they hang.
    var others = placement.others || {};
    svg.querySelectorAll('.eye.other').forEach(function (o) { o.remove(); });
    Object.keys(others).forEach(function (n) {
      var o = eye.cloneNode();
      o.setAttribute('class', 'eye other');
      o.setAttribute('cx', others[n].x);
      o.setAttribute('cy', others[n].z);
      eye.after(o);
    });
  }

  // How many people are in each area, by its name: {"LIVING_ROOM": 1}.
  function counts() {
    var n = {};
    where.forEach(function (a) { n[a] = (n[a] || 0) + 1; });
    return n;
  }

  // A sensor quiet for half an hour has almost always been unplugged on purpose (put away for a while),
  // not broken: from then on the page says it is off, calmly, instead of warning for days. A shorter
  // silence is still a warning, as that is when a fault matters: the lights have stopped following.
  var AWAY_MS = 30 * 60 * 1000;
  var awayTimer = null;

  // Whether one sensor has been quiet for so long that it is off rather than failing.
  function quietLong(x) { return !x.quietSince || Date.now() - Date.parse(x.quietSince) >= AWAY_MS; }

  // What a sensor is called in a note about it: by its room once it has one.
  function sensorWord(x) { return roomName(x.room) ? roomName(x.room) + ' sensor' : 'Sensor ' + x.number; }

  // When it went quiet: the time today, the weekday this week, else the date.
  function offSince(lead, since) {
    var at = since ? new Date(since) : null;
    if (!at || isNaN(at)) { return lead; }
    var now = new Date(), days = (now - at) / 86400000;
    if (at.toDateString() === now.toDateString()) { return lead + ' since ' + at.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }); }
    if (days < 6) { return lead + ' since ' + at.toLocaleDateString([], { weekday: 'short' }); }
    return lead + ' since ' + at.toLocaleDateString([], { day: 'numeric', month: 'short' });
  }

  // The map lights the areas someone is in, with a word under it for a sensor that is quiet.
  function paintSensorCard() {
    if (!sensorCard || !sensor) { return; }
    // Every sensor counts: the home's line and the plan go by all of them, each watching its own room.
    var all = sensorsNow.length ? sensorsNow : [sensor];
    var up = all.filter(function (x) { return x.online; }), down = all.filter(function (x) { return !x.online; });
    var failing = down.filter(function (x) { return !quietLong(x); });
    var n = up.length ? counts() : {};
    var named = flat ? flat.AREAS.filter(function (a) { return n[a.id]; }) : [];
    var latest = down.map(function (x) { return x.quietSince; }).filter(Boolean).sort().pop();
    // Still within the half hour: look again when it is up, as nothing else will arrive from a quiet sensor.
    clearTimeout(awayTimer);
    if (failing.length) {
      var soonest = Math.min.apply(null, failing.map(function (x) { return AWAY_MS - (Date.now() - Date.parse(x.quietSince)); }));
      awayTimer = setTimeout(function () { paintAirCard(); render(); }, soonest + 500);
    }
    // One of several is quiet: which room nobody watches now. Calm once it has been off for long, a warning before.
    var gone = !up.length ? '' : down.map(function (x) {
      return quietLong(x) ? state(sensorWord(x) + ' off') : tag(sensorWord(x) + ' not answering', true);
    }).join('');
    paintSensors();
    sensorCard.querySelectorAll('[data-air]').forEach(function (g) {
      g.closest('.mini, .tcol').classList.toggle('away', homeAir[g.getAttribute('data-air')] == null);
    });
    if (planEl) {
      var word = all.length > 1 ? 'Sensors' : 'Sensor';
      setHtml(planEl.querySelector('.plan-note'), up.length ? gone : failing.length ? tag(word + ' not answering', true) : state(offSince(word + ' off', latest)));
    }
    var svg = planEl && planEl.querySelector('.plan-art svg');
    if (!svg) { return; }
    planEl.classList.toggle('blind', !up.length);
    planEl.querySelectorAll('.proom').forEach(function (r) { r.classList.toggle('here', !!n[r.getAttribute('data-area')]); });
    // Upright, the people stand as dots under their room's icon, so they never hide behind it.
    if (upright) {
      planEl.querySelectorAll('.pspot[data-area]').forEach(function (spot) {
        var k = n[spot.getAttribute('data-area')] || 0, dots = '';
        for (var i = 0; i < k; i++) { dots += '<i></i>'; }
        setHtml(spot.querySelector('.pwho'), dots);
      });
      paintPlan();
      return;
    }
    svg.querySelector('.people').innerHTML = named.map(function (a) {
      var dots = '';
      for (var i = 0; i < n[a.id]; i++) {
        dots += '<circle r=".34" cx="' + (a.at[0] + (i - (n[a.id] - 1) / 2) * 0.85) + '" cy="' + a.at[1] + '"/>';
      }
      return dots;
    }).join('');
  }

  // ── The Sensors sheet ──
  // Who is where, now and over the last days. All: the flat from above with everyone on it; a room's tab: what its own
  // sensor sees. Under the picture one strip of 24 hours moves everything in view to the moment picked on it, and that
  // moment stays when another tab is opened. Setup (calibration, the questions, how often the sensors were right) is the
  // All tab's second segment, or stands under "Where are you?" where the window is wide enough for both.
  // sheet.tab: 0 for All, else a sensor's number; sheet.time: the strip (timeline.js); sheet.past: the moment shown, as
  // recorded; sheet.then: the rooms with someone in them then; sheet.view: the 3D view's module once it is open.
  // asking: opened from the phone's "Where are you?", whose answers are on the All tab.
  var TOOLS = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 8h9M17 8h3M4 16h3M11 16h9"/><circle cx="15" cy="8" r="2.2"/><circle cx="9" cy="16" r="2.2"/></svg>';
  var ABOVE = '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="4.5" y="3" width="15" height="18" rx="2"/><path d="M4.5 12.5h8.5M13 3v13"/></svg>';
  var EYE = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M2.5 12s3.5-6 9.5-6 9.5 6 9.5 6-3.5 6-9.5 6-9.5-6-9.5-6z"/><circle cx="12" cy="12" r="2.8"/></svg>';
  var KEYS = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="5.5" cy="7" r="1.7"/><circle cx="5.5" cy="12" r="1.7"/><circle cx="5.5" cy="17" r="1.7"/><path d="M10.5 7h9M10.5 12h9M10.5 17h9"/></svg>';
  var PIN = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 20.5s6-5.6 6-10.3a6 6 0 0 0-12 0c0 4.7 6 10.3 6 10.3z"/><circle cx="12" cy="10.2" r="2"/></svg>';
  var REPLAY = '<svg class="i-play" viewBox="0 0 24 24" aria-hidden="true"><path d="M8 5v14l11-7z"/></svg>' +
    '<svg class="i-pause" viewBox="0 0 24 24" aria-hidden="true" hidden><path d="M6 5h4v14H6zM14 5h4v14h-4z"/></svg>';

  // What the picture's marks are, for the Key.
  function keyHtml() {
    var art = function (inner) { return '<svg viewBox="0 0 28 28" aria-hidden="true">' + inner + '</svg>'; };
    return '<div class="sn-key" hidden><dl>' + [
      [art('<path class="soft" d="M14 25L3 9a18 18 0 0 1 22 0z"/>'), 'Floor a sensor sees'],
      [art('<rect x="4" y="15" width="6" height="6"/><rect x="11" y="10" width="6" height="6"/><rect x="18" y="6" width="6" height="6"/>'), 'Floor walked on'],
      [art('<circle cx="14" cy="14" r="5"/><circle class="line" cx="14" cy="14" r="10"/>'), 'A person'],
      [art('<path class="line" d="M4 22c4-9 9 1 12-7s4-6 8-9"/>'), 'Path of 8 seconds'],
      [art('<path class="line thick" d="M4 17a14 14 0 0 1 20 0"/>'), 'Someone still, this far'],
      [art('<circle cx="14" cy="14" r="4"/>'), 'A sensor']
    ].map(function (k) { return '<div><dt>' + k[0] + '</dt><dd>' + k[1] + '</dd></div>'; }).join('') + '</dl></div>';
  }

  function openSensorSheet(asking) {
    asking = asking === true;
    var panel = $('panel');
    plainPanel(panel);
    panel.innerHTML =
      '<div class="grab" aria-hidden="true"></div>' +
      '<div class="head"><div class="names"><h2 id="panel-title">Sensors</h2><p class="sub" aria-live="polite"></p></div>' +
        '<button class="close" type="button" data-close aria-label="Close">' + CLOSE + '</button></div>' +
      '<div class="stabs" role="tablist" aria-label="Which room" hidden></div>' +
      segmentsHtml([['now', RADAR, 'Now'], ['setup', TOOLS, 'Setup']], 'Sensors') +
      '<div class="panel-body sensor-body">' +
      pageHtml('now',
        '<div class="sn-see" data-col="left">' +
          '<div class="sn-home"><div class="sv-host"></div>' +
            '<div class="sn-views"><div class="sn-view" role="group" aria-label="View">' +
              '<button type="button" data-look="above" aria-pressed="true">' + ABOVE + '<span>Above</span></button>' +
              '<button type="button" data-look="eye" aria-pressed="false">' + EYE + '<span>From a sensor</span></button></div>' +
              '<button type="button" class="sn-keyb" aria-expanded="false">' + KEYS + '<span>Key</span></button></div>' +
            '<div class="sn-from" role="group" aria-label="From which sensor" hidden></div>' + keyHtml() + '</div>' +
          '<div class="sn-one" hidden></div></div>' +
        '<div class="sn-time"><div class="sv-clock"><span class="sv-status">Live</span><button type="button" class="sv-live" hidden>Back to live</button>' +
          '<span class="sv-when"></span><button type="button" class="sv-play" aria-label="Play" hidden>' + REPLAY + '</button>' +
          '<button type="button" class="sv-speed" aria-label="Playback speed: normal" hidden>1\u00d7</button></div>' +
          '<div class="sv-striprow"><button type="button" class="sv-day" data-day="1" aria-label="The day before">\u2039</button>' +
          '<canvas class="sv-strip" role="slider" tabindex="0" aria-label="The last 24 hours, to look back through"></canvas>' +
          '<button type="button" class="sv-day" data-day="-1" aria-label="The day after" disabled>\u203a</button></div></div>' +
        '<div class="sn-under"><section class="sn-ask"><h3><span class="q">Where are you?</span><span class="noted"></span></h3>' +
          '<div class="ask"><div>' + pill('LIVING_ROOM', SOFA, 'Living room', 'Living room') + pill('BEDROOM', BED, 'Bedroom', 'Bedroom') +
          pill('KITCHEN', POT, 'Kitchen', 'Kitchen') + '</div><div>' + pill('NONE', OUT, 'Not here', 'Not in any of them, or not at home') +
          pill('SPOT', PIN, 'Exact spot', 'Mark the exact spot on the floor') + '</div></div>' +
          '<div class="sn-mark" hidden><button type="button" class="sn-cancel">Cancel</button><button type="button" class="sn-here" disabled></button></div></section>' +
          '<div class="sn-air" hidden></div></div>', 'sn-now') +
      pageHtml('setup', '<div class="sn-cards">' +
        '<section class="part"><h3>Calibration</h3><div class="place"><div class="top"><div class="row"></div>' +
          '<button class="recal" type="button">Calibrate</button></div><ol></ol><button class="more" type="button" hidden></button></div></section>' +
        '<section class="part"><h3>Test walk</h3><div class="place twalk"><div class="top"><div class="row"></div>' +
          '<button class="recal tw-open" type="button">Start</button></div></div></section>' +
        '<section class="part whereask lefton"><div class="follow"><div class="names"><span class="bname">Ask where I am</span><small>8 questions a day</small></div>' +
          '<button class="sw" type="button" role="switch" aria-checked="false" aria-label="Ask me where I am 8 times a day"></button></div></section>' +
        '<section class="part"><h3>How often the sensors get it right</h3><div class="learn">' + learnRows(null) + '</div></section></div>', 'sn-setup') +
      '</div>';
    panel.querySelector('[data-close]').addEventListener('click', closeSheet);
    panel.querySelectorAll('[data-say]').forEach(function (b) {
      var what = b.getAttribute('data-say');
      b.addEventListener('click', function () { if (what === 'SPOT') { markSpot(true); } else { say(what); } });
    });
    panel.querySelector('.sn-cancel').addEventListener('click', function () { markSpot(false); });
    panel.querySelector('.sn-here').addEventListener('click', saveSpot);
    panel.querySelectorAll('[data-look]').forEach(function (b) {
      b.addEventListener('click', function () { lookFrom(b.getAttribute('data-look')); });
    });
    panel.querySelector('.sn-keyb').addEventListener('click', function () { showKey(panel.querySelector('.sn-key').hidden); });
    panel.querySelector('.sn-key').addEventListener('click', function () { showKey(false); });
    panel.querySelector('.more').addEventListener('click', function () { placeAll = !placeAll; paintPlace(); });
    panel.querySelector('.recal').addEventListener('click', function () { openWalk(true); });
    panel.querySelector('.tw-open').addEventListener('click', function () { openWalk(false, true); });
    panel.querySelector('.whereask .sw').addEventListener('click', function () {
      if (whereAsk === null) { return; }
      var was = whereAsk, to = !was;
      paintWhereAsk(to);
      post('/api/where-ask', { on: to }).then(function (r) { paintWhereAsk(r.on); })
        .catch(function (e) { problem(e.message); paintWhereAsk(was); });
    });
    loadWhereAsk();
    loadLearning();
    if (asking) { segmentNow.sensor = 'now'; }
    dressSheet(panel, 'sensor', function () { showKey(false); });
    swipeToClose(panel);
    sheet = { el: panel, target: { kind: 'sensor' }, pick: null, look: 'above', showTab: function (n, still) { showSensorTab(n, false, still); }, drawTab: drawSensorTab };
    showSheet();
    startLow(panel, true);
    requestAnimationFrame(function () { requestAnimationFrame(function () { $('sheet').classList.add('up'); }); });
    if (!sensorTurns) { sensorTurns = true; TWO_COLUMNS.addEventListener('change', setupPlace); }
    paintAsk();
    paintPlace();
    loadPlacement();
    loadTestWalk();
    showSensorTab(asking ? 0 : lastSensorTab(), true);
    loadSensors();
    if (!guest()) { resumeWalk(); }
  }

  // Setup is a segment of its own, or, in two columns, the cards under "Where are you?": there it fits, and a segment
  // would only hide it.
  var sensorTurns = false;
  function setupPlace() {
    var panel = sensorPanel();
    if (!panel) { return; }
    var wide = TWO_COLUMNS.matches, cards = panel.querySelector('.sn-cards'), home = panel.querySelector(wide ? '.sn-now' : '.sn-setup');
    if (cards.parentNode !== home) { home.appendChild(cards); }
    cards.hidden = wide && !!sheet.tab;
    panel.shell.offer('setup', !wide && !sheet.tab);
  }

  // The flat from above, drawn flat while the 3D view starts: the same framing as the view's own "from above" (the same way up,
  // clear of the buttons on the picture: CONTROLS_TOP and CONTROLS_SIDE there), so the view lands on it rather than out of nothing.
  function drawFlatWait(el) {
    if (!el || !flat) { return; }
    var w = Math.max(1, el.clientWidth), h = Math.max(1, el.clientHeight), C = h > w * 1.15 ? 56 : 0, S = C ? 0 : 88;
    var per = Math.max((flat.DEPTH + 0.6) / Math.max(1, h - C), (flat.WIDTH + 0.6) / Math.max(1, w - 2 * S));
    var x0 = flat.WIDTH / 2 - w * per / 2, z0 = flat.DEPTH / 2 - per * C / 2 - h * per / 2;
    // The view's own colours: the page's night mixed toward white (black in the light theme) in linear light, as three.js does.
    var dark = !matchMedia('(prefers-color-scheme: light)').matches;
    var night = rgb(getComputedStyle(document.documentElement).getPropertyValue('--night').trim() || '#150E0D');
    var mix = function (t) {
      return 'rgb(' + night.map(function (v) {
        var c = v / 255, lin = c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
        lin = lin * (1 - t) + (dark ? t : 0);
        var out = lin <= 0.0031308 ? lin * 12.92 : 1.055 * Math.pow(lin, 1 / 2.4) - 0.055;
        return Math.round(Math.max(0, Math.min(1, out)) * 255);
      }).join(',') + ')';
    };
    el.style.background = 'rgb(' + night.join(',') + ')';
    el.innerHTML = '<svg viewBox="' + [x0, z0, w * per, h * per].map(function (n) { return n.toFixed(4); }).join(' ') + '" aria-hidden="true">' +
      '<rect fill="' + mix(dark ? 0.04 : 0.035) + '" x="0" y="0" width="' + flat.WIDTH + '" height="' + flat.DEPTH + '"/><g fill="' + mix(dark ? 0.22 : 0.14) + '">' +
      flat.WALLS.map(function (q) {
        var len = Math.hypot(q[2] - q[0], q[3] - q[1]), a = Math.atan2(q[3] - q[1], q[2] - q[0]) * 180 / Math.PI;
        return '<rect class="wall" x="0" y="' + (-q[4] / 2) + '" width="' + len.toFixed(3) + '" height="' + q[4] + '" transform="translate(' + q[0] + ' ' + q[1] + ') rotate(' + a.toFixed(2) + ')"/>';
      }).join('') + '</g></svg>';
  }

  // ── The sensors by number ──
  // The sheet has a tab for all of them together and one for each sensor, with its room's icon. A sensor's
  // tab shows what it sees from where it hangs; its room is a label that switches no light, set on the server and only
  // read here. A room's dot is lit while someone is in that room, whichever sensor sees them; while looking back the
  // dots, which are about now, go.
  // Asked twice a second on a sensor's tab, every two seconds on the All tab.
  var sensorList = [], timelineMod = null;
  // The rooms in the order the page lists them everywhere on the sheet: tabs and answers.
  var SENSOR_ROOMS = [['LIVING_ROOM', SOFA, 'Living room'], ['BEDROOM', BED, 'Bedroom'], ['KITCHEN', POT, 'Kitchen']];

  function loadTimeline() {
    return timelineMod ? Promise.resolve(timelineMod) : import('/timeline.js?v=' + version()).then(function (m) { timelineMod = m; return m; });
  }

  function firstSensors() {
    fetch('/api/sensors', { credentials: 'same-origin', cache: 'no-store' })
      .then(function (r) { return r.ok ? r.json() : []; })
      .then(function (list) { if (!sensorList.length) { sensorList = inOrder(list); } return loadTimeline(); })
      .catch(function () { /* the sheet asks for itself */ });
  }

  function loadSensors() {
    var panel = sensorPanel();
    if (!panel) { return; }
    var again = function () { setTimeout(function () { if (sensorPanel() === panel) { loadSensors(); } }, sheet && sheet.tab ? SEEN_MS : 2000); };
    if (document.hidden) { again(); return; }
    fetch('/api/sensors', { credentials: 'same-origin', cache: 'no-store' })
      .then(function (r) { return r.ok ? r.json() : Promise.reject(new Error('no answer')); })
      .then(function (list) { var first = !sensorList.length; sensorList = inOrder(list); paintSensors(); if (first) { paintPlace(); } })
      .catch(function () { /* the last answer stays; asked again in a moment */ })
      .then(again);
  }

  // The sensors by their rooms, in the rooms' order; one with no room yet comes last, by its number.
  function inOrder(list) {
    var rank = function (s) {
      var at = SENSOR_ROOMS.map(function (r) { return r[0]; }).indexOf(s.room);
      return at < 0 ? SENSOR_ROOMS.length : at;
    };
    return list.slice().sort(function (a, b) { return rank(a) - rank(b) || a.number - b.number; });
  }

  function sensorRoom(room) { return SENSOR_ROOMS.filter(function (r) { return r[0] === room; })[0] || []; }

  function roomName(room) { return sensorRoom(room)[2]; }

  // A sensor goes by its room's name once it has one, else by its number.
  function sensorName(s) { return roomName(s.room) || 'Sensor ' + s.number; }

  function sensorOf(number) { return sensorList.filter(function (s) { return s.number === number; })[0]; }

  // The tab opened last, so a look at one sensor is a tap away next time too. 0 is All.
  function lastSensorTab() {
    var n = 0;
    try { n = +localStorage.getItem('sensorTab') || 0; } catch (e) { /* no storage: All */ }
    return sensorOf(n) ? n : 0;
  }

  // Where a tab stands in the row: All first, then the sensors in their order.
  function tabPlace(n) { return n ? 1 + sensorList.indexOf(sensorOf(n)) : 0; }

  function paintSensorTabs() {
    var panel = sensorPanel(), bar = panel && panel.querySelector('.stabs');
    // The walk has the sheet to itself.
    if (!bar || sheet.walking) { return; }
    var n = roomsNow();
    bar.classList.toggle('then', lookingBack());
    paintTabs(bar, sensorList, showSensorTab, function (b, s) {
      var on = !!(s.now && s.now.online), there = s.room ? !!n[s.room] : on && s.now.present;
      b.classList.toggle('lit', on && there);
      b.classList.toggle('off', !on);
      return !on ? ', off' : there ? ', someone is there' : '';
    });
  }

  // How many people are in each room now, by its name. Someone only a range radar feels has no place on the floor: they
  // count as being in that sensor's own room, unless someone is known to be there.
  function roomsNow() {
    var n = counts();
    sensorList.forEach(function (s) {
      if (s.room && s.now && s.now.online && s.now.present && !s.now.people && !n[s.room]) { n[s.room] = 1; }
    });
    return n;
  }

  // Whether the sheet shows a moment of the recording rather than now.
  function lookingBack() { return !!sheet && (sheet.time ? sheet.time.looking : sheet.at != null); }

  // A row of tabs: All, then these sensors by their rooms' icons, or by its number for one with no room. extra dresses a
  // sensor's tab with a dot of its own and gives what its spoken name adds.
  function paintTabs(bar, list, pick, extra) {
    // The whole sheet takes the colour of the room it is about; All has none.
    var now = sheet.tab && sensorOf(sheet.tab), of = now && now.room;
    if (of) { sheet.el.setAttribute('data-room', of); } else { sheet.el.removeAttribute('data-room'); }
    bar.hidden = list.length < 2;
    if (bar.hidden) { return; }
    var order = list.map(function (s) { return s.number; }).join();
    if (bar.order !== order) {
      bar.order = order;
      bar.innerHTML = '<button type="button" role="tab" data-tab="0">All</button>' + list.map(function (s) {
        return '<button type="button" role="tab" data-tab="' + s.number + '"><span></span>' + (extra ? '<i></i>' : '') + '</button>';
      }).join('');
      bar.querySelectorAll('[data-tab]').forEach(function (b) {
        b.addEventListener('click', function () { pick(+b.getAttribute('data-tab')); });
      });
    }
    bar.querySelectorAll('[data-tab]').forEach(function (b) {
      var n = +b.getAttribute('data-tab'), s = n && sensorOf(n);
      b.setAttribute('aria-selected', String(n === sheet.tab));
      if (!s) { return; }
      if (b.getAttribute('data-room') !== (s.room || '')) {
        b.setAttribute('data-room', s.room || '');
        b.querySelector('span').innerHTML = sensorRoom(s.room)[1] || n;
        b.title = sensorName(s);
      }
      b.setAttribute('aria-label', sensorName(s) + (extra ? extra(b, s) : ''));
    });
  }

  // Lays tab n out on the sheet, sliding in from that side (from) when it is a tap that brought it.
  function putSensorTab(n, from) {
    var panel = sensorPanel(), home = panel.querySelector('.sn-home'), one = panel.querySelector('.sn-one');
    sheet.tab = n;
    home.className = 'sn-home' + from;
    one.className = 'sn-one' + from;
    home.hidden = !!n;
    one.hidden = !n;
    panel.querySelector('.sn-under').className = 'sn-under' + from;
    panel.querySelector('.sn-ask').hidden = !!n;
    panel.querySelector('.sn-now').scrollTop = 0;
    setupPlace();
    one.innerHTML = n ? fanHtml() + roomHtml(sensorOf(n)) : '';
    paintSensors();
  }

  // The tab beside the one shown, drawn for a swipe. All has its flat drawn from above, as it has until the 3D view starts.
  function drawSensorTab(n) {
    var panel = sheet.el;
    Object.assign(sheet, { at: lookingBack() ? sheet.time.at : null, time: null, view: null, past: null, then: null, marking: false, look: 'above' });
    panel.shell = {
      offer: function (id, on) {
        var now = on && segmentNow.sensor === id ? id : 'now', bar = panel.querySelector('.segs');
        bar.hidden = !on;
        bar.querySelectorAll('[data-seg]').forEach(function (b) {
          b.hidden = b.getAttribute('data-seg') === id && !on;
          b.setAttribute('aria-selected', String(b.getAttribute('data-seg') === now));
        });
        panel.querySelectorAll('.seg-page').forEach(function (p) { p.classList.toggle('shown', p.getAttribute('data-page') === now); });
      }
    };
    showKey(false);
    putSensorTab(n, '');
    if (n) { return; }
    panel.querySelector('.sv-host').innerHTML = '<div class="sv-wait"></div>';
    drawFlatWait(panel.querySelector('.sv-wait'));
  }

  function showSensorTab(n, first, still) {
    var panel = sensorPanel();
    if (!panel || !first && sheet.tab === n) { return; }
    if (!still) { stopPaging(); }
    var mine = sheet, was = mine.tab, one = panel.querySelector('.sn-one');
    // The moment looked at comes along to the next tab.
    mine.at = mine.time && mine.time.looking ? mine.time.at : null;
    markSpot(false);
    showKey(false);
    if (mine.dispose) { mine.dispose(); }
    // Which showing this is: a view that loads after the next tap on a tab must not start any more.
    var turn = mine.turn = (mine.turn || 0) + 1;
    try { localStorage.setItem('sensorTab', String(n)); } catch (e) { /* not remembered */ }
    mine.dispose = function () {
      if (mine.time) { mine.time.close(); }
      if (mine.view) { mine.view.close(); }
      mine.time = mine.view = mine.past = mine.then = null;
    };
    putSensorTab(n, first || still ? '' : ' ' + (tabPlace(n) > tabPlace(was) ? 'from-right' : 'from-left'));
    loadTimeline().then(function (m) {
      if (sheet !== mine || mine.turn !== turn) { return; }
      var at = mine.at;
      mine.time = m.timeline({
        root: panel, api: '/api/sensors/' + (n ? n + '/' : '') + 'history', at: at, opened: first,
        show: function (f, ms) {
          mine.past = f;
          if (n) { paintFan(one.querySelector('.fan'), f.seen, ms); } else { mine.then = null; if (mine.view) { mine.view.show(f); } }
          paintSensors();
        },
        jumped: function () { if (mine.view) { mine.view.jumped(); } if (mine.time) { paintSensors(); } },
        live: function () { mine.past = mine.then = null; if (mine.view) { mine.view.live(); } paintSensors(); }
      });
      mine.at = null;
      paintSensors();
    }).catch(function () {
      if (sheet === mine && mine.turn === turn) { problem('The last days couldn\u2019t load. Try again in a moment.'); }
    });
    if (!n) { openHomeView(mine, turn, first); }
  }

  // The home's 3D view (three.js) takes a third of a second to start, which stalled the sheet half way up; it starts once
  // the sheet is up, or a swipe to its tab has come to rest, and its placeholder holds the room meanwhile.
  function openHomeView(mine, turn, first) {
    var panel = mine.el, host = panel.querySelector('.sv-host');
    host.innerHTML = '<div class="sv-wait"></div>';
    drawFlatWait(host.querySelector('.sv-wait'));
    lookFrom('above');
    (first ? afterSlide(panel) : pagingOver()).then(function () {
      return sheet === mine && mine.turn === turn ? import('/sensor-view.js?v=' + version()) : null;
    }).then(function (m) {
      if (!m || sheet !== mine || mine.turn !== turn) { return; }
      mine.view = m;
      m.open(host, {
        said: function (rooms) { mine.then = rooms || []; mine.then.none = !rooms; paintSensors(); },
        turned: function () { mine.look = 'around'; paintLook(); },
        spotted: function (on) { mine.spotted = on; paintAsk(); }
      });
      m.look(mine.look, mine.eye);
      m.mark(!!mine.marking);
      if (mine.past) { m.show(mine.past); }
    }).catch(function () {
      var wait = host.querySelector('.sv-wait');
      if (sheet === mine && wait) { wait.innerHTML = '<span>The 3D view couldn\u2019t load. Close and open again in a moment.</span>'; }
    });
  }

  // Where the flat is looked at from: above, a sensor (the first one with a known place, else the one picked), or
  // wherever a finger has turned it, which is neither.
  function lookFrom(how, number) {
    if (!sensorPanel()) { return; }
    var eyes = sensorList.filter(function (s) { return sensorPlaces()[s.number]; });
    if (how === 'eye' && !eyes.length) { return; }
    if (how === 'eye') { sheet.eye = number || (sensorOf(sheet.eye) ? sheet.eye : eyes[0].number); markSpot(false); }
    sheet.look = how;
    if (sheet.view) { sheet.view.look(how, sheet.eye); }
    paintLook();
  }

  function paintLook() {
    var panel = sensorPanel(), row = panel && panel.querySelector('.sn-from');
    if (!row) { return; }
    panel.querySelectorAll('[data-look]').forEach(function (b) { b.setAttribute('aria-pressed', String(b.getAttribute('data-look') === sheet.look)); });
    row.hidden = sheet.look !== 'eye';
    var places = sensorPlaces(), eyes = sensorList.filter(function (s) { return places[s.number]; });
    setHtml(row, eyes.map(function (s) {
      return '<button type="button" data-eye="' + s.number + '" data-room="' + esc(s.room || '') + '"><i></i>' + esc(sensorName(s)) + '</button>';
    }).join(''));
    row.querySelectorAll('[data-eye]').forEach(function (b) {
      var n = +b.getAttribute('data-eye'), s = sensorOf(n);
      b.setAttribute('aria-pressed', String(n === sheet.eye));
      b.classList.toggle('off', !(s && s.now && s.now.online));
      b.onclick = function () { lookFrom('eye', n); };
    });
  }

  function showKey(on) {
    var panel = sensorPanel();
    if (!panel) { return; }
    var box = panel.querySelector('.sn-key'), b = panel.querySelector('.sn-keyb');
    box.hidden = !on;
    b.setAttribute('aria-expanded', String(on));
  }

  // Escape first puts away what lies over the picture; the next one closes the sheet.
  document.addEventListener('keydown', function (e) {
    var panel = e.key === 'Escape' && sensorPanel(), key = panel && !sheet.walking && panel.querySelector('.sn-key');
    if (!key || (key.hidden && !sheet.marking)) { return; }
    e.stopPropagation();
    var back = panel.querySelector(key.hidden ? '[data-say="SPOT"]' : '.sn-keyb');
    if (key.hidden) { markSpot(false); } else { showKey(false); }
    back.focus({ preventScroll: true });
  }, true);

  // What one sensor sees, drawn from above in its own frame: the sensor at the foot looking up the picture, 60° to
  // either side and six metres deep, wherever it really hangs. People are dots; someone its range radar feels but the
  // tracker can't place is an arc at that distance, since that radar gives no direction (as in the 3D view).
  var SEEN_MS = 500, SEES = 6, FAN = { w: 340, h: 186, x: 170, y: 178, m: 28 };

  function fanArc(metres) {
    var r = metres * FAN.m, dx = r * Math.sin(Math.PI / 3), dy = r / 2;
    return 'M' + (FAN.x - dx).toFixed(1) + ' ' + (FAN.y - dy).toFixed(1) + 'A' + r.toFixed(1) + ' ' + r.toFixed(1) + ' 0 0 1 ' + (FAN.x + dx).toFixed(1) + ' ' + (FAN.y - dy).toFixed(1);
  }

  function fanHtml() {
    var marks = [2, 4, 6].map(function (m) {
      return '<path class="fan-ring" d="' + fanArc(m) + '"/><text x="' + (FAN.x + m * FAN.m * Math.sin(Math.PI / 3) + 5).toFixed(1) + '" y="' + (FAN.y - m * FAN.m / 2 + 9).toFixed(1) + '">' + m + ' m</text>';
    }).join('');
    return '<svg class="fan" viewBox="0 0 ' + FAN.w + ' ' + FAN.h + '" role="img">' +
      '<path class="fan-field" d="' + fanArc(SEES) + 'L' + FAN.x + ' ' + FAN.y + 'Z"/>' + marks +
      '<g class="fan-echo"><path/><text text-anchor="middle"/></g>' +
      [1, 2, 3].map(function (n) { return '<g class="fan-who" data-n="' + n + '"><circle class="fan-halo" r="13"/><circle r="6.5"/></g>'; }).join('') +
      '<circle class="fan-eye" cx="' + FAN.x + '" cy="' + FAN.y + '" r="5"/></svg>';
  }

  // Which way that is in the home: the flat small from above, the sensor where it hangs and the floor in front of it in
  // the same colour. The floor it can't see behind a wall is left out as the 3D view does, by the first wall in the way.
  function roomHtml(s) {
    var p = s && sensorPlaces()[s.number];
    if (!p || !flat) { return ''; }
    var W = flat.WIDTH, D = flat.DEPTH, pts = [p.x + ',' + p.z];
    var outer = [[0.25, 0.25, W - 0.25, 0.25], [W - 0.25, 0.25, W - 0.25, D - 0.25], [W - 0.25, D - 0.25, 0.25, D - 0.25], [0.25, D - 0.25, 0.25, 0.25]];
    for (var i = 0; i <= 60; i++) {
      var a = (p.facing + (2 * i - 60) * (p.bearing || 1)) * Math.PI / 180, dx = Math.cos(a), dz = Math.sin(a), far = SEES + (p.offset || 0);
      flat.WALLS.concat(outer).forEach(function (w) {
        var ex = w[2] - w[0], ez = w[3] - w[1], den = dx * ez - dz * ex;
        if (Math.abs(den) < 1e-9) { return; }
        var t = ((w[0] - p.x) * ez - (w[1] - p.z) * ex) / den, u = ((w[0] - p.x) * dz - (w[1] - p.z) * dx) / den;
        if (t > 0.05 && u >= 0 && u <= 1 && t < far) { far = t; }
      });
      pts.push((p.x + dx * far).toFixed(2) + ',' + (p.z + dz * far).toFixed(2));
    }
    return '<svg class="sn-room" viewBox="-0.1 -0.1 ' + (W + 0.2) + ' ' + (D + 0.2) + '" role="img" aria-label="Where it hangs and which way it looks">' +
      '<polygon points="' + pts.join(' ') + '"/>' + flat.WALLS.map(function (w) {
        return '<line x1="' + w[0] + '" y1="' + w[1] + '" x2="' + w[2] + '" y2="' + w[3] + '" stroke-width="' + Math.max(0.09, w[4]) + '"/>';
      }).join('') + '<circle cx="' + p.x + '" cy="' + p.z + '" r=".3"/></svg>';
  }

  function paintFan(svg, seen, glide) {
    svg.style.setProperty('--glide', glide + 'ms');
    var people = seen ? seen.people : [];
    svg.querySelectorAll('.fan-who').forEach(function (g) {
      var p = people.filter(function (q) { return q.n === +g.getAttribute('data-n'); })[0];
      if (p) {
        var far = Math.sqrt(p.x * p.x + p.y * p.y), k = far > SEES ? SEES / far : 1;
        var go = function () {
          g.style.setProperty('--slide-x', (FAN.x + p.x * k * FAN.m).toFixed(1) + 'px');
          g.style.setProperty('--slide-y', (FAN.y - p.y * k * FAN.m).toFixed(1) + 'px');
        };
        // Someone new appears where they are; from then on the dot glides between two answers.
        if (!g.classList.contains('here')) { g.style.transition = 'none'; go(); g.getBoundingClientRect(); g.style.transition = ''; }
        go();
      }
      g.classList.toggle('here', !!p);
    });
    var away = !seen || people.length ? null : seen.still != null ? seen.still : seen.moving;
    var echo = svg.querySelector('.fan-echo');
    echo.classList.toggle('here', away != null);
    if (away != null) {
      var at = Math.max(0.4, Math.min(SEES, away)), label = (seen.still != null ? 'Someone still, ' : 'Someone moving, ') + (Math.round(away * 10) / 10) + ' m', t = echo.querySelector('text');
      echo.querySelector('path').setAttribute('d', fanArc(at));
      t.setAttribute('x', FAN.x);
      // Above its arc, or just inside it at the far edge.
      t.setAttribute('y', (FAN.y - at * FAN.m + (at > 5.4 ? 17 : -7)).toFixed(1));
      if (t.textContent !== label) { t.textContent = label; }
    }
    svg.setAttribute('aria-label', !seen ? 'Off' : people.length ? people.length + (people.length > 1 ? ' people' : ' person') + ' in view'
      : away != null ? 'Someone ' + (Math.round(away * 10) / 10) + ' metres away' : 'Nobody in view');
  }

  // What a sensor sees, in words: "1 person", else someone its range radar alone feels.
  function seenWords(seen, lead) {
    var n = seen ? seen.people.length : 0;
    return n ? lead + n + (n > 1 ? ' people' : ' person') : seen && seen.still != null ? 'Someone still' : seen && seen.moving != null ? 'Someone moving' : '';
  }

  function roomChip(id, name, n) {
    return '<span class="tag state on" data-room="' + esc(id || '') + '">' + esc(name) + (n > 1 ? '<span class="count">' + PERSON + n + '</span>' : '') + '</span>';
  }

  // The All tab's line: the rooms with someone in them, now or at the moment looked at.
  function homeLine() {
    if (lookingBack()) {
      var then = sheet.then;
      return !then ? null : then.none ? state('Nothing recorded then') : then.map(function (r) { return roomChip(r.id, r.name, r.people); }).join('') || state('Nobody seen');
    }
    var up = sensorList.filter(function (s) { return s.now && s.now.online; });
    if (!sensorList.length) { return null; }
    if (!up.length) {
      var last = sensorList.map(function (s) { return s.now && s.now.quietSince; }).filter(Boolean).sort().pop();
      return last && Date.now() - Date.parse(last) < AWAY_MS ? tag(offSince('Not answering', last), true) : state(offSince('Sensors off', last));
    }
    var n = roomsNow();
    return SENSOR_ROOMS.filter(function (r) { return n[r[0]]; }).map(function (r) { return roomChip(r[0], r[2], n[r[0]]); }).join('') ||
      state(up.some(function (s) { return s.now.present; }) ? 'Someone here' : 'Nobody seen', up.some(function (s) { return s.now.present; }));
  }

  // One sensor's line: what it sees, or since when it is quiet.
  function sensorLine(s) {
    if (lookingBack()) {
      var past = sheet.past;
      if (!past) { return null; }
      var saw = seenWords(past.seen, 'Saw ');
      return !past.seen ? state('Nothing recorded then') : state(saw || 'Saw nobody', !!saw);
    }
    var now = s.now;
    if (!now || !now.online) { return now && !quietLong(now) ? tag(offSince('Not answering', now.quietSince), true) : state(offSince('Off', now && now.quietSince)); }
    var sees = now.present && (seenWords(s.seen, 'Seeing ') || 'Someone here');
    // Through a door it can see into the next room: the room's own dot stays unlit then.
    return state(sees || 'Nobody', !!sees) + (sees && s.room && !roomsNow()[s.room] ? '<span class="tag">outside this room</span>' : '');
  }

  function paintSensors() {
    var panel = sensorPanel();
    if (!panel || sheet.walking || sheet.tab == null) { return; }
    paintSensorTabs();
    paintLook();
    paintAsk();
    var s = sheet.tab && sensorOf(sheet.tab), back = lookingBack();
    panel.querySelector('h2').textContent = s ? sensorName(s) : 'Sensors';
    var line = s ? sensorLine(s) : homeLine();
    if (line != null) { setHtml(panel.querySelector('.head .sub'), line); }
    // "Live" only while something is read: a sensor that is off shows nothing of now.
    var quiet = s ? !(s.now && s.now.online) : sensorList.length > 0 && !sensorList.some(function (x) { return x.now && x.now.online; });
    var word = panel.querySelector('.sv-status');
    setHtml(word, quiet ? 'Off now' : 'Live');
    word.classList.toggle('none', quiet);
    var air = panel.querySelector('.sn-air'), one = panel.querySelector('.sn-one'), fan = one.querySelector('.fan');
    var on = !!(s && s.now && s.now.online), co = on ? s.now.co2 : null;
    air.hidden = co == null;
    if (!s || !fan) { return; }
    if (!back) { paintFan(fan, s.seen, SEEN_MS); }
    one.classList.toggle('off', back ? !!sheet.past && !sheet.past.seen : !on);
    if (co == null) { return; }
    // The air is always now: while looking back it says so.
    var level = co2Level(co);
    setHtml(air, '<button type="button" class="' + level + '" aria-label="Air in the ' + esc(sensorName(s).toLowerCase()) + ' now: ' + co2(co) + '">' + AIR +
      '<span>Air' + (back ? ' now' : '') + '</span><b>' + co2(co) + '</b><em>' + { good: 'Fresh', near: 'Getting stuffy', bad: 'Stuffy' }[level] + '</em>' + CHEVRON + '</button>');
    air.firstChild.onclick = function () { openRoomAir(s.number); };
  }

  // The Air sheet on this sensor's room.
  function openRoomAir(number) {
    if (sheet.dispose) { sheet.dispose(); }
    openAir('co2', number);
  }

  // Whether the phone is asked "Where are you?" at random moments; null until the server has said.
  var whereAsk = null;

  // Not read: the switch would do nothing when tapped, so ask again while the sheet is open.
  function loadWhereAsk() {
    var panel = sensorPanel();
    fetch('/api/where-ask', { credentials: 'same-origin', cache: 'no-store' })
      .then(function (r) { return r.ok ? r.json() : Promise.reject(new Error('no answer')); })
      .then(function (r) { paintWhereAsk(r.on); })
      .catch(function () { setTimeout(function () { if (panel && sensorPanel() === panel) { loadWhereAsk(); } }, 10000); });
  }

  function paintWhereAsk(on) {
    whereAsk = on;
    var panel = sensorPanel();
    var sw = panel && panel.querySelector('.whereask .sw');
    if (!sw) { return; }
    sw.classList.toggle('on', !!on);
    sw.setAttribute('aria-checked', String(!!on));
  }

  // The lights rule against the shadow model, per room: how often each was right on your answers. The model is
  // only ever scored on moments it did not learn from. Answers to the phone's random question are the fair sample.
  function loadLearning() {
    var panel = sensorPanel();
    fetch('/api/occupancy', { credentials: 'same-origin', cache: 'no-store' })
      .then(function (r) { return r.ok ? r.json() : Promise.reject(new Error('no answer')); })
      .then(paintLearning)
      .catch(function () { setTimeout(function () { if (panel && sensorPanel() === panel) { loadLearning(); } }, 10000); });
  }

  // A row per room: its name, how often the sensors were right about who is in it, and on how many answers that rests.
  function learnRows(rooms, waiting) {
    return SENSOR_ROOMS.map(function (q) {
      var r = rooms && rooms[q[2]], fair = r && r.fairScored > 0, of = !r ? 0 : fair ? r.fairScored : r.scored;
      var lights = rightPct(fair ? r.fairRuleRight : r && r.ruleRight, of);
      // Few answers from inside the room say little about whether the lights come on.
      var on = !rooms ? waiting || '' : !of ? 'No answers yet' : of + (of > 1 ? ' answers' : ' answer') + (r.saidIn < 5 ? ', ' + r.saidIn + ' from inside' : '');
      return '<div class="lroom" data-room="' + q[0] + '"><div class="ltop"><span class="lname">' + q[1] + q[2] + '</span><span class="lof">' + on + '</span>' +
        (of ? '<b class="lscore">' + lights + '%</b>' : '') + '</div>' + (of ? '<div class="lmeter"><i class="rule" style="width:' + lights + '%"></i></div>' : '') + '</div>';
    }).join('');
  }

  function rightPct(right, of) { return of ? Math.round(100 * right / of) : 0; }

  // How often the sensors were right, on the fair sample (the random asks) when there is one.
  function paintLearning(state) {
    var panel = sensorPanel();
    var box = panel && panel.querySelector('.learn');
    if (!box) { return; }
    // Just after a restart the model has not looked at the answers yet (it does two minutes in): say so and
    // look again, rather than say there are no answers.
    if (state && state.trainedAt == null) { setHtml(box, learnRows(null, 'Not counted yet')); setTimeout(function () { if (sensorPanel() === panel) { loadLearning(); } }, 20000); return; }
    setHtml(box, learnRows(state && state.rooms || {}));
  }

  // A tap on the phone's "Where are you?" notification opens the four answers: from a fresh start through the link,
  // or, with the app already open, through a word from the service worker.
  // The monthly "Time to calibrate" notification opens the same sheet on the walk's section.
  var openFor = new URLSearchParams(location.search).get('ask');
  var askOnOpen = openFor === 'where', calibrateOnOpen = openFor === 'calibrate', testWalkOnOpen = openFor === 'testwalk';
  if (openFor) { history.replaceState(null, '', location.pathname); }
  if ('serviceWorker' in navigator) {
    navigator.serviceWorker.addEventListener('message', function (e) {
      if (e.data && e.data.open === 'calibrate') { calibrateOnOpen = true; if (sensorCard) { openForCalibration(); } return; }
      if (!e.data || e.data.open !== 'ask') { return; }
      if (sensorCard) { if (!sensorPanel()) { closeSheet(); openSensorSheet(true); } else if (!sheet.walking) { sheet.el.shell.show('now'); showSensorTab(0); } } else { askOnOpen = true; }
    });
  }

  // The test walk's first step, from a link: nothing is kept until its Start is tapped.
  function openForTestWalk() {
    // The walk is drawn on the floor plan: with the plan still on its way this is asked again once it is here.
    if (!flat) { return; }
    testWalkOnOpen = false;
    if (guest()) { return; }
    if (!sensorPanel()) { closeSheet(); openSensorSheet(true); }
    if (sensorPanel() && !sheet.walking) { openWalk(false, true); }
  }

  // The Sensors sheet on its All tab, with the card that starts the walk in view.
  function openForCalibration() {
    calibrateOnOpen = false;
    if (guest()) { return; }
    if (!sensorPanel()) { closeSheet(); openSensorSheet(true); } else if (!sheet.walking) { showSensorTab(0); }
    var part = sensorPanel() && sensorPanel().querySelector('.place');
    if (!part || sheet.walking) { return; }
    sheet.el.shell.show('setup');
    setTimeout(function () { if (part.isConnected && TWO_COLUMNS.matches) { part.scrollIntoView({ block: 'center' }); } }, 450);
  }

  // The open sensor sheet, if that is what is showing.
  function sensorPanel() { return sheet && sheet.target.kind === 'sensor' ? sheet.el : null; }

  // One answer to "Where are you?": the thing one is near in that room, and its name.
  function pill(area, icon, label, spoken) {
    return '<button class="say" type="button" data-say="' + area + '" aria-pressed="false" aria-label="' + spoken + '">' +
      icon + '<span>' + label + '</span></button>';
  }

  // Where the user says they are: kept with what the sensor saw, so the rule can be tuned later, and the lights
  // follow their word at once.
  function say(which) {
    if (saying || !sensorCard) { return; }
    saying = which;
    paintAsk();
    post('/api/feedback', { room: which }).then(function (r) {
      saying = null;
      note(which, r.at);
    }).catch(function (e) {
      saying = null;
      problem(e.message);
      paintAsk();
    });
  }

  function note(which, at) {
    noted = { said: which, at: at, until: Date.now() + NOTED_MS };
    paintAsk();
    setTimeout(function () { if (noted && noted.until <= Date.now()) { noted = null; paintAsk(); } }, NOTED_MS + 50);
  }

  // Marking the exact spot: the answers make way for one button that waits for a tap on the floor, seen from above. A
  // spot can also be marked for the moment looked at; the rooms' answers are always about now.
  function markSpot(on) {
    if (!sensorPanel() || !!sheet.marking === on) { return; }
    sheet.marking = on;
    sheet.spotted = false;
    if (on) { showKey(false); if (sheet.look !== 'above') { lookFrom('above'); } }
    if (sheet.view) { sheet.view.mark(on); }
    paintAsk();
  }

  function saveSpot() {
    var mine = sheet, spot = mine.view && mine.view.spot(lookingBack() ? mine.time.at : null);
    if (!spot || mine.saving) { return; }
    mine.saving = true;
    paintAsk();
    post('/api/sensor/spot', spot).then(function () {
      mine.saving = false;
      if (sheet === mine) {
        markSpot(false);
        // A refusal still on show is no longer true.
        var slot = mine.el.querySelector('.note-slot');
        if (slot) { slot.classList.remove('up'); }
      }
      note('SPOT', new Date(spot.at).toISOString());
    }).catch(function (e) {
      mine.saving = false;
      problem([SIGNED_OUT, NO_CONNECTION].indexOf(e.message) < 0 ? 'The spot was not saved. Try again.' : e.message);
      paintAsk();
    });
  }

  // The answer just given stays lit for a moment, with a chip by the heading saying when it was noted.
  function paintAsk() {
    var panel = sensorPanel();
    if (!panel) { return; }
    var at = noted ? clock(noted.at) : '', back = lookingBack(), then = back && sheet.time && sheet.time.at ? hourOf(sheet.time.at) : '';
    setHtml(panel.querySelector('.noted'), noted ? '<span class="tag done">' + CHECK + esc(at ? 'Noted ' + at : 'Noted') + '</span>'
      : saying ? '<span class="tag">Noting\u2026</span>' : '');
    setHtml(panel.querySelector('.sn-ask .q'), sheet.marking ? (then ? 'Where were you at ' + then + '?' : 'Where are you?') : back ? 'Where are you now?' : 'Where are you?');
    panel.querySelectorAll('[data-say]').forEach(function (b) {
      var area = b.getAttribute('data-say');
      var on = noted ? noted.said === area : saying === area;
      b.classList.toggle('picked', on);
      b.setAttribute('aria-pressed', on ? 'true' : 'false');
      if (area === 'SPOT') { setHtml(b.querySelector('span'), then ? 'Spot at ' + then : 'Exact spot'); }
    });
    panel.querySelector('.ask').hidden = !!sheet.marking;
    panel.querySelector('.sn-mark').hidden = !sheet.marking;
    panel.querySelector('.sn-home').classList.toggle('marking', !!sheet.marking && !sheet.spotted);
    var go = panel.querySelector('.sn-here');
    go.disabled = !sheet.spotted || !!sheet.saving;
    setHtml(go, sheet.saving ? 'Saving\u2026' : !sheet.spotted ? '<i></i>Tap the floor' : back ? 'I was here' : 'I\u2019m here');
  }

  // A moment as the strip above it writes one: "23:29".
  function hourOf(ms) {
    var d = new Date(ms), two = function (n) { return (n < 10 ? '0' : '') + n; };
    return two(d.getHours()) + ':' + two(d.getMinutes());
  }

  function clock(iso) {
    var d = new Date(iso);
    return isNaN(d.getTime()) ? '' : d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  }

  // ── Where the sensor stands ──

  // "Today 22:35", "Yesterday 09:12", else "Mon 27 Oct 14:00".
  function metres(m) { return m.toFixed(m < 10 ? 1 : 0) + ' m'; }

  var placementFailed = false;
  function loadPlacement() {
    if (!wholeHouse()) { return; }
    fetch('/api/sensor/placement', { credentials: 'same-origin' })
      .then(function (r) { return r.ok ? r.json() : Promise.reject(new Error('placement ' + r.status)); })
      .then(function (p) {
        placementFailed = false;
        placement = p;
        keepAs('placement', JSON.stringify({ placement: p.placement, others: p.others }));
        paintPlace();
        if (!holding) { paintMapSensor(); }
      })
      .catch(function () { placementFailed = true; paintPlace(); /* the card keeps what it showed; the next poll will do */ });
  }

  function lower(t) { return t ? t.charAt(0).toLowerCase() + t.slice(1) : ''; }
  function upper(t) { return t ? t.charAt(0).toUpperCase() + t.slice(1) : ''; }

  // Since when the sensors are calibrated and when the phone is reminded to do it again (a month on, as the server's
  // CalibrationReminder does); every past time folds away below, with how far off the readings still were. A walk corrects
  // how the sensors aim and measure: only the owner moves a sensor, by hand, so nothing here says the app did.
  var REMIND_MS = 30 * 86400000;
  // The sensors whose readings say they were moved or turned, by their rooms: only asked, as only the owner knows.
  function movedWords(numbers) {
    var names = numbers.map(function (n) { var s = sensorOf(n); return s ? sensorName(s) : 'Sensor ' + n; });
    return names.map(function (t, i) { return i ? lower(t) : t; }).join(' or ') + (sensorOf(numbers[0]) ? ' sensor' : '') + ' moved or turned?';
  }

  function paintPlace() {
    var panel = sensorPanel();
    if (!panel) { return; }
    var box = panel.querySelector('.place'), p = placement;
    var row = box.querySelector('.row'), list = box.querySelector('ol'), more = box.querySelector('.more');
    var walks = p ? (p.recalibrations || []) : [];
    // The nightly look's word: how closely two sensors agree on where the same person is, and a warning once they no
    // longer do, which only a walk puts right.
    var check = p && p.check || {}, agree = check.apart != null && !check.wantsWalk ? '<span class="count">Agree within ' + Math.max(1, Math.round(check.apart * 100)) + ' cm</span>' : '';
    setHtml(row, p && p.walked ? (check.wantsWalk ? tag(check.moved && check.moved.length ? movedWords(check.moved) : 'Sensors disagree', true) : state('Calibrated')) + '<span class="count">' + CLOCK + esc(upper(dayName(p.walked))) + '</span>' + agree +
        (check.wantsWalk ? '' : Date.now() < p.walked + REMIND_MS ? '<span class="count">' + BELL + 'Next ' + esc(dayName(p.walked + REMIND_MS)) + '</span>' : tag('Due again', true))
      : p ? state('Not calibrated yet') : state(placementFailed ? 'Couldn’t be fetched just now' : 'One moment…'));
    // Folded away until asked for: the card is about now.
    var shown = placeAll ? walks : [];
    list.hidden = !shown.length;
    list.innerHTML = shown.map(function (m) {
      // How far off its readings still were after it; a sensor itself is only ever moved by hand.
      var off = m.error > 0 ? 'Off by ' + (m.error < 1 ? Math.max(1, Math.round(m.error * 100)) + ' cm' : metres(m.error)) + ' after' : '';
      return '<li><span class="date">' + esc(upper(dayName(m.at))) + '</span><p>' + esc(upper(m.why)) + '</p>' +
        (off ? '<span class="count">' + off + '</span>' : '') + '</li>';
    }).join('');
    more.hidden = !walks.length;
    more.setAttribute('aria-expanded', String(placeAll));
    more.innerHTML = (placeAll ? 'Hide earlier' : 'Earlier (' + walks.length + ')') + CHEVRON;
  }

  // The calibration walk takes over the sheet: no tabs, the plan with a dot to stand on, and its buttons. The server keeps
  // the walk, so the sheet opened again while one is on comes straight back to it.
  function openWalk(start, test) {
    var panel = sensorPanel();
    if (!panel || !flat || sheet.walking) { return; }
    var mine = sheet, body = panel.querySelector('.panel-body');
    markSpot(false);
    if (mine.dispose) { mine.dispose(); mine.dispose = null; }
    mine.walking = true;
    mine.tab = 0;
    mine.at = null;
    mine.turn = (mine.turn || 0) + 1;
    panel.removeAttribute('data-room');
    panel.querySelector('.sv-host').innerHTML = '';
    panel.querySelector('h2').textContent = test ? 'Test walk' : 'Calibration';
    setHtml(panel.querySelector('.head .sub'), '');
    // While it is there the style puts everything else of the sheet away (.walk-view).
    body.insertAdjacentHTML('beforeend', '<div class="walk-view from-right"></div>');
    var root = body.querySelector('.walk-view');
    var back = function () {
      root.remove();
      mine.walking = false;
      mine.dispose = null;
      if (sheet !== mine) { return; }
      setHtml(panel.querySelector('.head .sub'), ' ');
      showSensorTab(0, true);
      loadPlacement();
      loadTestWalk();
      // Back where the walk was started from, with when it was walked.
      if (test && mine.el && mine.el.shell) { mine.el.shell.show('setup'); }
    };
    import((test ? '/testwalk.js?v=' : '/walk.js?v=') + version()).then(function (m) {
      if (sheet !== mine || !mine.walking) { return; }
      var w = test ? m.testWalk({ root: root, sub: panel.querySelector('.head .sub'), flat: flat, done: back, post: post }) : m.walk({
        root: root, sub: panel.querySelector('.head .sub'), flat: flat, start: start, done: back, changed: loadPlacement,
        sensors: function () { return sensorList.map(function (s) { return { number: s.number, room: s.room, name: sensorName(s) }; }); },
        places: sensorPlaces,
        post: function (path) { return post(path, {}); }
      });
      mine.dispose = w.close;
    }).catch(function () {
      back();
      problem('The walk couldn’t load. Try again in a moment.');
    });
  }

  // Where every sensor hangs, by number.
  function sensorPlaces() {
    var out = {}, others = placement && placement.others || {};
    Object.keys(others).forEach(function (n) { out[n] = others[n]; });
    var followed = sensorList.filter(function (s) { return s.followed; })[0];
    if (followed && placement && placement.placement) { out[followed.number] = placement.placement; }
    return out;
  }

  // The test walk's card: when one was last walked, and how far it got if it was left half way.
  var lastTestWalk = null;
  function loadTestWalk() {
    if (guest()) { return; }
    fetch('/api/test-walk', { credentials: 'same-origin', cache: 'no-store' })
      .then(function (r) { return r.ok ? r.json() : null; })
      .then(function (v) { if (v) { lastTestWalk = v; paintTestWalk(); } })
      .catch(function () { /* the card keeps what it showed */ });
    paintTestWalk();
  }
  function paintTestWalk() {
    var panel = sensorPanel(), row = panel && panel.querySelector('.twalk .row'), v = lastTestWalk;
    if (!row) { return; }
    var last = v && v.last, whole = last && last.taps >= last.of;
    setHtml(row, !v ? state('One moment\u2026') : !last ? state('Not walked yet') + '<span class="count">' + CLOCK + '9 minutes</span>'
      : state(whole ? 'Walked' : 'Stopped early') + '<span class="count">' + CLOCK + esc(upper(dayName(last.walk))) + '</span>' +
        (whole ? '' : '<span class="count">' + last.taps + ' of ' + last.of + ' steps</span>'));
  }

  // A walk left half way is still on: the sheet goes back to it.
  function resumeWalk() {
    var mine = sheet;
    // The test walk's progress is the phone's own.
    var kept = null;
    try { kept = JSON.parse(localStorage.getItem('home-control-test-walk') || 'null'); } catch (e) { /* none */ }
    if (kept && kept.walk && !kept.over && Date.now() - (kept.since || kept.walk) < 15 * 60000) { openWalk(false, true); return; }
    fetch('/api/sensors/walk', { credentials: 'same-origin', cache: 'no-store' })
      .then(function (r) { return r.ok ? r.json() : null; })
      .then(function (v) { if (v && sheet === mine && (v.stage === 'GOING' || v.stage === 'HOLDING')) { openWalk(false); } })
      .catch(function () { /* the button is there */ });
  }

  // A date on its own: "today", "yesterday" or "29 Oct".
  function dayName(ms) {
    var d = new Date(ms), now = new Date(), yd = new Date(now); yd.setDate(now.getDate() - 1);
    if (d.toDateString() === now.toDateString()) { return 'today'; }
    if (d.toDateString() === yd.toDateString()) { return 'yesterday'; }
    return d.toLocaleDateString([], { day: 'numeric', month: 'short' });
  }

  // ── The lights rule: a room on Auto goes by its sensor ──

  function takeReflex(next) {
    reflex = next;
    settleSwitches();
    render();
  }

  // The rooms the server can put on Auto, in the home's order: only a room with lights of its own.
  function autoRooms() {
    if (!reflex || !house) { return []; }
    return house.rooms.map(function (r) { return r.name; }).filter(function (n) { return reflex.auto ? n in reflex.auto : !!AUTO_KEYS[n]; });
  }

  // What the server last said of one switch: a room's name for its Auto, 'ahead ' and its name for its Light ahead.
  var AHEAD = 'ahead ';
  function serverSays(key) {
    if (!reflex) { return false; }
    return !!(key.indexOf(AHEAD) === 0 ? (reflex.ahead || {})[key.slice(AHEAD.length)] : reflex.auto && key in reflex.auto ? reflex.auto[key] : reflex[AUTO_KEYS[key]]);
  }
  function switchNow(key) { return switchAsked[key] ? switchAsked[key].on : serverSays(key); }
  function following(room) { return switchNow(room); }

  // A tap shows at once. Tapped again while the first is still on its way, the last wish is sent as soon as that one is
  // answered, so no tap is lost and the server ends on what the switch shows. Each switch has its own.
  function askSwitch(key, body) {
    if (!reflex) { return; }
    var a = switchAsked[key] || (switchAsked[key] = {});
    a.on = !(a.sent ? a.on : serverSays(key));
    a.sent = true;
    if (!a.busy) { sendSwitch(key, a, body); }
    render();
  }
  function sendSwitch(key, a, body) {
    var on = a.on;
    a.busy = true;
    a.until = Infinity;
    post('/api/reflex', body(on)).then(function () {
      a.busy = false;
      if (a.on !== on) { sendSwitch(key, a, body); return; }
      // The stream says it back; if it never does, the switch returns to what the server last said.
      a.until = Date.now() + CONFIRM_MS;
      settleSwitches();
      render();
      setTimeout(function () { settleSwitches(); render(); }, CONFIRM_MS + 50);
    }, function (e) {
      delete switchAsked[key];
      problem(e.message);
      render();
    });
  }
  function settleSwitches() {
    Object.keys(switchAsked).forEach(function (key) {
      var a = switchAsked[key];
      if (!a.busy && (serverSays(key) === a.on || a.until <= Date.now())) { delete switchAsked[key]; }
    });
  }
  function switchAuto(room) { askSwitch(room, function (on) { return { room: room, follow: on }; }); }
  function switchAhead(room) { askSwitch(AHEAD + room, function (on) { return { room: room, ahead: on }; }); }

  // Who is in a room, as the lights go by it: worked out by the server from every sensor at once, so no sensor is
  // named here. `up` is false while nothing that watches the room answers: only that is shown as a problem. A room
  // nothing can vouch for at the moment says so calmly.
  function autoHere(room) {
    var mine = (reflex.rooms || {})[room] || {};
    var up = mine.sensorOnline != null ? mine.sensorOnline : reflex.sensorOnline !== false;
    var is = !up ? 'UNKNOWN' : mine.is || (mine.present ? 'SOMEONE' : 'NOBODY');
    var n = mine.people || 0;
    return { up: up, some: is === 'SOMEONE', says: is === 'UNKNOWN' ? 'Can\'t tell' : is === 'SOMEONE' ? (n > 1 ? n + ' people' : 'Someone') : 'Nobody' };
  }

  // Why the lights stay on with nobody seen.
  function keptWhy(room) {
    var kept = ((reflex.rooms || {})[room] || {}).keptOn;
    return kept === 'still' ? 'Someone still' : kept === 'full' ? 'Too many to tell' : '';
  }

  // One line of a card: its name, a few words under it, and what stands at its end.
  function rowHtml(name, under, end, cls, icon) {
    return '<div class="lrow' + (cls ? ' ' + cls : '') + '">' + (icon ? '<i class="lic">' + icon + '</i>' : '') +
      '<span class="names"><span class="bname">' + esc(name) + '</span>' + (under == null ? '' : '<small>' + esc(under) + '</small>') + '</span>' + end + '</div>';
  }
  function switchHtml(attr, spoken) {
    return '<button class="sw" type="button" role="switch" ' + attr + ' aria-label="' + esc(spoken) + '"></button>';
  }
  // How long a room stays lit after the last person leaves, one time for every room; and, on a room's own page, whether
  // it lights as someone walks up to it.
  function waitHtml(room) {
    return rowHtml('Off after', 'All rooms', setterHtml('off', CLOCK, 'How long the lights stay on after the last person leaves'), guest() ? 'locked' : '') +
      (room && !guest() ? rowHtml('Light ahead', 'As you walk up to it', switchHtml('data-ahead="' + esc(room) + '"', 'Light the ' + room.toLowerCase() + ' as you walk up to it'), 'ahead') : '');
  }

  // The Auto page: one room's own switch and what it goes by; or, for the whole home, a line for every room.
  function autoHtml(t) {
    if (t.kind === 'room') {
      return '<section class="part auto one">' + rowHtml('Auto lights', null, switchHtml('data-auto="' + esc(t.name) + '"', 'Auto lights in the ' + t.name.toLowerCase())) +
        '<div class="while-on">' + (guest() ? '' : rowHtml('Here now', null, '<span class="tag state"></span>', 'sense', PERSON) + rowHtml('Kept on', null, '<span class="tag"></span>', 'kept')) + waitHtml(t.name) + '</div></section>';
    }
    return '<div class="auto every"><section class="part"><h3>Auto lights</h3><div class="rooms"></div></section><section class="part while-on">' + waitHtml() + '</section>' +
      (guest() ? '' : '<section class="part aheads"><h3>Light ahead</h3><div class="arooms"></div></section>') + '</div>' + leftOnHtml() + backupHtml();
  }

  function paintSwitch(sw, on) {
    if (!sw) { return; }
    sw.classList.toggle('on', on);
    sw.setAttribute('aria-checked', String(on));
  }

  function paintAuto(el, t) {
    var box = el.querySelector('.auto');
    if (!box) { return; }
    var rooms = autoRooms(), one = t.kind === 'room';
    // Only where a sensor is known; a guest is never told of the sensor itself, only which rooms go by it.
    var has = !!reflex && (guest() || !!sensor) && (one ? rooms.indexOf(t.name) >= 0 : rooms.length > 0);
    if (one) { el.shell.offer('auto', has); }
    box.hidden = !has;
    if (!has) { return; }
    var on = one ? following(t.name) : rooms.some(following);
    if (one) {
      paintSwitch(box.querySelector('[data-auto]'), on);
      if (!guest()) {
        var s = autoHere(t.name), sense = box.querySelector('.sense'), kept = keptWhy(t.name);
        var chip = sense.querySelector('.tag'), cls = 'tag ' + (s.up ? 'state' + (s.some ? ' on' : '') : 'warn');
        if (chip.className !== cls) { chip.className = cls; }
        setHtml(chip, s.says);
        box.querySelector('.kept').hidden = !kept;
        setHtml(box.querySelector('.kept .tag'), kept);
      }
    } else {
      var list = box.querySelector('.rooms'), key = rooms.join('|');
      if (list.key !== key) {
        list.key = key;
        list.innerHTML = rooms.map(function (n) { return rowHtml(n, '', switchHtml('data-auto="' + esc(n) + '"', 'Auto lights in the ' + n.toLowerCase()), 'aroom', ROOM_ICONS[areaOf(n)] || SUN); }).join('');
        list.querySelectorAll('.aroom').forEach(function (l, i) { l.setAttribute('data-room', areaOf(rooms[i]) || ''); });
      }
      list.querySelectorAll('.aroom').forEach(function (l, i) {
        var n = rooms[i], is = following(n), s = guest() ? null : autoHere(n);
        paintSwitch(l.querySelector('.sw'), is);
        var small = l.querySelector('small');
        small.classList.toggle('bad', !!s && !s.up);
        setHtml(small, !s ? '' : !s.up ? 'Can\'t tell' : is && keptWhy(n) ? 'Kept on: ' + keptWhy(n).toLowerCase() : s.says);
      });
      paintAheads(box.querySelector('.aheads'), rooms);
    }
    box.querySelector('.while-on').hidden = !on;
    var set = box.querySelector('[data-set="off"]');
    if (!guest()) { paintSetter(set, OFF_CHOICES, reflex.offAfter, secondsShort, function (v) { return 'Off ' + secondsLong(v) + ' after you leave'; }); }
    var ahead = box.querySelector('.ahead');
    if (ahead) {
      // Only once the server can do it for this room alone.
      ahead.hidden = typeof (reflex.ahead || {})[t.name] !== 'boolean';
      paintSwitch(ahead.querySelector('[data-ahead]'), switchNow(AHEAD + t.name));
    }
  }

  // The whole home's Light ahead: a line for every room whose lights are on Auto, as nothing lights ahead without it.
  function paintAheads(card, rooms) {
    if (!card) { return; }
    var list = card.querySelector('.arooms'), key = rooms.join('|'), any = false;
    if (list.key !== key) {
      list.key = key;
      list.innerHTML = rooms.map(function (n) { return rowHtml(n, null, switchHtml('data-ahead="' + esc(n) + '"', 'Light the ' + n.toLowerCase() + ' as you walk up to it'), 'aroom', ROOM_ICONS[areaOf(n)] || SUN); }).join('');
      list.querySelectorAll('.aroom').forEach(function (l, i) { l.setAttribute('data-room', areaOf(rooms[i]) || ''); });
    }
    list.querySelectorAll('.aroom').forEach(function (l, i) {
      var n = rooms[i], can = following(n) && typeof (reflex.ahead || {})[n] === 'boolean';
      any = any || can;
      l.hidden = !can;
      paintSwitch(l.querySelector('.sw'), switchNow(AHEAD + n));
    });
    card.hidden = !any;
  }

  // The phone is told when a light or the speaker has been on this long with nobody seen.
  function leftOnHtml() {
    return '<section class="part lefton' + (guest() ? ' locked' : '') + '"><h3>Reminder</h3>' +
      rowHtml('Left on', 'With nobody home', setterHtml('lefton', BELL, 'How long something is on with nobody seen before the phone is told')) + '</section>';
  }

  // ── The Pi's own Wi-Fi, for when the internet is gone ──
  // It comes on by itself then, with a small lights page behind it (pi/backup-lights). Here: its name, its password
  // when asked for, and switching it on for ten minutes so a phone joins once and remembers it.
  var WIFI = '<svg viewBox="0 0 16 16" aria-hidden="true"><path d="M1.6 6.2a9.6 9.6 0 0 1 12.8 0M3.8 8.7a6.4 6.4 0 0 1 8.4 0M6 11.1a3.2 3.2 0 0 1 4 0M8 13.4h.01"/></svg>';

  var COPY = '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="8.5" y="8.5" width="12" height="12" rx="3"/><path d="M15.5 8.5V6.5a3 3 0 0 0-3-3h-6a3 3 0 0 0-3 3v6a3 3 0 0 0 3 3h2"/></svg>';

  function backupHtml() {
    return '<div class="backup part' + (guest() ? ' locked' : '') + '"' + (guest() ? '' : ' hidden') + '><h3>Backup Wi-Fi</h3>' +
      '<div class="bw"><i class="bwi">' + WIFI + '</i><span class="bname">' + (guest() ? 'Wi-Fi' : '') + '</span><span class="bws" role="status" hidden></span></div>' +
      '<div class="bwb"><button class="btn" type="button" data-pass>Password</button><button class="btn" type="button" data-try>Try it</button></div>' +
      '<button class="btn bwp" type="button" data-copy hidden><span></span>' + COPY + '</button></div>';
  }

  function wireBackup(box) {
    var pass = box.querySelector('[data-pass]'), attempt = box.querySelector('[data-try]'), copy = box.querySelector('[data-copy]'), word = copy.querySelector('span');
    var now = null, wanted = null, timer = null;
    function open() { return sheet && box.isConnected; }

    function look() {
      clearTimeout(timer);
      if (!open()) { return; }
      fetch('/api/backup-wifi', { credentials: 'same-origin', redirect: 'manual', cache: 'no-store' })
        .then(function (r) { return r.status === 200 ? r.json() : null; }, function () { return now; })
        .then(function (v) {
          now = v;
          paint();
          // Closely while something is happening, else now and then.
          if (open()) { timer = setTimeout(look, wanted || now && now.state.on ? 2000 : 15000); }
        });
    }

    function paint() {
      box.hidden = !now;
      if (!now) { return; }
      var s = now.state;
      // A tap shows at once; the Pi takes some seconds, and is believed again after 20.
      if (wanted && (s.on === wanted.on || Date.now() - wanted.at > 20000)) { wanted = null; }
      var left = s.until ? Math.max(1, Math.round((s.until * 1000 - Date.now()) / 60000)) : 0;
      var say = wanted ? (wanted.on ? 'Switching on\u2026' : 'Switching off\u2026') : s.on ? (s.why === 'try' ? 'On for ' + left + ' min' : 'On') : s.joined ? '' : 'Not tried yet';
      var chip = box.querySelector('.bws');
      chip.textContent = say;
      chip.hidden = !say;
      chip.classList.toggle('on', !!(s.on && !wanted));
      box.querySelector('.bname').textContent = now.name;
      attempt.textContent = s.on ? 'Stop' : 'Try it';
      attempt.disabled = !!wanted || (s.on && s.why !== 'try');
    }

    attempt.addEventListener('click', function () {
      var on = !now.state.on;
      wanted = { on: on, at: Date.now() };
      paint();
      post('/api/backup-wifi/try', { on: on }).then(look, function (e) { wanted = null; problem(e.message); paint(); });
    });
    pass.addEventListener('click', function () {
      if (!copy.hidden) { copy.hidden = true; word.textContent = ''; pass.textContent = 'Password'; return; }
      fetch('/api/backup-wifi/password', { credentials: 'same-origin', redirect: 'manual', cache: 'no-store' })
        .then(function (r) { if (!r.ok) { throw unreachable(); } return r.json(); }, function () { throw unreachable(); })
        .then(function (a) {
          word.textContent = a.password;
          copy.setAttribute('aria-label', 'Copy the password');
          copy.hidden = false;
          pass.textContent = 'Hide';
        }).catch(function (e) { problem(e.message); });
    });
    // The password is its own copy button; the word "Copied" stands in its place for a moment.
    copy.addEventListener('click', function () {
      var text = word.textContent;
      if (text === 'Copied' || !navigator.clipboard) { return; }
      navigator.clipboard.writeText(text).then(function () {
        word.textContent = 'Copied';
        setTimeout(function () { if (!copy.hidden) { word.textContent = text; } }, 1500);
      }).catch(function () {});
    });
    look();
  }

  // ── What changed the lights, and why ──
  // The question automated lights raise ("what switched it on?"): the server keeps every change with what made it,
  // and a room's sheet shows its last day, newest first. Read only; owner only, as the history needs view.

  var LOG_ICONS = { sensor: PERSON, page: PHONE, daylight: SUN, outside: SWITCH, light: PLUG };

  function loadLog() {
    if (document.hidden || !wholeHouse()) { return; }
    fetch('/api/lights/history', { credentials: 'same-origin' })
      .then(function (r) { return r.ok ? r.json() : null; })
      .catch(function () { return null; })
      .then(function (list) {
        if (Array.isArray(list)) { lightLog = list; paintLog(); paintFeed(); return; }
        // Not reached this time: an open sheet says so rather than looking forever; the next change asks again.
        var wait = sheet && sheet.el.querySelector('.why-now.wait small');
        if (wait) { wait.textContent = 'Couldn’t be fetched just now'; }
      });
  }

  // A change is written down a moment after the bulbs report it, so an open history asks again shortly after.
  function logLater() {
    if (!(sheet && sheet.el.querySelector('.log')) && !feedShown()) { return; }
    clearTimeout(logSoon);
    logSoon = setTimeout(loadLog, 2500);
  }

  // The changes that touched these lights: aimed at the room or the whole home, or reported by one of its bulbs.
  function logFor(t) {
    var mine = {};
    t.members.forEach(function (n) { mine[n] = true; });
    return (lightLog || []).filter(function (e) {
      if (t.kind === 'all' || e.kind === 'all' || e.target === t.name || (e.target && mine[e.target])) { return true; }
      return (e.lights || []).some(function (n) { return mine[n]; });
    });
  }

  // What the lights became: "Off", "On, 10%", "Relax, 57%".
  function logResult(e, brief) {
    var b = e.brightness != null && !(brief && (e.scene || e.on === true)) ? pct(e.brightness) : '';
    var named = e.scene && scene(e.scene) ? scene(e.scene).name : '';
    // A bulb the hub stops hearing has almost always been cut at the wall switch, as the cards say too; a lone lit one
    // may only have lost the hub's signal.
    if (lostLog(e)) { return e.detail === 'answering again' ? 'Back in reach' : 'Out of reach'; }
    if (e.source === 'light') { return e.detail === 'answering again' ? 'Switched on' : 'Switched off'; }
    if (e.on === false) { return 'Off'; }
    if (named) { return named + (b ? ', ' + b : ''); }
    if (e.on === true) { return 'On' + (b ? ', ' + b : ''); }
    if (b) { return 'Brightness ' + b; }
    if (e.warmth != null) { return whiteName(e.warmth); }
    if (e.colour) { return 'Colour'; }
    return 'Changed';
  }

  // Why, in words: the rule's own reason, or who and where from.
  function logCause(e, t) {
    var bulbs = (e.lights || []).filter(function (n) { return t.kind === 'all' || t.members.indexOf(n) >= 0; });
    // Bulbs are named only when some of a room's changed, not all: on the Whole home sheet the room is already said
    // beside the line, and "Light 1, Light 2, Light 3, Light 4, Light 5" only repeats it at length.
    var part = t.kind !== 'all' ? bulbs.length < t.members.length : house.rooms.some(function (r) {
      var mine = r.lights.filter(function (n) { return bulbs.indexOf(n) >= 0; }).length;
      return mine > 0 && mine < r.lights.length;
    }) || bulbs.some(function (n) { return !bulbRoom(n); });
    var named = bulbs.length && part ? bulbs.map(function (n) { return shortName(n, bulbRoom(n)); }).join(', ') : '';
    if (e.source === 'sensor') { return upper(e.detail) || 'The sensor'; }
    if (e.source === 'daylight') { return upper(e.detail) || 'The daylight plan'; }
    if (e.source === 'page') { return 'From ' + (e.user ? e.user + '’s ' : 'the ') + (e.detail || 'page'); }
    if (e.source === 'outside') { return 'A switch or remote at home' + (named ? ': ' + named : ''); }
    if (lostLog(e)) { return e.detail === 'answering again' ? 'The hub hears it again' : 'Lost the hub’s signal'; }
    if (e.source === 'light') { return 'At the wall' + (named ? ': ' + named : ''); }
    return upper(e.detail);
  }

  // Bulbs that went quiet, or came back, without being switched at the wall. A wall switch cuts a whole room, so some
  // bulbs of a room going quiet while the rest still answer only lost the hub's signal
  // (one slow bulb must not read "Switched off, at the wall" while its room stays lit). A bulb alone in its room going quiet
  // while lit can't be told from one that lost the signal either, as the cards judge it.
  function lostLog(e) {
    if (e.source !== 'light' || !(e.lights || []).length) { return false; }
    var part = house.rooms.some(function (r) {
      var mine = r.lights.filter(function (n) { return e.lights.indexOf(n) >= 0; }).length;
      return mine > 0 && mine < r.lights.length;
    });
    if (part) { return true; }
    if (e.detail !== 'answering again' && e.on !== true) { return false; }
    return e.lights.every(function (n) {
      var r = house.rooms.filter(function (r) { return r.lights.indexOf(n) >= 0; })[0];
      return !r || r.lights.length === 1;
    });
  }

  // Which room a change was for, said only on the Whole home sheet.
  function logWho(e, t) {
    if (t.kind !== 'all') { return ''; }
    var room = logRoom(e);
    return room ? '<span class="who">' + esc(room) + '</span>' : '';
  }
  function logRoom(e) { return e.kind === 'all' ? 'Every room' : e.target ? (bulbRoom(e.target) || e.target) : lightsRooms(e); }

  function bulbRoom(n) {
    var r = house.rooms.filter(function (r) { return r.lights.indexOf(n) >= 0; })[0];
    return r ? r.name : null;
  }

  function lightsRooms(e) {
    return house.rooms.filter(function (r) { return (e.lights || []).some(function (n) { return r.lights.indexOf(n) >= 0; }); })
      .map(function (r) { return r.name; }).join(', ');
  }

  // Bulbs report one by one: the same thing happening to several bulbs of a room within a minute or so is one line.
  function mergeLog(list) {
    var out = [];
    list.forEach(function (e) {
      var p = out[out.length - 1];
      if (p && e.lights && p.lights && p.source === e.source && p.detail === e.detail && p.on === e.on &&
          p.brightness === e.brightness && p.at - e.at < 90000 && lightsRooms(p) === lightsRooms(e)) {
        p.lights = p.lights.concat(e.lights.filter(function (n) { return p.lights.indexOf(n) < 0; }));
        return;
      }
      out.push(e.lights ? Object.assign({}, e, { lights: e.lights.slice() }) : e);
    });
    out.forEach(function (e) { if (e.lights) { e.lights.sort(); } });
    return out;
  }

  function logIcon(e) { return '<i class="ic ' + esc(e.source) + '">' + (LOG_ICONS[e.source] || CLOCK) + '</i>'; }

  // A list of changes, newest first, a heading for each earlier day. The reason is said once for a run of changes that
  // share it, not on every line.
  function logList(list, t) {
    var last = new Date().toDateString(), said = null, html = '';
    list.forEach(function (e) {
      var day = new Date(e.at).toDateString(), why = logCause(e, t);
      if (day !== last) { html += '<li class="day">' + esc(upper(dayName(e.at))) + '</li>'; last = day; said = null; }
      html += logRow(e, t, why === said ? '' : why);
      said = why;
    });
    return html || '<li class="none">Nothing changed in the last day</li>';
  }

  function logRow(e, t, why) {
    return '<li class="ev' + (e.on === false || (e.source === 'light' && e.detail !== 'answering again' && !lostLog(e)) ? ' off' : '') + '">' +
      '<span class="t">' + esc(clock(e.at)) + '</span>' + logIcon(e) +
      '<div class="what"><p class="res">' + logWho(e, t) + '<b>' + esc(logResult(e)) + '</b></p>' +
      (why ? '<p class="why">' + esc(why) + '</p>' : '') + '</div></li>';
  }

  function paintLog() {
    var box = sheet && sheet.el.querySelector('.log');
    if (!box || !lightLog) { return; }
    var t = sheet.target, list = mergeLog(logFor(t)), ol = box.querySelector('ol');
    setHtml(ol, logList(list, t));
    // A phone set to a 12-hour clock writes "03:25 AM": the time column widens for it rather than wrapping.
    ol.classList.toggle('h12', /[a-z]/i.test(clock(Date.now())));
    // The newest change, under the brightness bar: the answer to "why is it like this?" at a glance.
    var now = sheet.el.querySelector('.why-now');
    if (!now) { return; }
    var e = list[0];
    now.classList.remove('wait');
    setHtml(now.querySelector('.what'), e ? '<b>' + esc(logResult(e, true)) + '</b><span class="t">' + esc(clock(e.at)) + '</span><small>' +
      (t.kind === 'all' ? esc(logRoom(e)) + '<span class="cause">, ' + esc(lower(logCause(e, t))) + '</span>' : esc(logCause(e, t))) + '</small>' : '<small>Nothing changed in the last day</small>');
    now.setAttribute('aria-label', e ? 'Last change: ' + logResult(e) + ' at ' + clock(e.at) + ', ' + logCause(e, t) + '. History' : 'Nothing changed in the last day');
  }

  // The history card folds to one line with the newest change, and stands folded on every open: it takes a third of the
  // screen, and is looked at now and then. The whole line opens it, the heading folds it again.
  var feedOpen = false;
  function foldFeed() {
    feedEl.innerHTML = '<h3><button class="feed-head" type="button"><span class="feed-name">History</span><span class="last"></span></button></h3>' +
      '<div class="log" id="feed-log"><ol></ol></div>';
    var head = feedEl.querySelector('.feed-head');
    head.setAttribute('aria-controls', 'feed-log');
    head.disabled = guest();
    head.addEventListener('click', function () { feedOpen = !feedOpen; glide(showFold, feedOpen); });
    showFold(feedOpen);
  }
  function showFold(open) {
    feedEl.classList.toggle('shut', !open);
    feedEl.querySelector('.feed-head').setAttribute('aria-expanded', String(open));
  }
  // The cards beside the plan move to their new places and sizes rather than jump there: a plain plate behind each goes from
  // the old place to the new, while what was on the card fades out and what comes fades in, never outside its plate. Drawn
  // here, step by step, on purpose: what the browser moves by itself (a view transition, a transition of opacity or
  // transform) it first lifts out of the page, and the tablet shows the page empty for a frame while it does.
  var GLIDE = 280, GLIDE_OUT = 90, gliding = null;
  function glide(show, open) {
    if (gliding) { gliding(); }
    if (matchMedia('(prefers-reduced-motion: reduce)').matches) { show(open); return; }
    var pager = feedEl.parentNode, cards = [].slice.call(pager.querySelectorAll('.devs > .card, .trio')).concat(feedEl);
    var places = function () {
      var b = pager.getBoundingClientRect(), z = b.width / pager.offsetWidth || 1;
      return cards.map(function (el) {
        var r = el.getBoundingClientRect();
        return { x: (r.left - b.left) / z, y: (r.top - b.top) / z, w: r.width / z, h: r.height / z };
      });
    };
    var from = places();
    show(open);
    var to = places();
    show(!open);
    var plates = cards.map(function (el) {
      var i = document.createElement('i'), look = getComputedStyle(el);
      i.className = 'plate';
      i.style.background = look.background;
      i.style.boxShadow = look.boxShadow;
      i.style.borderRadius = look.borderRadius;
      return i;
    });
    var radius = plates[0].style.borderRadius, start = 0, swapped = false, frame = 0;
    pager.classList.add('folding');
    plates.forEach(function (i) { pager.insertBefore(i, pager.firstChild); });
    var step = function (t) {
      start = start || t;
      var gone = t - start, left = 1 - Math.min(1, gone / GLIDE), at = 1 - left * left * left;
      if (gone >= GLIDE) { gliding(); return; }
      if (!swapped && gone >= GLIDE_OUT) { swapped = true; show(open); }
      var seen = swapped ? (gone - GLIDE_OUT) / (GLIDE - GLIDE_OUT) : 1 - gone / GLIDE_OUT;
      cards.forEach(function (el, n) {
        var a = from[n], b = to[n], c = swapped ? b : a, i = plates[n].style;
        var x = a.x + (b.x - a.x) * at, y = a.y + (b.y - a.y) * at, w = a.w + (b.w - a.w) * at, h = a.h + (b.h - a.h) * at;
        i.left = x + 'px'; i.top = y + 'px'; i.width = w + 'px'; i.height = h + 'px';
        // The drawings keep to the middle of their plate, words to its top left corner.
        var middle = n < cards.length - 2, dx = x - c.x + (middle ? (w - c.w) / 2 : 0), dy = y - c.y + (middle ? (h - c.h) / 2 : 0);
        var cut = [y - c.y - dy, c.x + dx + c.w - x - w, c.y + dy + c.h - y - h, x - c.x - dx].map(function (v) { return Math.max(0, v) + 'px'; });
        el.style.transform = 'translate(' + dx + 'px,' + dy + 'px)';
        el.style.clipPath = 'inset(' + cut.join(' ') + ' round ' + radius + ')';
        el.style.opacity = seen;
      });
      frame = requestAnimationFrame(step);
    };
    // Also what a tap in the middle of it does: the end state at once, and from there the next.
    gliding = function () {
      gliding = null;
      cancelAnimationFrame(frame);
      show(open);
      plates.forEach(function (i) { i.remove(); });
      // Each gets its own fill back at once, not over its usual fade.
      cards.forEach(function (el) { el.style.transform = el.style.clipPath = el.style.opacity = ''; el.style.transition = 'none'; });
      pager.classList.remove('folding');
      void pager.offsetWidth;
      cards.forEach(function (el) { el.style.transition = ''; });
    };
    frame = requestAnimationFrame(step);
  }

  // The whole home's day on a big screen: every change, newest first, under the rooms.
  function paintFeed() {
    if (!feedEl || !lightLog || !house) { return; }
    var t = home(), list = mergeLog(logFor(t)), e = list[0];
    setHtml(feedEl.querySelector('.last'), e ? '<span class="who">' + esc(logRoom(e)) + '</span><b>' + esc(logResult(e, true)) + '</b><span class="t">' + esc(clock(e.at)) + '</span>' : '');
    var ol = feedEl.querySelector('ol');
    setHtml(ol, logList(list, t));
    ol.classList.toggle('h12', /[a-z]/i.test(clock(Date.now())));
  }

  // The newest change in one line; a tap shows the history. In place from the start (faint until the history arrives), so
  // nothing below it moves when it fills in.
  function whyNowHtml() {
    return '<button class="why-now ' + (guest() ? 'locked' : 'wait') + '" type="button" aria-label="The last change"><span class="what">' +
      (guest() ? '<b>Last change</b>' : '<small>Looking up the last change…</small>') + '</span>' + CHEVRON + '</button>';
  }

  // The Speaker tile: the whole tile is its switch.
  function speakerCardHtml() {
    return '<button class="gauge spk" type="button" aria-label="Speaker on or off">' +
      '<span class="gname">' + SPEAKER + 'Speaker<i class="dot">' + POWER + '</i></span><span class="gval"><b>\u2013</b></span>' +
      '<span class="sub"></span></button>';
  }

  function switchSpeaker() {
    if (!speaker || !speaker.available || speakerSwitch) { return; }
    var on = !speaker.on;
    speakerSwitch = { on: on, until: Date.now() + SWITCH_MS };
    post('/api/speaker', { power: on ? 'on' : 'off' }).catch(function (e) {
      speakerSwitch = null;
      problem(e.message);
      paintSpeaker();
    });
    paintSpeaker();
    setTimeout(function () { if (speakerSwitch && speakerSwitch.until <= Date.now()) { speakerSwitch = null; paintSpeaker(); } }, SWITCH_MS + 50);
  }

  // The speaker as it looks from the front: a blue, round-cornered
  // cylinder 2.6 times as tall as it is wide, shaded darker at its sides, covered in fabric mesh, a thin rubber rim at
  // each end, and the aqua + (from a tenth to a third of the way down, its arm a fifth down and three fifths wide) with the
  // \u2212 standing upright below it to 60%. Seen from the front there is no top ellipse: drawn with one, and slimmer, it reads as a battery.
  // Sound either side in that aqua while it plays. Each drawing has its own ids for its shading and mesh.
  var boomArts = 0;
  function speakerArt() {
    var n = ++boomArts, g = 'boom-g' + n, m = 'boom-m' + n, c = 'boom-c' + n;
    return '<svg class="sart" viewBox="0 0 190 330" aria-hidden="true"><defs>' +
      '<linearGradient id="' + g + '" x1="0" x2="1" y1="0" y2="0"><stop offset="0" class="s-g-edge"/>' +
      '<stop offset=".3" class="s-g-lit"/><stop offset=".7" class="s-g-mid"/><stop offset="1" class="s-g-edge"/></linearGradient>' +
      '<pattern id="' + m + '" width="5" height="5" patternUnits="userSpaceOnUse"><circle class="s-mesh" cx="2.5" cy="2.5" r=".8"/></pattern>' +
      '<clipPath id="' + c + '"><rect x="45" y="35" width="100" height="261" rx="9"/></clipPath></defs>' +
      '<rect class="s-body" x="45" y="35" width="100" height="261" rx="9" fill="url(#' + g + ')"/>' +
      '<rect x="45" y="35" width="100" height="261" fill="url(#' + m + ')" clip-path="url(#' + c + ')"/>' +
      '<path class="s-rim" clip-path="url(#' + c + ')" d="M45 46h100M45 285h100"/>' +
      '<rect x="45" y="35" width="100" height="261" rx="9"/>' +
      '<path class="s-keys" d="M95 61v63M65 90h60M95 134v58"/>' +
      '<path class="s-wave" d="M34 143a28 28 0 0 0 0 44M156 143a28 28 0 0 1 0 44M22 130a46 46 0 0 0 0 70M168 130a46 46 0 0 1 0 70"/></svg>';
  }

  // The phone's speaker card: its charge top right, the drawing, then its name and how it is. The whole card is the switch.
  function speakerDevHtml() {
    return '<button class="spk" type="button" aria-label="Speaker on or off">' +
      '<span class="dtop"></span><span class="sdraw"><span class="sfig">' + speakerArt() + '</span></span>' +
      '<span class="minfo"><span class="mname"></span><span class="mnow"></span></span></button>';
  }

  function paintSpeaker() {
    if (!speakerCard || !speaker) { return; }
    var el = speakerCard;
    var reach = speaker.available;
    var on = reach && (speakerSwitch ? speakerSwitch.on : speaker.on);
    var word = !reach ? 'Away' : speakerSwitch ? (speakerSwitch.on ? 'Turning on' : 'Turning off') : speaker.on ? 'On' : 'Off';
    var sub = !reach ? tag('Can\u2019t reach it', true)
      : speaker.error ? tag(speaker.error, true)
      : speaker.on && !speakerSwitch && speaker.battery != null ? battery(speaker.battery) : '';
    if (el.classList.contains('dev')) {
      // Away is said once, calmly, by the greyed drawing and its chip; a fault it reports itself is a warning.
      el.querySelector('.mname').textContent = speaker.name || 'Speaker';
      setHtml(el.querySelector('.dtop'), reach && !speaker.error ? sub : '');
      setHtml(el.querySelector('.mnow'), state(word, on) + (reach && speaker.error ? tag(speaker.error, true) : ''));
      el.querySelector('.sfig').classList.toggle('is-off', !on);
    } else {
      el.querySelector('.gval b').textContent = word;
      setHtml(el.querySelector('.sub'), sub);
    }
    el.style.setProperty('--c', on ? SPEAKER_TINT : 'var(--soft)');
    el.style.setProperty('--glow', on ? '0.45' : '0');
    var theme = on ? pools(spread([SPEAKER_TINT]), 55) : 'none';
    if (el.themeKey !== theme) { el.themeKey = theme; el.style.setProperty('--theme', theme); }
    el.classList.toggle('lit', on);
    el.classList.toggle('away', !reach);
    el.classList.toggle('busy', !!speakerSwitch);
    var power = el.querySelector('.spk');
    power.classList.toggle('on', on);
    power.setAttribute('aria-pressed', String(on));
  }

  // The speaker's charge as a small battery that empties, red once it is low.
  function battery(pct) {
    var low = pct <= 15;
    return '<span class="tag batt' + (low ? ' low' : '') + '" title="Speaker battery ' + pct + '%">' +
      '<svg viewBox="0 0 22 12" aria-hidden="true"><rect class="case" x=".75" y=".75" width="18" height="10.5" rx="2.5"/>' +
      '<rect class="cap" x="20" y="4" width="1.6" height="4" rx=".8"/>' +
      '<rect class="charge" x="2.5" y="2.5" width="' + (14.5 * Math.max(0.08, Math.min(1, pct / 100))).toFixed(2) + '" height="7" rx="1.2"/></svg>' +
      pct + '%</span>';
  }

  // ── Drawing ──

  function targets() {
    var list = house.rooms.map(function (r) { return { kind: 'room', name: r.name, members: r.lights }; });
    var inRoom = {};
    house.rooms.forEach(function (r) { r.lights.forEach(function (n) { inRoom[n] = true; }); });
    house.lights.forEach(function (l) {
      if (!inRoom[l.name]) { list.push({ kind: 'light', name: l.name, members: [l.name] }); }
    });
    return list.filter(function (t) { return t.members.length; });
  }

  // A card's status is one line of text, then a small chip for each extra fact (the scene, the sensor,
  // a warning). Chips sit apart by spacing, so no separator character is ever needed between them.
  function tag(text, warn) { return '<span class="tag' + (warn ? ' warn' : '') + '">' + esc(text) + '</span>'; }
  // A card's state leads its line as a chip of its own, so every fact on the line is the same kind of thing:
  // a dot in the card's colour while something is on, an empty ring while it is off.
  // Writes a status line only when it says something new: every update from home used to rebuild each card's line
  // even when nothing in it had changed.
  function setHtml(el, html) {
    if (el.__html === html) { return; }
    el.__html = html;
    el.innerHTML = html;
  }

  function state(text, on) { return '<span class="tag state' + (on ? ' on' : '') + '">' + esc(text) + '</span>'; }
  // "Auto": the room's lights go by its sensor, so the chip shows a person.
  var AUTO = '<span class="tag" title="The lights go by the sensor">' +
    '<svg viewBox="0 0 12 12" aria-hidden="true"><circle cx="6" cy="3.2" r="2"/><path d="M2 11.2c0-2.6 1.8-4.3 4-4.3s4 1.7 4 4.3z"/></svg>Auto</span>';

  // Once an auto room is empty its lights count down to off: the chip says when, so the lights going out is never a
  // surprise, and walking back in (which stops the count) is the way to keep them on. The server says when, and only
  // when they really will.
  var TIMER = '<svg viewBox="0 0 12 12" aria-hidden="true"><circle cx="6" cy="6.6" r="4.4" fill="none" stroke="currentColor" stroke-width="1.4"/>' +
    '<path d="M6 4.2v2.6l1.6 1" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"/></svg>';
  var offTicker = 0;
  function offIn(room, named) {
    var mine = reflex && reflex.rooms && reflex.rooms[room];
    var at = mine && mine.offAt ? Date.parse(mine.offAt) : NaN;
    // The bedroom dims to off while someone lies in it: that count is in minutes.
    var dims = !!(mine && mine.dimsTill) && !at;
    var left = Math.ceil(((dims ? Date.parse(mine.dimsTill) : at) - Date.now()) / 1000);
    if (!(left > 0)) { return ''; }
    if (!offTicker) {
      // Ticks only while a count is showing; each tick repaints just the cards' status lines.
      offTicker = setInterval(function () {
        if (!document.querySelector('.tag.off-in')) { clearInterval(offTicker); offTicker = 0; return; }
        if (!document.hidden) { render(); }
      }, 1000);
    }
    var text = dims ? Math.ceil(left / 60) + ' min' : left >= 60 ? Math.floor(left / 60) + ':' + ('0' + left % 60).slice(-2) : left + ' s';
    return '<span class="tag off-in" role="timer" aria-label="Lights off in ' + esc(text) + '">' + TIMER + (named ? 'Auto, off in ' : 'Off in ') + esc(text) + '</span>';
  }

  // The words are drawn twice: in the page's own colour on the empty part, and in whatever reads on the light (--say) on
  // the lit part; app.css cuts each at the slider's own place.
  function sliderHtml(cls, label, icon, spoken) {
    var words = '<span>' + (cls === 'mini' ? '' : (icon || '') + esc(label)) + '</span><span class="val"></span></div>';
    return '<div class="slider ' + cls + '" role="slider" tabindex="0" aria-label="' + esc(spoken || label) + '">' +
      '<div class="fill"></div><div class="label" aria-hidden="true">' + words + (cls === 'warmth' ? '' : '<div class="label over" aria-hidden="true">' + words) + '</div>';
  }
  // Black or white, whichever reads better on this colour.
  function sayOn(hex) {
    var v = rgb(hex).map(function (x) { x /= 255; return x <= 0.04045 ? x / 12.92 : Math.pow((x + 0.055) / 1.055, 2.4); });
    return 0.2126 * v[0] + 0.7152 * v[1] + 0.0722 * v[2] > 0.179 ? '#050203' : '#fff';
  }

  // The favourites on every card, always the same ones in the same places.
  function quick() {
    return FAVOURITES.map(scene).filter(Boolean);
  }

  function stripHtml() {
    return '<div class="strip">' + quick().map(tileHtml).join('') +
        '<button class="tile all" type="button" data-open aria-label="All scenes"><span class="tile-art">' + GRID + '</span></button>' +
      '</div>';
  }

  // Every light in the house at once: its name and the scenes (All off floats at the bottom).
  // Only the list of cards has it (the page when the floor plan could not be fetched).
  function homeHtml(t) {
    return '<div class="head"><button class="names" type="button" data-open aria-label="' + esc(t.name) + ': every setting">' +
        '<h2>' + esc(t.name) + CHEVRON + '</h2><p class="sub"></p></button></div>' + stripHtml();
  }

  function cardHtml(t) {
    return '<div class="head"><button class="names" type="button" data-open aria-label="' + esc(t.name) + ': every setting">' +
        '<h2>' + esc(t.name) + CHEVRON + '</h2><p class="sub"></p></button>' +
      '<button class="power" type="button" aria-label="' + esc(t.name) + ' on or off">' + POWER + '</button></div>' +
      // The brightness bar sits in a slot that opens while the room is lit and closes when it is off.
      '<div class="bri-slot"><div class="bri-inner">' + sliderHtml('bri', 'Brightness', SUN, t.name + ' brightness') + '</div></div>' +
      stripHtml();
  }

  // The faint cards the page starts with, shown again whenever home is still being reached and there are no rooms yet.
  var ghosts = $('rooms').innerHTML;

  // One room's card, or the whole home's, made and wired but not yet put anywhere.
  function makeCard(t) {
    var el = document.createElement('section');
    el.className = t.kind === 'all' ? 'card home' : 'card';
    el.innerHTML = t.kind === 'all' ? homeHtml(t) : cardHtml(t);
    wire(el, t);
    el.querySelectorAll('[data-open]').forEach(function (b) {
      b.addEventListener('click', function () { openSheet(t); });
    });
    if (t.kind === 'all') { homeCard = el; }
    lock(el);
    return { el: el, target: t };
  }

  // The sensor's 3D view (three.js) is downloaded while the phone is idle, so opening it later needs no network. It
  // is only read and run when opened (after the sheet's slide): running three.js here cost every start a long
  // stall right after the opening, for a view opened now and then. The three.js address is sensor-view.js's.
  function warmSensorView() {
    if (window.__svWarm) { return; }
    window.__svWarm = true;
    (window.requestIdleCallback || function (f) { return setTimeout(f, 1500); })(function () {
      ['/sensor-view.js?v=' + version(), '/timeline.js?v=' + version(), '/walk.js?v=' + version(), '/testwalk.js?v=' + version(), '/vendor/three-0.170.0.module.min.js'].forEach(function (url) {
        fetch(url, { credentials: 'same-origin', priority: 'low' }).catch(function () { /* it loads when opened */ });
      });
    });
  }

  function build(list) {
    var host = $('rooms');
    host.innerHTML = '';
    homeCard = null;
    planEl = null;
    pagerEl = null;
    washCard = null;
    speakerCard = null;
    sensorCard = null;
    energyCard = null;
    laundryCards = {};
    feedEl = sideEl = roomsEl = null;
    // Cards appear as they are; only changes after that animate (the slot opening, the card resizing).
    host.classList.remove('settled');
    requestAnimationFrame(function () { requestAnimationFrame(function () { host.classList.add('settled'); }); });
    upright = paged();
    setPaged(upright);
    if (upright) { buildPaged(host, list); return; }
    // Two columns on a wide screen (app.css): the home at a glance on one side (the plan and the small tiles), the rooms
    // on the other; a guest gets only the rooms, in one list.
    var side = wholeHouse() ? document.createElement('div') : null;
    var rooms = document.createElement('div');
    rooms.className = 'col main';
    if (side) { side.className = 'col side'; host.appendChild(side); }
    host.appendChild(rooms);
    if (sensor && wholeHouse()) {
      planEl = document.createElement('section');
      planEl.className = 'card plan';
      planEl.setAttribute('aria-label', 'Home now');
      planEl.innerHTML = planHtml();
      planEl.querySelector('.plan-sensor').addEventListener('click', openSensorSheet);
      side.appendChild(planEl);
      warmSensorView();
    }
    cards = list.map(function (t) {
      var card = makeCard(t);
      rooms.appendChild(card.el);
      return card;
    });
    // The house's other things as tiles, two to a row: the speaker and the energy, then the sensor's light and air.
    var tiles = wholeHouse() ? document.createElement('div') : null;
    if (tiles) { tiles.className = 'minis'; side.appendChild(tiles); }
    if (tiles && speaker) {
      speakerCard = document.createElement('section');
      speakerCard.className = 'card mini speaker';
      speakerCard.innerHTML = speakerCardHtml();
      speakerCard.querySelector('.spk').addEventListener('click', switchSpeaker);
      tiles.appendChild(speakerCard);
      paintSpeaker();
    }
    if (tiles) {
      energyCard = document.createElement('section');
      energyCard.className = 'card mini energy';
      energyCard.innerHTML = energyCardHtml();
      energyCard.querySelector('[data-open]').addEventListener('click', openEnergy);
      tiles.appendChild(energyCard);
      paintEnergyCard();
    }
    if (tiles && sensor) {
      sensorCard = document.createElement('div');
      sensorCard.className = 'air-pair';
      sensorCard.innerHTML = sensorCardHtml();
      sensorCard.querySelectorAll('[data-air]').forEach(function (b) {
        b.addEventListener('click', function () { openAir(b.getAttribute('data-air')); });
      });
      tiles.appendChild(sensorCard);
      paintMap();
      paintAirCard();
      if (askOnOpen) { askOnOpen = false; if (!sensorPanel()) { closeSheet(); openSensorSheet(true); } }
      if (calibrateOnOpen) { openForCalibration(); }
      if (testWalkOnOpen) { openForTestWalk(); }
    }
    if (tiles && laundry) {
      laundry.forEach(function (m) {
        var el = document.createElement('section');
        el.className = 'card mini laundry';
        el.innerHTML = laundryCardHtml(m.id);
        el.querySelector('[data-open]').addEventListener('click', function () { openMachine(m.id); });
        tiles.appendChild(el);
        laundryCards[m.id] = el;
      });
      paintLaundry();
    }
    // The Whole home card sits at the very bottom, under everything else.
    if (homeCard) { rooms.appendChild(homeCard); }
    // The history card fills what the screen has left on a big one (hidden on smaller ones, app.css).
    sideEl = side;
    roomsEl = rooms;
    if (wholeHouse()) {
      feedEl = document.createElement('section');
      feedEl.className = 'card feed';
      feedEl.setAttribute('aria-label', 'History');
      foldFeed();
      placeFeed();
      rooms.style.setProperty('--room-rows', String(Math.ceil(list.length / 2)));
      if (lightLog) { paintFeed(); }
      if (feedShown() && !lightLog) { loadLog(); }
    }
    if (keptScroll) { $('page').scrollTop = keptScroll; }
  }

  // The two-screen phone page: the plan's screen and the things' screen, side by side in a pager that scrolls by itself (the
  // browser's own snap scroll, no dragging by script). The rooms' cards are still made, since render(), the plan and
  // the sheets all work from them, but they are not put on the page: each room's icon on the plan stands for its
  // card, and its sheet holds everything the card did.
  function buildPaged(host, list) {
    var pager = document.createElement('div');
    pager.className = 'pager';
    var first = document.createElement('section'), second = document.createElement('section');
    first.className = 'pscreen plan';
    first.setAttribute('aria-label', 'Home now');
    second.className = 'pscreen things';
    second.setAttribute('aria-label', 'Things at home');
    pager.appendChild(first);
    pager.appendChild(second);
    host.appendChild(pager);
    // The phone's screens never scroll the page; side by side the page is back where it was left.
    $('page').scrollTop = swiped() ? 0 : keptScroll || 0;

    // Screen 1: the plan upright, and beside it the sensor's button (its 3D view) above the whole home's power button.
    planEl = first;
    first.innerHTML = planHtml(true);
    var eye = first.querySelector('.plan-sensor');
    if (eye && !guest()) { eye.addEventListener('click', openSensorSheet); warmSensorView(); }
    // Lit while any light is on: a tap puts the house dark. Dark: a tap switches every light on.
    $('homepower').addEventListener('click', function () {
      change(home(), { on: !(summary(home().members).on > 0) });
    });
    first.querySelector('[data-home-sheet]').addEventListener('click', function () { openSheet(home()); });
    // Made to be painted and read, never shown: the plan's icons stand for the rooms, and the whole home has no card
    // here (its sheet opens from the word beside the power button, or from the middle of the ring round it).
    cards = list.map(function (t) { return makeCard(t); });
    homeCard = null;

    // Screen 2, top row: the speaker, then the washer and the dryer, stacked with the dryer on top.
    var devs = document.createElement('div');
    devs.className = 'devs';
    // A guest is shown every one of these in place, greyed out and empty (lock): the machines, the speaker, the readings.
    var locked = guest() ? ' locked' : '';
    if (speaker || locked) {
      speakerCard = document.createElement('section');
      speakerCard.className = 'card dev speaker' + locked;
      speakerCard.innerHTML = speakerDevHtml();
      if (locked) { speakerCard.querySelector('.mname').textContent = 'Speaker'; speakerCard.querySelector('.sfig').classList.add('is-off'); }
      else { speakerCard.querySelector('.spk').addEventListener('click', switchSpeaker); }
      devs.appendChild(speakerCard);
    }
    var machines = (guest() ? [{ id: 'dryer' }, { id: 'washer' }] : stacked()).filter(function (m) { return LAUNDRY[m.id]; });
    if (machines.length) {
      washCard = document.createElement('section');
      washCard.className = 'card washcard' + locked;
      washCard.setAttribute('aria-label', 'Washer and dryer');
      washCard.innerHTML = machines.map(function (m) { return machHtml(m.id); }).join('');
      if (locked) { machines = []; }
      machines.forEach(function (m) {
        var el = washCard.querySelector('[data-machine="' + m.id + '"]');
        el.addEventListener('click', function () { openMachine(m.id); });
        laundryCards[m.id] = el;
      });
      devs.appendChild(washCard);
    }
    if (devs.firstChild) { second.appendChild(devs); }

    // One wide card: energy, light and CO2 as three columns, each still the button that opens its sheet.
    var trio = document.createElement('section');
    trio.className = 'card trio' + locked;
    trio.setAttribute('aria-label', 'Energy, light and air');
    energyCard = document.createElement('div');
    energyCard.className = 'tcol energy' + locked;
    energyCard.innerHTML = energyCardHtml();
    if (!locked) { energyCard.querySelector('[data-open]').addEventListener('click', openEnergy); }
    trio.appendChild(energyCard);
    if (sensor || locked) {
      [['light', SUN, 'Light', 'lux', 'Light: how bright it is over time'], ['co2', AIR, 'CO₂', 'ppm', 'Air: the CO₂ level over time']].forEach(function (g) {
        var col = document.createElement('div');
        col.className = 'tcol air' + locked;
        col.innerHTML = gaugeHtml(g[0], g[1], g[2], g[3], g[4]);
        if (!locked) { col.querySelector('[data-air]').addEventListener('click', function () { openAir(g[0]); }); }
        trio.appendChild(col);
      });
      if (sensor) { sensorCard = trio; }
    }
    second.appendChild(trio);
    lock(first);
    lock(second);

    pagerEl = pager;
    pager.addEventListener('scroll', onPagerScroll, { passive: true });
    pager.addEventListener('scrollend', restPager);
    // The whole home's history, a card of its own under the things when the screens stand side by side (app.css hides
    // it on the phone, where it is in the whole home's sheet).
    feedEl = document.createElement('section');
    feedEl.className = 'card feed' + locked;
    feedEl.setAttribute('aria-label', 'History');
    foldFeed();
    if (locked) { feedEl.setAttribute('aria-disabled', 'true'); }
    placeFeed();
    if (lightLog) { paintFeed(); }
    if (feedShown() && !lightLog) { loadLog(); }
    paintMap();
    paintSpeaker();
    paintEnergyCard();
    if (sensor) {
      paintAirCard();
      if (askOnOpen) { askOnOpen = false; if (!sensorPanel()) { closeSheet(); openSensorSheet(true); } }
      if (calibrateOnOpen) { openForCalibration(); }
      if (testWalkOnOpen) { openForTestWalk(); }
    }
    paintLaundry();
    placePager();
  }

  // The controls a card and the panel share, wherever they are in it.
  function wire(el, t) {
    var powerBtn = el.querySelector('.power');
    if (powerBtn) {
      powerBtn.addEventListener('click', function () { change(t, { on: !(summary(t.members).on > 0) }); });
    }
    el.querySelectorAll('[data-scene]').forEach(function (b) {
      b.addEventListener('click', function () { setScene(t, b.getAttribute('data-scene')); });
    });
    el.querySelectorAll('[data-colour]').forEach(function (b) {
      b.addEventListener('click', function () { change(t, { on: true, colour: b.getAttribute('data-colour') }); });
    });
    slide(el.querySelector('.slider.bri'), function () { return summary(t.members).brightness / 254; },
      function (v) { return { brightness: Math.max(1, Math.round(v * 254)) }; }, t);
    slide(el.querySelector('.slider.warmth'), function () {
      var s = summary(t.members);
      return (s.warmth - s.warmMin) / Math.max(1, s.warmMax - s.warmMin);
    }, function (v) {
      var s = summary(t.members);
      return { warmth: Math.round(s.warmMin + v * (s.warmMax - s.warmMin)) };
    }, t);
    el.querySelectorAll('.bulb').forEach(function (row) {
      var name = row.getAttribute('data-light');
      var one = { kind: 'light', name: name, members: [name] };
      row.querySelector('.sw').addEventListener('click', function () {
        change(one, { on: !(summary([name]).on > 0) });
      });
      slide(row.querySelector('.slider'), function () { return summary([name]).brightness / 254; },
        function (v) { return { brightness: Math.max(1, Math.round(v * 254)) }; }, one);
    });
  }

  // ── The shell every sheet stands on ──
  // A sheet writes its markup into #panel in this order (all but .grab, .head and .panel-body as needed):
  //   .grab    .head (h2#panel-title, .sub, buttons, [data-close])    .stabs (the rooms' tabs, paintTabs)
  //   .pinned  what stays in view above the segments
  //   segmentsHtml([['now', ICON, 'Now'], ...], 'Spoken name of the row')
  //   .panel-body, holding one pageHtml(id, html) for each segment, or plain content when there are none
  // and then calls, in this order: var shell = dressSheet(panel, kind, shown); swipeToClose(panel); sheet = {...};
  // showSheet(); startLow(panel); and the two frames that add .up. shell.show(id) picks a segment, shell.now() tells the
  // one in view, shell.offer(id, false) takes one out while it has nothing to say; shown(id) hears every change. The
  // last one picked is kept for each kind of sheet until the app is closed.
  // Pages lie over each other and each scrolls by itself, so the sheet is as tall as its tallest page and a change of
  // segment moves nothing. A page with a list without end takes the class "long" (third argument of pageHtml): it fills
  // that height and never sets it.
  // On a window 1100 or wider the sheet has two columns: whatever carries data-col="left" (.pinned, a page, a block in a
  // page or in the body) moves into .left-col, the rest stays at the right. A page that stands at the left has no segment
  // while it does. So find a sheet's parts from the panel, never from .panel-body.
  // A finger drawn sideways over the content turns to the next or the previous of the sheet's main tabs, with nothing to
  // call: the rooms' tabs (.stabs) where they show, for which the sheet says how: sheet.showTab(n, still) goes to a tab,
  // without its own slide when still, and sheet.drawTab(n) draws it into whatever sheet.el is; else the segments.
  // sheetNote(text) says something inside the open sheet for a few seconds; problem(text) does so by itself.

  var TWO_COLUMNS = matchMedia('(min-width: 1100px) and (min-height: 600px)');
  var segmentNow = {};

  function segmentsHtml(list, spoken) {
    return '<div class="segs' + (list.length > 3 ? ' many' : '') + '" role="tablist" aria-label="' + esc(spoken) + '">' + list.map(function (g) {
      return '<button type="button" role="tab" id="seg-' + g[0] + '" data-seg="' + g[0] + '" aria-controls="page-' + g[0] + '">' + g[1] + '<span>' + esc(g[2]) + '</span></button>';
    }).join('') + '</div>';
  }

  function pageHtml(id, html, cls, attrs) {
    return '<section class="seg-page' + (cls ? ' ' + cls : '') + '" id="page-' + id + '" data-page="' + id + '" role="tabpanel" aria-labelledby="seg-' + id + '"' +
      (attrs ? ' ' + attrs : '') + '>' + html + '</section>';
  }

  function dressSheet(panel, kind, shown) {
    panel.kind = kind;
    var bar = panel.querySelector('.segs');
    var buttons = bar ? [].slice.call(bar.querySelectorAll('[data-seg]')) : [];
    var pages = [].slice.call(panel.querySelectorAll('.seg-page'));
    var left = null, spots = [], now = null;
    function idOf(b) { return b.getAttribute('data-seg'); }
    function atLeft(id) { return !!left && pages.some(function (p) { return p.getAttribute('data-page') === id && left.contains(p); }); }
    function paint() {
      var list = buttons.filter(function (b) { return !b.out && !atLeft(idOf(b)); });
      var on = list.filter(function (b) { return idOf(b) === segmentNow[kind]; })[0] || list.filter(function (b) { return !b.disabled; })[0];
      var was = now;
      now = on ? idOf(on) : null;
      buttons.forEach(function (b) {
        b.hidden = list.indexOf(b) < 0;
        b.setAttribute('aria-selected', String(b === on));
        b.tabIndex = b === on ? 0 : -1;
      });
      if (bar) { bar.hidden = list.length < 2; }
      // The first and the last in sight: on a phone their highlight takes the bar's own corners (app.css).
      buttons.forEach(function (b) { var at = list.indexOf(b); if (at === 0) { b.setAttribute('data-end', 'first'); } else if (at >= 0 && at === list.length - 1) { b.setAttribute('data-end', 'last'); } else { b.removeAttribute('data-end'); } });
      pages.forEach(function (p) {
        var id = p.getAttribute('data-page'), is = id === now || atLeft(id);
        p.classList.toggle('shown', is);
        p.inert = !is;
      });
      if (now !== was && !(paging && paging.switching)) { stopPaging(); }
      if (now && now !== was && shown) { shown(now); }
    }
    function pick(id) { segmentNow[kind] = id; paint(); }
    // Into two columns, or back into one with every part where it was written.
    function columns() {
      stopPaging();
      var parts = left ? [] : [].slice.call(panel.querySelectorAll('[data-col="left"]'));
      if (TWO_COLUMNS.matches && parts.length) {
        left = document.createElement('div');
        left.className = 'left-col';
        spots = parts.map(function (el) {
          var spot = document.createComment('');
          el.parentNode.insertBefore(spot, el);
          left.appendChild(el);
          return [el, spot];
        });
        panel.insertBefore(left, bar || panel.querySelector('.panel-body'));
      } else if (!TWO_COLUMNS.matches && left) {
        spots.forEach(function (p) { p[1].parentNode.replaceChild(p[0], p[1]); });
        panel.removeChild(left);
        left = null;
      }
      paint();
    }
    buttons.forEach(function (b) { b.addEventListener('click', function () { pick(idOf(b)); }); });
    if (bar) {
      bar.addEventListener('keydown', function (e) {
        var list = buttons.filter(function (b) { return !b.hidden && !b.disabled; }), at = list.indexOf(document.activeElement);
        var to = { ArrowRight: at + 1, ArrowLeft: at - 1, Home: 0, End: list.length - 1 }[e.key];
        if (to == null || at < 0) { return; }
        e.preventDefault();
        to = list[(to + list.length) % list.length];
        pick(idOf(to));
        to.focus();
      });
    }
    panel.shell = {
      columns: columns,
      show: pick,
      now: function () { return now; },
      offer: function (id, on) {
        var b = buttons.filter(function (x) { return idOf(x) === id; })[0];
        if (b && b.out !== !on) { b.out = !on; paint(); }
      }
    };
    columns();
    return panel.shell;
  }

  // The sheet comes into view and takes the focus, and the page behind it is out of reach until closeSheet() gives the
  // focus back to what opened it (a finger's tap leaves no focus on a button on some phones, so the last press counts).
  var cameFrom = null, lastPress = null;
  window.addEventListener('click', function (e) { lastPress = e.target.closest ? e.target.closest('button') : null; }, true);
  function showSheet() {
    var page = document.querySelector('.wrap'), panel = $('panel'), a = document.activeElement;
    if (!page.inert) { cameFrom = a && page.contains(a) ? a : lastPress; }
    $('sheet').hidden = false;
    page.inert = true;
    panel.tabIndex = -1;
    panel.focus({ preventScroll: true });
  }
  function leaveSheet() {
    var a = document.activeElement, back = !a || a === document.body || $('panel').contains(a);
    document.querySelector('.wrap').inert = false;
    if (back && cameFrom && cameFrom.isConnected) { cameFrom.focus({ preventScroll: true }); }
    cameFrom = null;
  }

  // Tab goes round inside the open sheet.
  document.addEventListener('keydown', function (e) {
    if (e.key !== 'Tab' || !sheet || e.defaultPrevented) { return; }
    var list = [].filter.call(sheet.el.querySelectorAll('button, select, input, a[href], [tabindex="0"]'), function (el) {
      return !el.disabled && el.tabIndex >= 0 && !el.closest('[inert]') && el.getClientRects().length && getComputedStyle(el).visibility !== 'hidden';
    });
    var at = list.indexOf(document.activeElement), to = e.shiftKey ? (at <= 0 ? list.length - 1 : -1) : at === list.length - 1 ? 0 : -1;
    if (to >= 0 && list[to]) { e.preventDefault(); list[to].focus(); }
  });

  // A few words over the top of the sheet's content, for a change that was refused: it goes by itself, or at a tap.
  // False when no sheet is open to say it in.
  var noteTimer = 0;
  function sheetNote(text) {
    if (!sheet) { return false; }
    var slot = sheet.el.querySelector('.note-slot');
    if (!slot) {
      slot = document.createElement('div');
      slot.className = 'note-slot';
      slot.setAttribute('role', 'alert');
      slot.innerHTML = '<p class="sheet-note"></p>';
      slot.addEventListener('click', function () { slot.classList.remove('up'); });
      sheet.el.insertBefore(slot, sheet.el.querySelector('.head').nextSibling);
      void slot.offsetWidth;
    }
    slot.firstChild.textContent = text;
    slot.classList.add('up');
    clearTimeout(noteTimer);
    noteTimer = setTimeout(function () { slot.classList.remove('up'); }, 6000);
    return true;
  }

  // ── The panel: everything for one room, pulled up from the bottom ──

  // One sheet for a room, a light that is in no room, and the whole home: brightness and the last change always in view,
  // then Scenes, Colour, Lights, Auto and History.
  function areaOf(room) { return (SENSOR_ROOMS.filter(function (r) { return r[2] === room; })[0] || [])[0]; }

  function openSheet(t) {
    if (!settable(t)) { return; }
    var room = t.kind === 'room' ? t.name : null, area = room && areaOf(room);
    var bulbRow = function (n, inRoom) {
      return '<div class="bulb" data-light="' + esc(n) + '"><span class="bname">' + esc(shortName(n, inRoom)) + '</span>' +
        sliderHtml('mini', n + ' brightness') + '<button class="sw" type="button" role="switch" aria-label="' + esc(n) + '"></button></div>';
    };
    // The whole home lists its bulbs room by room, each room a card under its name, so one is found at a glance.
    var groups = room ? [{ name: room, lights: t.members }] : house.rooms.map(function (r) {
      return { name: r.name, lights: r.lights.filter(function (n) { return t.members.indexOf(n) >= 0; }) };
    });
    if (!room) {
      var grouped = {};
      groups.forEach(function (g) { g.lights.forEach(function (n) { grouped[n] = true; }); });
      var rest = t.members.filter(function (n) { return !grouped[n]; });
      if (rest.length) { groups.push({ name: null, lights: rest }); }
    }
    var bulbs = groups.filter(function (g) { return g.lights.length; }).map(function (g) {
      return '<section class="part">' + (room ? '' : '<h3>' + esc(g.name || 'Other') + '</h3>') +
        '<div class="bulbs">' + g.lights.map(function (n) { return bulbRow(n, g.name); }).join('') + '</div></section>';
    }).join('');
    var segs = [['scenes', SCENE, 'Scenes'], ['colour', DROP, 'Colour']], pages = pageHtml('scenes', moodsHtml(), '', 'data-col="left"') +
      pageHtml('colour', '<section class="part"><h3>Warmth</h3>' + sliderHtml('warmth', 'Cool', null, t.name + ' warmth') +
        '</section><section class="part"><h3>Any colour</h3><div class="swatches">' + COLOURS.map(function (c) {
          return '<button class="swatch" type="button" style="--s:' + c + '" data-colour="' + pure(c) + '" aria-label="Colour ' + c + '"></button>';
        }).join('') + '</div></section>');
    if (t.members.length > 1) { segs.push(['lights', BULB, 'Lights']); pages += pageHtml('lights', bulbs, room ? '' : 'long'); }
    if (t.kind !== 'light') { segs.push(['auto', WAND, 'Auto']); pages += pageHtml('auto', autoHtml(t)); }
    segs.push(['history', PAST, 'History']);
    pages += pageHtml('history', guest() ? '' : '<section class="part log"><ol><li class="none">Looking it up…</li></ol></section>', 'long');
    var panel = $('panel');
    plainPanel(panel);
    if (area) { panel.setAttribute('data-room', area); }
    panel.innerHTML =
      '<div class="grab" aria-hidden="true"></div>' +
      '<div class="head lights-head"><div class="names"><h2 id="panel-title"><i aria-hidden="true">' + (t.kind === 'all' ? HOUSE : room ? ROOM_ICONS[area] || SUN : BULB) + '</i>' + esc(t.name) + '</h2><p class="sub"></p></div>' +
        '<button class="power" type="button" aria-label="' + esc(t.name) + ' on or off">' + POWER + '</button>' +
        '<button class="close" type="button" data-close aria-label="Close">' + CLOSE + '</button></div>' +
      '<div class="pinned" data-col="left">' + sliderHtml('bri', 'Brightness', SUN, t.name + ' brightness') + whyNowHtml() + '</div>' +
      segmentsHtml(segs, t.name + ' settings') +
      '<div class="panel-body lights-body" style="' + moodRoom() + '">' + pages + '</div>';
    wire(panel, t);
    if (guest()) { panel.querySelector('[data-seg="history"]').classList.add('locked'); }
    lock(panel);
    // The line with the last change opens the history and folds it again, back to the tab it was opened from.
    var why = panel.querySelector('.why-now'), before = 'scenes';
    var shell = dressSheet(panel, 'lights', function (id) {
      if (id !== 'history') { before = id; }
      if (!guest()) { why.setAttribute('aria-expanded', String(id === 'history')); }
    });
    panel.querySelector('[data-close]').addEventListener('click', closeSheet);
    // One listener for the Auto page, whose room lines are drawn once the rule has said which rooms it knows.
    var auto = panel.querySelector('.auto');
    if (auto) {
      auto.addEventListener('click', function (e) {
        var b = e.target.closest('.sw');
        if (b && !b.disabled) { if (b.hasAttribute('data-ahead')) { switchAhead(b.getAttribute('data-ahead')); } else { switchAuto(b.getAttribute('data-auto')); } }
      });
    }
    swipeToClose(panel);
    sheet = { el: panel, target: t };
    if (!guest()) {
      why.setAttribute('aria-controls', 'page-history');
      why.addEventListener('click', function () { shell.show(shell.now() === 'history' ? before : 'history'); });
      if (auto) { wireSetter(auto.querySelector('[data-set="off"]'), function (v) { return post('/api/reflex', { offAfter: v }); }); }
      if (t.kind === 'all') {
        wireSetter(panel.querySelector('[data-set="lefton"]'), function (v) { return post('/api/left-on', { afterMinutes: v }); });
        paintLeftOn();
        wireBackup(panel.querySelector('.backup'));
      }
      paintLog();
      loadLog();
    }
    showSheet();
    // The next frame, so it slides up rather than appearing.
    requestAnimationFrame(function () { requestAnimationFrame(function () { $('sheet').classList.add('up'); }); });
    render();
    startMoods(panel);
    startLow(panel);
  }

  // Resolves once the sheet has finished sliding up (at once when motion is reduced, as it then does not slide).
  function afterSlide(panel) {
    return new Promise(function (done) {
      if (matchMedia('(prefers-reduced-motion: reduce)').matches) { done(); return; }
      var t = setTimeout(end, 400);
      function end(e) {
        if (e && (e.target !== panel || e.propertyName !== 'transform')) { return; }
        clearTimeout(t); panel.removeEventListener('transitionend', end); done();
      }
      panel.addEventListener('transitionend', end);
    });
  }

  // A room's sheet glows in its lights' colour, set on the panel itself. The panel is shared by every sheet, so that
  // colour is taken off again when the sheet has gone, and before a sheet that has no colour of its own opens: Energy
  // opened after a lit room used to glow in that room's colour.
  function plainPanel(panel) {
    stopPaging();
    ['--c', '--c2', '--c3', '--glow', '--theme'].forEach(function (k) { panel.style.removeProperty(k); });
    panel.themeKey = null;
    panel.shell = null;
    panel.kind = null;
    panel.removeAttribute('data-room');
  }

  function closeSheet(ms) {
    if (!sheet) { return; }
    ms = typeof ms === 'number' ? ms : 300;
    stopPaging();
    if (sheet.dispose) { sheet.dispose(); }
    sheet = null;
    unsettle();
    leaveSheet();
    var s = $('sheet');
    s.classList.remove('up');
    // Closed in the middle of a drag (its room switched off at the wall), it still slides away rather than vanishing.
    $('panel').classList.remove('dragging');
    $('panel').style.transform = '';
    $('panel').style.transitionDuration = ms !== 300 ? Math.round(ms) + 'ms, 300ms' : '';
    setTimeout(function () {
      if (!sheet) { s.hidden = true; $('panel').innerHTML = ''; plainPanel($('panel')); $('panel').style.height = ''; $('panel').style.transitionTimingFunction = ''; $('panel').style.transitionDuration = ''; $('panel').classList.remove('half'); }
    }, ms);
  }

  // A phone's sheet can stand at up to three heights: its own; the one it first opens at, tall enough for the first page of
  // a sheet with segments to be seen whole; and half open, its top at 40% of the screen, where a thumb reaches its buttons
  // and the home shows behind it. Its content scrolls inside. Pulled by its top, or by its content, it follows the finger
  // and settles on whichever height is nearer (the flick counts); pulled well below the lowest it closes. It opens at the
  // height its kind of sheet was last left at, kept on the phone. A sheet no taller than half the screen opens whole.
  var REACH = 0.4;
  var SHEET_AT_KEY = 'sheetAt';
  var sheetAt = {};
  try { sheetAt = JSON.parse(localStorage.getItem(SHEET_AT_KEY)) || {}; } catch (e) { /* none kept */ }
  // On a screen wide and tall enough (a tablet either way up, a computer) a panel is a card floating in the middle, at its
  // own height, closed by its button, the backdrop or Escape; the low height and the drag are for a phone held in one hand.
  var FLOATING = matchMedia('(min-width: 720px) and (min-height: 600px)');
  // On a phone held sideways it stands against the right edge, as tall as the screen: no low height and no drag there either.
  var SIDEWAYS = matchMedia('(orientation: landscape) and (min-width: 560px) and (max-width: 1000px) and (max-height: 480px)');
  function floating() { return FLOATING.matches || SIDEWAYS.matches; }
  // Turned while a panel is open: it takes the shape for the new screen, at its whole height.
  var onFloating = function () {
    if (!sheet) { return; }
    unsettle();
    var panel = $('panel');
    panel.classList.add('dragging');
    panel.style.transform = '';
    panel.style.transitionTimingFunction = '';
    panel.style.transitionDuration = '';
    panel.style.height = '';
    panel.classList.remove('half');
    tabsStay(panel, 0);
    void panel.offsetHeight;
    panel.classList.remove('dragging');
  };
  [FLOATING, SIDEWAYS].forEach(function (q) {
    if (q.addEventListener) { q.addEventListener('change', onFloating); } else if (q.addListener) { q.addListener(onFloating); }
  });
  TWO_COLUMNS.addEventListener('change', function () { if (sheet && sheet.el.shell) { sheet.el.shell.columns(); } });
  // How tall the bar is, for the sideways phone, whose plan stands beside it: a warning or a question makes it taller.
  if (window.ResizeObserver) {
    new ResizeObserver(function () {
      document.documentElement.style.setProperty('--bar-h', document.querySelector('.bar').offsetHeight + 'px');
    }).observe(document.querySelector('.bar'));
  }

  // heights: those it can stand at, tallest first, each at least 60 px under the one before; opens: which of them a sheet
  // nobody has moved yet opens at.
  function sheetSizes(panel) {
    var was = panel.style.height;
    panel.style.height = '';
    var full = panel.offsetHeight;
    var room = $('sheet').clientHeight;
    var half = Math.round(room * (1 - REACH)), first = half;
    // A sheet with segments opens tall enough for its first page to be seen whole, when the screen has the room.
    // (Room the body keeps for what that page can unfold, a room's moods on a phone, is part of it: app.css.)
    var page = panel.querySelector('.panel-body > .seg-page'), body = page && page.parentNode;
    if (page) { first = Math.max(half, full - body.clientHeight + Math.max(page.scrollHeight, parseFloat(getComputedStyle(body, '::before').height) || 0)); }
    panel.style.height = was;
    var heights = [full], opens = 0;
    if (full > first + 60) { heights.push(first); opens = 1; }
    if (heights[heights.length - 1] > half + 60) { heights.push(half); }
    return { room: room, full: full, heights: heights, opens: opens };
  }
  // Which of its heights a sheet opens at: the one its kind was last left at (the lowest, the tallest, or between).
  function opensAt(panel, s) {
    var n = s.heights.length, kept = sheetAt[panel.kind];
    return n < 2 ? 0 : kept === 'low' ? n - 1 : kept === 'full' ? 0 : kept === 'between' && n > 2 ? 1 : s.opens;
  }
  function keepHeight(panel, at, of) {
    if (!panel.kind || of < 2) { return; }
    sheetAt[panel.kind] = at === of - 1 ? 'low' : at === 0 ? 'full' : 'between';
    try { localStorage.setItem(SHEET_AT_KEY, JSON.stringify(sheetAt)); } catch (e) { /* not kept */ }
  }

  // `whole` keeps a sheet at its own height (the sensor's 3D view needs it all).
  // Once a released sheet has slid to its height, it swaps its slide for that height in one frame, unseen (same top).
  var settling = null;
  function settle(low, moves) {
    var panel = $('panel');
    var done = function (e) {
      if (e && (e.target !== panel || e.propertyName !== 'transform')) { return; }
      unsettle();
      if (!sheet) { return; }
      panel.classList.add('dragging');
      panel.style.transitionTimingFunction = '';
      panel.style.height = low ? low + 'px' : '';
      panel.style.transform = '';
      var bar = tabsStay(panel, 0);
      if (bar) { bar.style.transitionTimingFunction = ''; }
      void panel.offsetHeight;
      panel.classList.remove('dragging');
    };
    settling = { done: done, timer: setTimeout(done, moves ? 400 : 0) };
    if (moves) { panel.addEventListener('transitionend', done); }
  }
  function unsettle() {
    if (!settling) { return; }
    clearTimeout(settling.timer);
    $('panel').removeEventListener('transitionend', settling.done);
    settling = null;
  }

  // On a phone the tabs are a bar at the sheet's lower edge (app.css). A sheet under a finger keeps its full height and
  // only slides, which would take the bar off the screen: it is held back by as much as the sheet has slid, so it stays on
  // the screen's edge down to the sheet's lowest height and leaves with it below that. Nothing to hold where the tabs
  // stand over the page.
  function tabsStay(panel, by) {
    var bar = [].filter.call(panel.children, function (el) { return el.matches('.segs'); })[0];
    if (!bar || !bar.style.transform && bar !== footBar(panel)) { return null; }
    bar.style.transform = by > 0 ? 'translateY(' + -by + 'px)' : '';
    return bar;
  }
  // The bar of tabs where it stands at the sheet's lower edge and is in sight; null where the tabs are over the page.
  function footBar(panel) {
    var bar = [].filter.call(panel.children, function (el) { return el.matches('.segs'); })[0];
    return bar && !bar.hidden && getComputedStyle(bar).position === 'absolute' ? bar : null;
  }

  function startLow(panel, whole) {
    unsettle();
    panel.style.transitionDuration = '';
    panel.style.transitionTimingFunction = '';
    var s = whole || floating() ? null : sheetSizes(panel), at = s ? opensAt(panel, s) : 0;
    panel.classList.toggle('half', at > 0);
    panel.style.height = at > 0 ? s.heights[at] + 'px' : '';
  }

  // Back to its own height once it has finished opening fully, so content that loads later can still grow it.
  $('panel').addEventListener('transitionend', function (e) {
    if (e.target === this && e.propertyName === 'height' && !this.classList.contains('half') && !this.classList.contains('dragging')) {
      this.style.height = '';
    }
  });

  // Drag the top of the panel: up to open it further, down to a lower height, further down to put it away.
  function swipeToClose(panel) {
    var head = panel.querySelector('.grab');
    var top = panel.querySelector('.head');
    var start = null;
    // While a finger holds it, the sheet keeps its full height and only slides (no new layout per frame, so it follows the
    // finger smoothly); it takes the lower height once it has settled there.
    function begin(y, t, id) {
      unsettle();
      var from = Math.round(panel.getBoundingClientRect().top - $('sheet').getBoundingClientRect().top);
      panel.classList.add('dragging');
      var s = sheetSizes(panel);
      s.heights[0] = s.full = Math.max(s.full, panel.offsetHeight);
      var base = s.room - s.full;
      panel.style.height = s.full + 'px';
      panel.style.transform = 'translateY(' + (from - base) + 'px)';
      start = { y: y, id: id, s: s, base: base, from: from, at: from, v: 0, t: t, last: y, rest: s.room - s.heights[s.heights.length - 1] };
      tabsStay(panel, Math.min(from, start.rest) - base);
    }
    function move(y, t) {
      if (!sheet) { start = null; return; }
      // Where the top of the sheet is: never above its full height.
      var at = Math.max(start.base, start.from + y - start.y);
      panel.style.transform = 'translateY(' + (at - start.base) + 'px)';
      tabsStay(panel, Math.min(at, start.rest) - start.base);
      var dt = t - start.t;
      if (dt > 0) { start.v = 0.7 * (y - start.last) / dt + 0.3 * start.v; }
      start.t = t;
      start.last = y;
      start.at = at;
    }
    function finish(t) {
      var s = start.s, at = start.at, start0 = start.from, base = start.base;
      // A finger that stopped before letting go has no flick.
      var v = t - start.t > 90 ? 0 : start.v;
      var aim = at + v * 160;
      var rest = start.rest;
      start = null;
      if (!sheet) { return; }
      panel.classList.remove('dragging');
      // The heights it can settle on, top to bottom, then closed. Where the finger let go picks one; a flick can carry it
      // one stop past where the drag began and no further, so a hard flick from fully open lands on the next height down.
      var stops = s.heights.map(function (h) { return s.room - h; });
      var pick = function (y) {
        if (y > rest + 90) { return stops.length; }
        return stops.reduce(function (best, k, i) { return Math.abs(y - k) < Math.abs(y - stops[best]) ? i : best; }, 0);
      };
      var here = pick(at), began = pick(start0), flung = pick(aim);
      var to = flung > here ? Math.min(flung, Math.max(here, began + 1)) : Math.max(flung, Math.min(here, began - 1));
      // The 300 ms slide starts at the finger's own speed and eases to a stop, so letting go never jolts it: the start of its
      // curve is bent to that speed (a finger that had stopped starts it from rest).
      var glide = function (to, ms) {
        var far = Math.abs(to - at);
        var steep = far > 1 && v * (to - at) > 0 ? Math.abs(v) * ms / far : 0;
        var x1 = steep > 5 ? 1 / steep : 0.2, y1 = Math.min(1, 0.2 * steep);
        var curve = 'cubic-bezier(' + x1.toFixed(3) + ', ' + y1.toFixed(3) + ', .2, 1)';
        panel.style.transitionTimingFunction = curve + ', cubic-bezier(.2, .8, .2, 1)';
        return curve;
      };
      // Pulled away, it leaves no faster than the finger was going: a slow pull closes over up to 400 ms.
      if (to === stops.length) {
        var away = v > 0 ? Math.max(200, Math.min(400, 1.6 * (s.room - at) / v)) : 300;
        glide(s.room, away);
        closeSheet(away);
        return;
      }
      var toLow = to > 0;
      panel.classList.toggle('half', toLow);
      keepHeight(panel, to, stops.length);
      var goal = stops[to] - base;
      var moves = Math.abs(at - base - goal) > 1 && !matchMedia('(prefers-reduced-motion: reduce)').matches;
      var curve = glide(goal + base, 300);
      panel.style.transform = 'translateY(' + goal + 'px)';
      // The tabs go with it on the same curve, so they stay on the screen's edge all the way.
      var bar = tabsStay(panel, goal);
      if (bar) { bar.style.transitionTimingFunction = curve; }
      settle(toLow ? s.heights[to] : 0, moves);
    }
    [head, top].forEach(function (el) {
      el.addEventListener('pointerdown', function (e) {
        if (e.target.closest('button') || floating()) { return; }
        begin(e.clientY, e.timeStamp, e.pointerId);
        el.setPointerCapture(e.pointerId);
      });
      el.addEventListener('pointermove', function (e) {
        if (start && e.pointerId === start.id) { move(e.clientY, e.timeStamp); }
      });
      function end(e) {
        if (start && e.pointerId === start.id) { finish(e.timeStamp); }
      }
      el.addEventListener('pointerup', end);
      el.addEventListener('pointercancel', end);
    });

    // The content hands a vertical pull to the sheet, as an iOS sheet does: pulled down while scrolled to its top, the
    // whole sheet follows the finger; pushed up while the sheet is low, the sheet grows first. Anything else scrolls.
    var body = panel.querySelector('.panel-body');
    if (!body) { return; }
    var touch = null;
    body.addEventListener('touchstart', function (e) {
      touch = null;
      if (start || e.touches.length !== 1 || floating()) { return; }
      // The 3D view and its time strip turn and scrub under the finger: they keep their own gestures.
      if (e.target.closest('.sv-canvas, .sv-strip')) { return; }
      var f = e.touches[0];
      touch = { id: f.identifier, x: f.clientX, y: f.clientY, taken: false, box: e.target.closest('.seg-page') || body };
    }, { passive: true });
    body.addEventListener('touchmove', function (e) {
      if (!touch) { return; }
      var f = [].filter.call(e.changedTouches, function (c) { return c.identifier === touch.id; })[0];
      if (!f) { return; }
      if (!touch.taken) {
        var dx = f.clientX - touch.x, dy = f.clientY - touch.y;
        var down = dy > 0 && touch.box.scrollTop <= 0, grow = dy < 0 && panel.classList.contains('half');
        if (Math.abs(dy) < 8 || Math.abs(dy) < Math.abs(dx) * 1.5) {
          if (Math.abs(dx) >= 8) { touch = null; return; } // a sideways gesture (a slider, a chart): not the sheet's
          // Not decided yet, but a scroll that may become the sheet's must not start: once it has, iOS won't hand it back.
          if ((down || grow) && e.cancelable) { e.preventDefault(); }
          return;
        }
        // Once the page has begun scrolling the move can't be taken back; leave it to the scroll.
        if (!(down || grow) || !e.cancelable || !sheet) { touch = null; return; }
        touch.taken = true;
        // A slider under the finger was waiting to see which way it went: it drops its press, so letting go sets nothing.
        var held = e.target.closest && e.target.closest('.slider');
        if (held && held.letGo) { held.letGo(); }
        begin(f.clientY, e.timeStamp, 'touch');
      }
      e.preventDefault();
      move(f.clientY, e.timeStamp);
    }, { passive: false });
    function letGo(e) {
      if (!touch) { return; }
      var was = touch.taken;
      touch = null;
      if (!was || !start || start.id !== 'touch') { return; }
      finish(e.timeStamp);
      dropClick(panel);
    }
    body.addEventListener('touchend', letGo);
    body.addEventListener('touchcancel', letGo);
  }

  // A drag that began on a button is no tap: the click it may still end in is dropped. The next press is a new one, and counts.
  function dropClick(panel) {
    var drop = function (e) { e.stopPropagation(); e.preventDefault(); };
    var done = function () { panel.removeEventListener('click', drop, true); window.removeEventListener('pointerdown', done, true); };
    panel.addEventListener('click', drop, true);
    window.addEventListener('pointerdown', done, true);
    setTimeout(done, 400);
  }

  // ── A sideways swipe turns the sheet's tabs ──
  // A finger drawn sideways over a sheet's content goes to the next or the previous of its main tabs: the rooms' tabs
  // where they show, else the segments, only those that can be tapped just now. The content follows the finger with the
  // neighbour's beside it, and the highlight goes along the row of tabs. Let go past a third of the way, or with a flick,
  // it goes on; else it comes back. Past the first or the last tab it gives way less and less.
  // Segments all lie in the sheet. A room's tab is only drawn once picked, so its neighbour is drawn into a copy of the
  // sheet; let go, the sheet itself becomes the tab that comes in, ready for a tap while it still slides, and a copy
  // takes away what leaves.

  // What moves sideways under a finger, or is no content, keeps its own gestures. So does the screen's left edge: iOS goes
  // back from there.
  var NOT_PAGED = '.slider, [role="slider"]:not([tabindex="-1"]), .sn-home, input, textarea, .grab, .head, .stabs, .segs, .note-slot, .m-ask, .walk-view';
  var PAGE_LOCK = 10, PAGE_EDGE = 20, PAGE_FLICK = 0.3; // px, px, px a ms
  var CALM = matchMedia('(prefers-reduced-motion: reduce)');
  var paging = null, pageFinger = null;

  function pagedFrom(el, panel) {
    if (el.closest(NOT_PAGED)) { return false; }
    for (; el && el !== panel; el = el.parentElement) {
      if (el.scrollWidth > el.clientWidth + 1 && /auto|scroll/.test(getComputedStyle(el).overflowX)) { return false; }
    }
    return true;
  }

  // The row of main tabs, those of it that can be picked, and the place of the lit one; null with nothing to turn to.
  function mainTabs(panel) {
    var bar = [].filter.call(panel.children, function (el) { return el.matches('.stabs, .segs') && el.getClientRects().length; })[0];
    var list = bar ? [].filter.call(bar.querySelectorAll('[role="tab"]'), function (b) { return !b.hidden && !b.disabled; }) : [];
    var at = list.findIndex(function (b) { return b.getAttribute('aria-selected') === 'true'; });
    return list.length > 1 && at >= 0 ? { bar: bar, list: list, at: at } : null;
  }

  // A picture of the open sheet, laid over it: its parts, how far each is scrolled, and what its canvases show; the 3D
  // view's too when the tab is leaving (it takes a moment to read back, and the tab beside it draws its own).
  function copySheet(panel, leaving) {
    var copy = document.createElement('div'), room = panel.getAttribute('data-room'), kept = '.left-col, .panel-body, .seg-page, canvas';
    var from = [].filter.call(panel.querySelectorAll(kept), function (el) { return !el.closest('.peek'); });
    copy.className = 'peek';
    copy.inert = true;
    copy.setAttribute('aria-hidden', 'true');
    if (room) { copy.setAttribute('data-room', room); }
    [].forEach.call(panel.children, function (el) {
      if (el.classList.contains('peek')) { return; }
      copy.appendChild(el.cloneNode(true)).style.transform = '';
    });
    panel.appendChild(copy);
    copy.querySelectorAll(kept).forEach(function (el, i) {
      var of = from[i];
      if (el.tagName !== 'CANVAS') { el.scrollTop = of.scrollTop; return; }
      var seen = of.classList.contains('sv-canvas');
      if (!of.width || !of.height || seen && !leaving) { return; }
      if (seen && sheet.view) { sheet.view.draw(); }
      el.getContext('2d').drawImage(of, 0, 0);
    });
    return copy;
  }

  // The finger has gone sideways: `way` is 1 toward the next tab, -1 toward the one before. False when there is nothing
  // to turn. One still sliding from the last swipe is caught where it is.
  function startPaging(panel, way) {
    var tabs = sheet && !sheet.walking && !sheet.ask ? mainTabs(panel) : null;
    if (!tabs) { return false; }
    var from = paging && paging.live ? slidTo(paging.live[0]) : 0;
    stopPaging();
    var rooms = tabs.bar.classList.contains('stabs'), body = panel.querySelector('.panel-body');
    var p = paging = { panel: panel, tabs: tabs, rooms: rooms, wide: rooms ? panel.clientWidth : body.clientWidth, from: from, x: from, beside: {} };
    p.over = new Promise(function (done) { p.done = done; });
    if (CALM.matches) { return true; }
    if (rooms) { panel.classList.add('turning'); }
    p.live = [].filter.call(rooms ? panel.children : body.children, function (el) { return el.matches(rooms ? '.left-col, .segs, .panel-body' : '.seg-page.shown'); });
    if (!rooms) { p.live[0].classList.add('beside'); }
    p.glide = document.createElement('div');
    p.glide.className = 'tabglide';
    tabs.bar.classList.add('turning');
    beside(p, way);
    pageBy(0);
    return true;
  }

  function slidTo(el) { return new DOMMatrixReadOnly(getComputedStyle(el).transform).m41; }

  function tabKey(b) { return b.hasAttribute('data-tab') ? +b.getAttribute('data-tab') : b.getAttribute('data-seg'); }

  // What stands on that side of the tab shown, made the first time it is asked for; null past the last one.
  function beside(p, way) {
    var b = p.tabs.list[p.tabs.at + way];
    if (!b || p.beside[way]) { return b ? p.beside[way] : null; }
    var el, mine = sheet;
    if (p.rooms) {
      el = copySheet(p.panel);
      sheet = Object.assign({}, mine, { el: el });
      try { mine.drawTab(tabKey(b)); } finally { sheet = mine; }
    } else {
      el = p.panel.querySelector('.panel-body > [data-page="' + tabKey(b) + '"]');
      el.classList.add('beside');
    }
    return (p.beside[way] = el);
  }

  // The finger is dx from where it went sideways.
  function pageBy(dx) {
    var p = paging, x = p.from + dx, way = x < 0 ? 1 : -1;
    if (!p.live) { p.x = x; return; }
    if (x && !beside(p, way)) { x = -way * p.wide * (1 - 1 / (Math.abs(x) * 0.55 / p.wide + 1)); }
    p.x = x = Math.max(-p.wide, Math.min(p.wide, x));
    p.live.forEach(function (el) { el.style.transform = 'translateX(' + x + 'px)'; });
    [1, -1].forEach(function (w) { if (p.beside[w]) { p.beside[w].style.transform = 'translateX(' + (x + w * p.wide) + 'px)'; } });
    lightTabs(p, p.tabs.list[p.tabs.at], p.beside[way] ? p.tabs.list[p.tabs.at + way] : null, Math.abs(x) / p.wide);
  }

  // The highlight, that share of the way from tab a to tab b, in the mix of their colours.
  function lightTabs(p, a, b, share) {
    var bar = p.tabs.bar, fill = function (t) {
      var tone = t.hasAttribute('data-tab') && !t.getAttribute('data-room') ? '' : getComputedStyle(t).getPropertyValue('--tone').trim();
      return 'color-mix(in srgb, ' + (tone || 'var(--on-tint, var(--key))') + ' var(--on-mix, 22%), var(--on-base, var(--key)))';
    };
    // (A row drawn anew loses it.)
    if (p.glide.parentNode !== bar) { bar.insertBefore(p.glide, bar.firstChild); }
    p.glide.style.cssText = 'top:' + a.offsetTop + 'px;width:' + a.offsetWidth + 'px;height:' + a.offsetHeight + 'px;border-radius:' + getComputedStyle(a).borderRadius +
      ';translate:var(--slide-x) 0;--slide-x:' + (a.offsetLeft + (b ? (b.offsetLeft - a.offsetLeft) * share : 0)) + 'px;background:' +
      (b ? 'color-mix(in srgb, ' + fill(b) + ' ' + (share * 100).toFixed(1) + '%, ' + fill(a) + ')' : fill(a));
    bar.querySelectorAll('[role="tab"]').forEach(function (t) {
      t.style.setProperty('--lit', (t === a ? 100 - (b ? share * 100 : 0) : t === b ? share * 100 : 0).toFixed(1) + '%');
    });
  }

  // Let go: on to the neighbour on that side, or back to where it was (0).
  function letPageGo(way) {
    var p = paging, x = p.x, to = way ? p.tabs.list[p.tabs.at + way] : null, focus = document.activeElement;
    var look = p.live && [p.glide].concat(p.tabs.list).map(function (el) { var s = getComputedStyle(el); return { at: s.getPropertyValue('--slide-x'), backgroundColor: s.backgroundColor, color: s.color }; });
    if (to) {
      var out = p.rooms ? p.live && copySheet(p.panel, true) : p.live && p.live[0], next = p.beside[way];
      p.switching = true;
      if (p.rooms) { sheet.showTab(tabKey(to), !!p.live); } else { p.panel.shell.show(tabKey(to)); }
      p.switching = false;
      if (p.live) {
        [1, -1].forEach(function (w) { if (p.beside[w] && (p.rooms || w !== way)) { putAway(p, p.beside[w]); } });
        if (!p.rooms) { p.live = [next]; }
        p.beside = {};
        p.beside[-way] = out;
        x += way * p.wide;
      }
      // The keys go on from the tab now lit when what had them has gone.
      if (p.panel.contains(focus) && focus !== p.panel && (p.tabs.bar.contains(focus) || focus.closest('[inert]') || !focus.getClientRects().length)) { to.focus({ preventScroll: true }); }
    }
    if (!p.live || !x) { stopPaging(); return; }
    var ms = way ? 300 : 200, slides = function (el, from, end) {
      el.style.transform = end ? 'translateX(' + end + 'px)' : '';
      return el.animate([{ transform: 'translateX(' + from + 'px)' }, { transform: 'translateX(' + end + 'px)' }], { duration: ms, easing: 'cubic-bezier(.2, .8, .2, 1)' });
    };
    p.moves = p.live.map(function (el) { return slides(el, x, 0); });
    [1, -1].forEach(function (w) { if (p.beside[w]) { p.moves.push(slides(p.beside[w], x + w * p.wide, w * p.wide)); } });
    p.tabs = mainTabs(p.panel) || p.tabs;
    lightTabs(p, p.tabs.list[p.tabs.at], null, 0);
    [p.glide].concat(p.tabs.list).forEach(function (el, i) {
      var was = look[i], now = getComputedStyle(el);
      if (!was) { return; }
      p.moves.push(el.animate(i ? [{ color: was.color }, { color: now.color }] : [{ '--slide-x': was.at, backgroundColor: was.backgroundColor }, { '--slide-x': now.getPropertyValue('--slide-x'), backgroundColor: now.backgroundColor }],
        { duration: ms, easing: 'cubic-bezier(.2, .8, .2, 1)' }));
    });
    p.moves[0].onfinish = function () { if (paging === p) { stopPaging(); } };
  }

  function putAway(p, el) {
    if (p.rooms) { el.remove(); return; }
    el.classList.remove('beside');
    el.style.transform = '';
  }

  // At rest at once, on the tab the sheet is on: a tap elsewhere, a sheet going away, or the end of the slide.
  function stopPaging() {
    var p = paging;
    if (!p) { return; }
    paging = null;
    (p.moves || []).forEach(function (m) { m.cancel(); });
    if (p.live) {
      [p.beside[1], p.beside[-1]].forEach(function (el) { if (el) { putAway(p, el); } });
      p.live.forEach(function (el) { el.style.transform = ''; el.classList.remove('beside'); });
      p.panel.classList.remove('turning');
      p.glide.remove();
      p.tabs.bar.classList.remove('turning');
      p.tabs.bar.querySelectorAll('[role="tab"]').forEach(function (t) { t.style.removeProperty('--lit'); });
    }
    p.done();
  }

  // Resolves once nothing slides any more.
  function pagingOver() { return paging ? paging.over.then(pagingOver) : Promise.resolve(); }

  // iOS lets a page hold back a scroll only where such a listener stood before the finger came down.
  $('panel').addEventListener('touchmove', function () { }, { passive: false });
  $('panel').addEventListener('touchstart', function (e) {
    var panel = this, on = e.target, f = e.touches[0];
    if (e.touches.length !== 1 || !sheet || f.clientX < PAGE_EDGE || !pagedFrom(on, panel)) { return; }
    var mine = pageFinger = {}, held = null, x0 = f.clientX, y0 = f.clientY, id = f.identifier, last = x0, at = e.timeStamp, v = 0;
    var ours = function (e) { return [].filter.call(e.changedTouches, function (t) { return t.identifier === id; })[0]; };
    var leave = function () {
      if (pageFinger === mine) { pageFinger = null; }
      on.removeEventListener('touchmove', move);
      on.removeEventListener('touchend', end);
      on.removeEventListener('touchcancel', end);
    };
    function move(e) {
      var t = ours(e);
      if (held && paging !== held) { leave(); return; }
      if (e.touches.length > 1) { leave(); if (held) { letPageGo(0); } return; }
      if (!t) { return; }
      if (!held) {
        var x = Math.abs(t.clientX - x0), y = Math.abs(t.clientY - y0);
        // Which way it goes is decided once. Until then a scroll must not start when it leans sideways: once it has, iOS
        // won't hand the finger back. (A tap that trembles is left alone.)
        if (Math.max(x, y) < PAGE_LOCK) { if (x >= 6 && x > y && e.cancelable) { e.preventDefault(); } return; }
        if (x <= y * 1.2 || !e.cancelable || panel.classList.contains('dragging') || !startPaging(panel, t.clientX < x0 ? 1 : -1)) { leave(); return; }
        held = paging;
        // Its speed so far: the rest of a quick flick may come as one move, or none, while the tab beside is being drawn.
        v = (t.clientX - x0) / Math.max(1, e.timeStamp - at);
        x0 += t.clientX < x0 ? -PAGE_LOCK : PAGE_LOCK;
      } else if (e.timeStamp > at) { v = 0.7 * (t.clientX - last) / (e.timeStamp - at) + 0.3 * v; }
      e.preventDefault();
      last = t.clientX;
      at = e.timeStamp;
      try { pageBy(last - x0); } catch (err) { leave(); stopPaging(); throw err; }
    }
    function end(e) {
      if (!ours(e)) { return; }
      leave();
      if (!held || paging !== held) { return; }
      dropClick(panel);
      // A finger that stopped before letting go has no flick. A flick back the way it came takes it back.
      var speed = e.timeStamp - at > 90 ? 0 : v, dx = last - x0, x = held.x;
      var flick = Math.abs(speed) > PAGE_FLICK, way = flick ? (speed * dx > 0 ? (speed < 0 ? 1 : -1) : 0) : Math.abs(x) > held.wide / 3 ? (x < 0 ? 1 : -1) : 0;
      // Whatever goes wrong, the sheet is never left standing half way.
      try { letPageGo(e.type === 'touchend' && held.tabs.list[held.tabs.at + way] ? way : 0); } catch (err) { stopPaging(); throw err; }
    }
    // On what the finger touched, not on the sheet: an update may take it out of the sheet meanwhile, and what the finger
    // does is then told to it alone.
    on.addEventListener('touchmove', move, { passive: false });
    on.addEventListener('touchend', end);
    on.addEventListener('touchcancel', end);
  }, { passive: true });

  $('scrim').addEventListener('click', closeSheet);
  document.addEventListener('keydown', function (e) { if (e.key === 'Escape') { closeSheet(); } });

  // A slider. With a mouse it jumps to the pointer; with a finger it moves by how far the finger moves,
  // so it never jumps when you touch it, and a vertical swipe still scrolls the page. A tap jumps.
  function slide(el, current, toChange, target) {
    if (!el) { return; }
    var drag = null, lastSent = 0, timer = null, entry = null;
    function value(e) {
      var box = el.getBoundingClientRect();
      if (drag.touch && drag.moved) { return Math.max(0, Math.min(1, drag.from + (e.clientX - drag.x) / box.width)); }
      return Math.max(0, Math.min(1, (e.clientX - box.left) / box.width));
    }
    function push(v, last) {
      el.style.setProperty('--v', v);
      drag.v = v;
      var now = Date.now();
      clearTimeout(timer);
      if (last || now - lastSent >= SEND_EVERY_MS) {
        lastSent = now;
        var en = typeof target === 'function' ? target(toChange(v), last) : change(target, toChange(v), !last);
        if (entry) { entry.until = 0; }
        entry = last ? null : en;
        if (last) { release(en); }
      } else {
        timer = setTimeout(function () { if (drag) { push(drag.v, false); } }, SEND_EVERY_MS - (now - lastSent));
      }
    }
    el.addEventListener('pointerdown', function (e) {
      if (e.button > 0) { return; }
      drag = { id: e.pointerId, x: e.clientX, y: e.clientY, from: current(), touch: e.pointerType !== 'mouse', moved: false, v: current() };
      el.setPointerCapture(e.pointerId);
      el.classList.add('dragging');
      if (!drag.touch) { push(value(e), false); }
    });
    el.addEventListener('pointermove', function (e) {
      if (!drag || e.pointerId !== drag.id) { return; }
      if (drag.touch && !drag.moved) {
        if (Math.abs(e.clientX - drag.x) < 6) { return; }
        drag.moved = true;
        drag.x = e.clientX;
      }
      push(value(e), false);
    });
    function end(e, cancelled) {
      if (!drag || e.pointerId !== drag.id) { return; }
      var d = drag;
      clearTimeout(timer);
      if (!cancelled && d.touch && !d.moved) { push(value(e), true); }
      else if (!cancelled || d.moved) { push(d.v, true); }
      drag = null;
      el.classList.remove('dragging');
      render();
    }
    el.addEventListener('pointerup', function (e) { end(e, false); });
    el.addEventListener('pointercancel', function (e) { end(e, true); });
    el.addEventListener('keydown', function (e) {
      var step = { ArrowRight: 0.05, ArrowUp: 0.05, ArrowLeft: -0.05, ArrowDown: -0.05 }[e.key];
      if (step == null) { return; }
      e.preventDefault();
      var v = Math.max(0, Math.min(1, current() + step));
      el.style.setProperty('--v', v);
      release(typeof target === 'function' ? target(toChange(v), true) : change(target, toChange(v)));
    });
    el.dragging = function () { return !!drag; };
    // The sheet took the gesture over: forget the press without setting anything.
    el.letGo = function () {
      if (!drag || drag.moved) { return; }
      clearTimeout(timer);
      drag = null;
      el.classList.remove('dragging');
    };
  }

  function setSlider(el, v, text, off, spoken) {
    if (!el) { return; }
    if (!(el.dragging && el.dragging())) { el.style.setProperty('--v', Math.max(0, Math.min(1, v))); }
    el.querySelectorAll('.val').forEach(function (x) { if (x.textContent !== text) { x.textContent = text; } });
    el.setAttribute('aria-valuetext', spoken || text);
    el.classList.toggle('off', !!off);
  }

  function pct(b) { return Math.max(1, Math.round(b / 254 * 100)) + '%'; }

  // Puts one room's state into a card or the panel.
  function paint(el, t, up) {
    var s = summary(t.members);
    // Every bulb in the room cut at the wall: nothing in it can be switched, so the card goes quiet like an unreachable one,
    // and the last thing the bulbs said ("On, 57%") no longer counts.
    var cut = up && s.quiet;
    var lit = up && !cut && s.on > 0;
    var c = s.shades.length ? s.shades : [miredHex(s.warmth)];
    el.style.setProperty('--c', lit ? c[0] : 'var(--soft)');
    el.style.setProperty('--c2', lit ? (c[1] || c[0]) : 'var(--soft)');
    el.style.setProperty('--c3', lit ? (c[2] || c[1] || c[0]) : 'var(--soft)');
    el.style.setProperty('--glow', lit ? (0.3 + 0.5 * s.brightness / 254).toFixed(2) : '0');
    // The background is whatever the room is showing: every colour its bulbs give off, spread across it.
    var theme = lit ? pools(spread(c), 70) : 'none';
    if (el.themeKey !== theme) { el.themeKey = theme; el.style.setProperty('--theme', theme); }
    el.classList.toggle('lit', lit);
    el.classList.toggle('away', !up || cut);
    if (lit) { el.style.setProperty('--say', sayOn(c[0])); el.style.setProperty('--say-end', sayOn(c[c.length - 1])); }
    var now = showing(t);
    var named = now && scene(now) && s.on === s.total ? scene(now).name : '';
    // The state leads the row as a chip of its own, so every fact on the line is the same kind of thing. Lit, it is the
    // colour the room is showing, named; only a room partly on says how many bulbs are.
    var sub = !up ? tag('Can’t be reached right now', true)
      : cut ? (s.cut ? state('Switched off') : state('Out of reach') + tag('May still be on'))
      : s.on === 0 ? state('Off') + keptChip(t)
      // The whole home is told by how much of it is lit; its rooms seldom share a look.
      : t.kind === 'all' ? state(s.on + ' of ' + s.total + ' on', true) + (named ? colourChip(s, named) : '')
      : colourChip(s, named) + (s.on < s.total ? tag(s.on + ' of ' + s.total + ' on') : '');
    // A bulb the hub can't hear that was off is dark: say so plainly, not as an alarm. One that was lit
    // may still be shining, so it is only out of reach.
    if (up && !cut && s.silent > s.lost) { sub += tag((s.silent - s.lost) + ' switched off'); }
    if (up && !cut && s.lost) { sub += tag(s.lost + ' out of reach'); }
    if (up && !cut && t.kind === 'room' && following(t.name)) {
      // A silent sensor switches nothing, whatever the switch says.
      sub += !guest() && !autoHere(t.name).up ? tag('Can\'t tell', true) : (lit && offIn(t.name, true)) || AUTO;
    }
    setHtml(el.querySelector('.sub'), sub);
    var power = el.querySelector('.power');
    if (power) {
      power.classList.toggle('on', lit);
      power.setAttribute('aria-pressed', String(lit));
    }
    setSlider(el.querySelector('.slider.bri'), s.brightness / 254, s.on ? pct(s.brightness) : 'Off', !lit);
    var slot = el.querySelector('.bri-slot');
    if (slot) {
      slot.classList.toggle('open', lit);
      slot.inert = !lit;
    }
    setSlider(el.querySelector('.slider.warmth'), (s.warmth - s.warmMin) / Math.max(1, s.warmMax - s.warmMin), 'Warm', false, whiteName(s.warmth));
    // A dark room that keeps a scene for when it comes on shows it picked too: the tap took.
    var keptNow = up && !cut && s.on === 0 && !!now && keptScene(t) === now;
    el.querySelectorAll('[data-scene]').forEach(function (b) {
      var on = (lit || keptNow) && b.getAttribute('data-scene') === now;
      b.classList.toggle('picked', on);
      b.setAttribute('aria-pressed', String(on));
    });
    el.querySelectorAll('.mood').forEach(function (m) { m.classList.toggle('on-now', !!m.querySelector('.picked')); });
    el.querySelectorAll('.bulb').forEach(function (row) {
      var l = s.lights.filter(function (x) { return x.name === row.getAttribute('data-light'); })[0];
      if (!l) { return; }
      var sw = row.querySelector('.sw');
      var own = l.shade || miredHex(l.warmth || 370);
      ['--c', '--c2', '--c3'].forEach(function (v) { row.style.setProperty(v, own); });
      ['--say', '--say-end'].forEach(function (v) { row.style.setProperty(v, sayOn(own)); });
      var lon = !!l.on && l.online !== false;
      row.classList.toggle('on', lon);
      sw.classList.toggle('on', lon);
      sw.setAttribute('aria-checked', String(lon));
      var name = row.querySelector('.bname');
      var note = l.online !== false ? '' : l.on && !s.cut ? 'out of reach' : 'switched off';
      // Under the name: why a bulb can't be heard, or else how strong its way to the hub is.
      // Redrawn only when that changes, since this runs on every update.
      var bars = !note && l.signal ? l.signal : 0;
      var sub = note ? 'n' + note : bars ? 's' + bars + (l.via || '') : '';
      if (name.getAttribute('data-sub') !== sub) {
        name.setAttribute('data-sub', sub);
        var old = name.querySelector('small');
        if (old) { old.remove(); }
        if (sub) { name.insertAdjacentHTML('beforeend', note ? '<small>' + note + '</small>' : signalHtml(bars, l.via)); }
      }
      setSlider(row.querySelector('.slider'), (l.brightness || 1) / 254, lon ? pct(l.brightness || 254) : 'Off', !lon);
    });
    if (sheet && el === sheet.el) { paintAuto(el, t); }
  }

  // An open room's sheet says at once what its sensor says: who it sees, and whether it still answers.
  function paintLights() {
    if (sheet && sheet.el.querySelector('.auto')) { paint(sheet.el, sheet.target, house.link === 'CONNECTED'); }
  }

  function render() {
    if (!house || !access || opening || holding || batching) { return; }
    // The phone's two screens are drawn from the floor plan's file: until it is in (or could not be fetched, and the
    // phone gets the list instead) the placeholders stay, so the plan never drops in after the rest.
    if (NARROW.matches && !flat && !flatFailed) { return; }
    var link = house.link, up = link === 'CONNECTED';
    status(link);
    var list = targets();
    if (list.length > 1) { list = [home()].concat(list); }
    var key = JSON.stringify(list) + (speaker ? '|speaker' : '') + (sensor ? '|sensor' : '') +
      (laundry ? '|' + laundry.map(function (m) { return m.id; }).join(',') : '') + (paged() ? '|paged' : '');
    // Rebuilt only when the rooms change, never in the middle of a drag.
    var dragging = document.querySelector('.slider.dragging');
    if (key !== built && !dragging) { build(list); built = key; }
    var anyOn = false;
    cards.forEach(function (card) {
      anyOn = anyOn || summary(card.target.members).on > 0;
      paint(card.el, card.target, up);
    });
    paintSpeaker();
    paintLaundry();
    paintPlan();
    paintMenu();
    var k = sheet && sheet.target.kind;
    if (k === 'energy' || k === 'air' || k === 'sensor') {
      if (!cards.length || (k !== 'energy' && !sensorCard)) { closeSheet(); }
    } else if (k === 'machine') {
      // A machine's sheet takes each report in place; it closes only if its machine is no longer listed.
      if (!cards.length || !machine(sheet.target.id)) { closeSheet(); } else { paintMachine(); }
    } else if (sheet) {
      var still = list.filter(function (t) { return t.kind === sheet.target.kind && t.name === sheet.target.name; })[0];
      if (still && settable(still)) { paint(sheet.el, sheet.target, up); } else { closeSheet(); }
    }
    var all = $('alloff');
    // Shown only while any light is on: a tap puts the house dark, and with everything off it has nothing to do.
    // On the phone's two screens the whole home's power button beside the plan does this, and switches on as well.
    all.hidden = !up || !cards.length || !anyOn || upright;
    paintAllOff(all, anyOn);
    paintHomePower(up, anyOn);
    if (!cards.length) {
      $('rooms').innerHTML = link === 'CONNECTING' ? ghosts
        : link === 'NOT_SET_UP'
        ? '<div class="empty"><b>Not connected yet</b>The tunnel to the Pi at home isn’t set up, so the lights can’t be reached from here.</div>'
        : up ? '<div class="empty"><b>No lights yet</b>Pair a bulb in Zigbee2MQTT and it appears here.</div>'
        : '<div class="empty"><b>Waiting for home</b>The rooms appear once the Pi answers.</div>';
      built = '';
      energyCard = null;
      speakerCard = null;
      laundryCards = {};
      sensorCard = null;
      homeCard = null;
      planEl = null;
      pagerEl = null;
      washCard = null;
      upright = false;
      // The placeholders stand as two screens for someone who sees the whole house; a message is a plain page.
      setPaged(link === 'CONNECTING' && paged());
      placePager();
    }
  }

  // The line under the title only speaks up when something is wrong; connected needs no words.
  function status(link) {
    var p = $('phase');
    var since = house.linkSince ? new Date(house.linkSince).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }) : '';
    var say = {
      // With no rooms yet, the faint cards say it instead.
      CONNECTING: cards.length ? 'Connecting to home…' : '',
      UNREACHABLE: 'Can’t reach home since ' + since + '. The lights still work at home.',
      HOME_OFFLINE: 'The Pi answers, but Zigbee2MQTT on it isn’t running.',
      NOT_SET_UP: 'Not connected to home yet.'
    }[link] || '';
    $('say').innerHTML = say;
    var way = p.querySelector('.local');
    if (way) { way.remove(); }
    if (link === 'UNREACHABLE') { p.appendChild(localControls()); }
    p.hidden = !say;
    p.className = 'phase ' + (link === 'CONNECTING' ? 'wait' : link === 'NOT_SET_UP' ? '' : 'bad');
    $('field').classList.toggle('fail', link === 'UNREACHABLE' || link === 'HOME_OFFLINE');
  }

  function home() {
    return { kind: 'all', name: 'Whole home', members: house.lights.map(function (l) { return l.name; }) };
  }

  // All off is lit with what the house is giving off: every colour its lit bulbs show, pooled like a room's card, and
  // glowing as bright as they are. Its mark turns pale on a deep colour so the house stays readable.
  function paintAllOff(all, anyOn) {
    if (!anyOn) { return; }
    var s = summary(home().members);
    litLook(all, s.shades.length ? s.shades : [miredHex(s.warmth)], s.brightness);
  }

  // A round button filled with the light it stands for (All off, the phone's whole-home button, a room's icon on the
  // plan, the laundry square): every colour pooled like a room's card, glowing as bright as the bulbs are (0-254), and
  // its mark pale on a deep colour so it stays readable.
  function litLook(el, cs, brightness) {
    var key = cs.join() + brightness;
    if (el.litKey === key) { return; }
    el.litKey = key;
    el.style.setProperty('--c', cs[0]);
    el.style.setProperty('--theme', mixed(cs));
    el.style.setProperty('--glow', (0.3 + 0.7 * brightness / 254).toFixed(2));
    el.style.setProperty('--ink', inkOn(cs));
    el.style.setProperty('--g', glowHex(cs[0]));
    // Two colours: each end of the button shines in its own.
    el.classList.toggle('duo', cs.length === 2);
    if (cs.length === 2) { el.style.setProperty('--c2', cs[1]); el.style.setProperty('--g2', glowHex(cs[1])); }
  }

  // What to draw with on top of these colours of light: dark on a pale light, pale on a deep one.
  function inkOn(cs) {
    var lum = cs.map(function (c) {
      var v = rgb(c).map(function (x) { x /= 255; return x <= 0.04045 ? x / 12.92 : Math.pow((x + 0.055) / 1.055, 2.4); });
      return 0.2126 * v[0] + 0.7152 * v[1] + 0.0722 * v[2];
    }).reduce(function (a, b) { return a + b; }, 0) / cs.length;
    return lum < 0.28 ? '#FFF6F0' : '#1B1020';
  }

  // The phone's whole-home button, under the sensor's button beside the plan: lit with what the house gives off while any light
  // is on (a tap puts everything out, as All off does), plain glass while all is dark (a tap switches every light on).
  function paintHomePower(up, anyOn) {
    var b = $('homepower');
    if (!b) { return; }
    b.classList.toggle('on', up && anyOn);
    b.classList.toggle('shut', !up);
    document.querySelector('[data-home-sheet]').disabled = !settable(home());
    b.setAttribute('aria-label', anyOn ? 'Switch every light off' : 'Switch every light on');
    if (up && anyOn) { paintAllOff(b, true); }
  }

  // Scrolled down the list, All off steps aside below the screen's edge so it never covers a room's buttons; scrolling
  // back up, or reaching the top or the end (where the page leaves room for it), brings it back.
  var awayY = 0;
  $('page').addEventListener('scroll', function () {
    var pg = $('page'), y = pg.scrollTop, end = pg.scrollHeight - pg.clientHeight;
    var away = $('alloff').classList.contains('away');
    if (y < 40 || y > end - 40) { away = false; awayY = y; }
    else if (y - awayY > 12) { away = true; awayY = y; }
    else if (awayY - y > 12) { away = false; awayY = y; }
    else if (away ? y > awayY : y < awayY) { awayY = y; }
    $('alloff').classList.toggle('away', away);
  }, { passive: true });

  // Every light off at once. No undo: turning lights back on is a tap on their room.
  $('alloff').addEventListener('click', function () {
    change(home(), { on: false });
  });

  // The phone's two dots: a tap on one slides to its screen.
  Array.prototype.forEach.call($('dots').querySelectorAll('[data-screen]'), function (b) {
    b.addEventListener('click', function () { goTo(+b.getAttribute('data-screen')); });
  });

  // ── The round hold menu ──
  // Holding a finger on a room's button, or on the whole home's, opens a ring round it:
  // the five scenes that room is given most, each wedge looking like its light, and power at the bottom. Sliding onto a
  // wedge and letting go picks it in one movement; letting go in the middle leaves the ring open to tap. It is only a
  // short way: everything in it is in the room's sheet too, which a plain tap still opens.

  // Sizes in points: the ring's outer edge, the hole its middle disc sits in, the gap between wedges, how much the wedge
  // under the finger grows, and how far out each wedge's name or sign sits.
  var RING = 120, HOLE = 44, GAP = 3, GROW = 1.07, LABEL_AT = 82;
  // A hold is a finger kept down this long within this many points. Very short on purpose (the phone's own long press
  // is 500 ms): the ring is a quick-access panel for setting a room on the go. A slow tap can outlast it, so a finger that lifts in
  // the middle within TAP_UP of landing, having aimed at nothing, still counts as the button's own tap.
  var HOLD_FOR = 120, HOLD_SLOP = 10, TAP_UP = 280;
  // A ring pushed in from the screen's edge, or opened from a wide button, can open with a wedge already under the
  // finger. No wedge counts until the finger has been in the middle, or has moved this far from where it was then.
  var MEANT = 24;
  // How long the picked wedge stands out before the ring goes.
  var TOOK_FOR = 110;
  // The whole home's mark, as on All off: a house with a power sign.
  var HOLD_HOUSE = '<svg viewBox="6 8 88 84" aria-hidden="true"><mask id="holdmark" maskUnits="userSpaceOnUse" x="0" y="0" width="100" height="100">' +
    '<rect width="100" height="100" fill="#fff"/><path d="M41.5 56.5A13 13 0 1 0 58.5 56.5" fill="none" stroke="#000" stroke-width="8" stroke-linecap="round"/>' +
    '<path d="M50 50V65" fill="none" stroke="#000" stroke-width="8" stroke-linecap="round"/></mask>' +
    '<path mask="url(#holdmark)" d="M50 12L90 46H81V82Q81 88 75 88H25Q19 88 19 82V46H10Z" fill="currentColor" stroke="currentColor" stroke-width="5" stroke-linejoin="round"/></svg>';
  // The house's five most used scenes, the same in every ring: scene ids from the app's stream, which says them again
  // whenever a pick anywhere changes them.
  var mostUsed = [];
  // The one ring, built at its first use; a finger down on a button that has not yet become a hold; and until when a
  // click is the tail of a finger the ring already dealt with.
  var menu = null, pressed = null, quietUntil = 0;

  // The five scenes of every ring. A ring is muscle memory, so they sit in the scenes' own order, not by how often: a
  // wedge only changes when a scene enters or leaves the five. Until the app has said them, the page's favourites fill in.
  function fiveScenes() {
    var order = scenes.map(function (s) { return s.id; });
    var ids = mostUsed.filter(function (id) { return order.indexOf(id) >= 0; });
    FAVOURITES.concat(order).forEach(function (id) {
      if (ids.length < 5 && ids.indexOf(id) < 0 && order.indexOf(id) >= 0) { ids.push(id); }
    });
    return ids.slice(0, 5).sort(function (a, b) { return order.indexOf(a) - order.indexOf(b); });
  }

  // On the largest screens the whole page is drawn enlarged; a pointer's place is then in screen points, not the page's.
  function zoomNow() { return parseFloat(getComputedStyle(document.documentElement).zoom) || 1; }

  // A wedge's outline: the piece of the ring 30° either side of an angle (0 is up, clockwise), its straight sides
  // pulled in by half the gap so the gaps between wedges are as wide at the rim as at the hole.
  function wedgePath(mid, r0, r1, gap, ox, oy) {
    var at = function (r, side) {
      var a = (mid + side * 30) * Math.PI / 180 - side * Math.asin(gap / 2 / r);
      return (RING + r * Math.sin(a) - ox).toFixed(2) + ' ' + (RING - r * Math.cos(a) - oy).toFixed(2);
    };
    return 'M' + at(r0, -1) + 'L' + at(r1, -1) + 'A' + r1 + ' ' + r1 + ' 0 0 1 ' + at(r1, 1) +
      'L' + at(r0, 1) + 'A' + r0 + ' ' + r0 + ' 0 0 0 ' + at(r0, -1) + 'Z';
  }

  // The rectangle a wedge's button takes inside the ring.
  function wedgeBox(mid) {
    var xs = [], ys = [];
    for (var d = -30; d <= 30; d += 5) {
      var a = (mid + d) * Math.PI / 180;
      xs.push(RING + HOLE * Math.sin(a), RING + RING * Math.sin(a));
      ys.push(RING - HOLE * Math.cos(a), RING - RING * Math.cos(a));
    }
    var x = Math.floor(Math.min.apply(null, xs)), y = Math.floor(Math.min.apply(null, ys));
    return { x: x, y: y, w: Math.ceil(Math.max.apply(null, xs)) - x, h: Math.ceil(Math.max.apply(null, ys)) - y };
  }

  // The ring is one layer over the whole screen, hung on the page's root so it reaches the screen's edges, and kept for
  // every opening. Its wedges go round clockwise from the lower left: five scenes over the top, then power at the bottom.
  function buildMenu() {
    var layer = document.createElement('div');
    layer.className = 'holdmenu';
    var html = '<div class="hm-dim"></div><div class="hm-safe"></div><div class="hm-ring" role="menu">';
    for (var i = 0; i < 6; i++) {
      var mid = (240 + 60 * i) % 360, b = wedgeBox(mid), a = mid * Math.PI / 180;
      var shape = wedgePath(mid, HOLE, RING, GAP, b.x, b.y);
      html += '<button class="hm-w' + (i === 5 ? ' hm-power' : '') + '" type="button" role="menuitem" tabindex="-1" style="left:' + b.x + 'px;top:' + b.y +
        'px;width:' + b.w + 'px;height:' + b.h + 'px;transform-origin:' + (RING - b.x) + 'px ' + (RING - b.y) + 'px;clip-path:path(\'' + shape + '\')">' +
        // A band just inside the wedge's edge: it shows on the scene the room has on now.
        '<i class="hm-rim" style="clip-path:path(evenodd,\'' + shape + wedgePath(mid, HOLE + 3, RING - 3, GAP + 6, b.x, b.y) + '\')"></i>' +
        '<span class="hm-at" style="left:' + Math.round(RING + LABEL_AT * Math.sin(a) - b.x) + 'px;top:' + Math.round(RING - LABEL_AT * Math.cos(a) - b.y) + 'px">' +
        (i === 5 ? POWER : '<span class="hm-name"></span>') + '</span></button>';
    }
    layer.innerHTML = html + '<button class="hm-disc" type="button" role="menuitem" tabindex="-1"></button></div>';
    document.documentElement.appendChild(layer);
    var m = { el: layer, ring: layer.querySelector('.hm-ring'), safe: layer.querySelector('.hm-safe'), disc: layer.querySelector('.hm-disc'),
      items: [], open: false, pid: null, aim: -1 };
    Array.prototype.forEach.call(layer.querySelectorAll('.hm-w'), function (el, i) {
      m.items.push({ el: el, name: el.querySelector('.hm-name'), scene: null });
      // Enter or Space on a wedge arrives as a click no pointer made. Fingers and the mouse pick where they let go.
      el.addEventListener('click', function (e) { if (e.detail === 0 && m.open) { pickWedge(i); } });
      el.addEventListener('focus', function () { if (m.open) { setAim(i); } });
    });
    // The middle from the keyboard: Enter or Space on it.
    m.disc.addEventListener('click', function (e) { if (e.detail === 0 && m.open) { openFromMenu(); } });
    m.disc.addEventListener('focus', function () { if (m.open) { setAim(-1); } });
    // The ring left open: a press on a wedge picks it on letting go, a tap on the middle opens that room's sheet, or
    // the whole home's, and a press anywhere else closes the ring.
    layer.addEventListener('pointerdown', function (e) {
      e.preventDefault();
      // A first finger or the mouse's main button; a second finger beside one that is down is not heard. (A new first
      // finger also means the one followed before is gone, even if its lifting was never told.)
      if (!m.open || !e.isPrimary || e.button !== 0) { return; }
      m.pid = e.pointerId;
      m.byHold = false;
      m.ready = true;
      m.z = zoomNow();
      m.downMid = inMiddle(e);
      m.disc.classList.toggle('hm-press', m.downMid);
      try { layer.setPointerCapture(e.pointerId); } catch (err) {}
      follow(true);
      aimAt(e.clientX, e.clientY);
    });
    // A mouse shows which wedge it is over before it presses.
    layer.addEventListener('pointermove', function (e) {
      if (m.open && m.pid == null && e.pointerType === 'mouse') { m.ready = true; m.z = zoomNow(); aimAt(e.clientX, e.clientY); }
    });
    layer.addEventListener('contextmenu', function (e) { e.preventDefault(); });
    layer.addEventListener('selectstart', function (e) { e.preventDefault(); });
    return m;
  }

  // Makes an element open the ring when held. opts.target() gives what the ring sets right now (a room, the whole home
  // or one light; nothing when there is nothing to set) and opts.icon is the drawing for the ring's middle. A plain tap
  // stays the element's own. Safe to call again for the same element.
  function holdMenu(el, opts) {
    if (el.holdMenu) { return; }
    el.holdMenu = opts;
    // The class stops the page scrolling from this element and the phone selecting or calling out on a long press;
    // both must be settled before the finger lands.
    el.classList.add('holds');
    el.addEventListener('pointerdown', function (e) {
      if (!e.isPrimary || e.button !== 0 || pressed || (menu && menu.open)) { return; }
      pressed = { el: el, opts: opts, id: e.pointerId, x: e.clientX, y: e.clientY, nowX: e.clientX, nowY: e.clientY, at: e.timeStamp,
        box: el.getBoundingClientRect(), z: zoomNow(), timer: setTimeout(holdNow, HOLD_FOR) };
      follow(true);
      // Built while the finger waits, so the first opening grows as smoothly as every later one.
      if (!menu) { menu = buildMenu(); }
    });
    // A right click, or the keyboard's menu key, opens it too. A phone that sends this for a long press is left to the
    // hold above, which has already answered or been called off.
    el.addEventListener('keydown', function (e) { if (e.key === 'ContextMenu' || (e.key === 'F10' && e.shiftKey)) { el.menuKeyAt = performance.now(); } });
    el.addEventListener('contextmenu', function (e) {
      e.preventDefault();
      if (e.pointerType === 'touch' || e.pointerType === 'pen' || pressed || (menu && menu.open)) { return; }
      openMenu(el, opts, el.getBoundingClientRect(), e.button !== 2 || performance.now() - (el.menuKeyAt || -1e9) < 1000);
    });
    el.addEventListener('selectstart', function (e) { e.preventDefault(); });
  }

  // While a finger is being followed, its moves and its lifting are heard wherever they happen.
  function follow(on) {
    var f = on ? window.addEventListener : window.removeEventListener;
    f.call(window, 'pointermove', holdMove, true);
    f.call(window, 'pointerup', holdUp, true);
    f.call(window, 'pointercancel', holdCancel, true);
  }

  function dropHold() {
    clearTimeout(pressed.timer);
    pressed = null;
    follow(false);
  }

  // The finger stayed: the ring opens round the button as it stood when the finger landed (a pressed button may have
  // shrunk since), and from here the finger belongs to the ring wherever it goes.
  function holdNow() {
    var h = pressed;
    clearTimeout(h.timer);
    pressed = null;
    if (!openMenu(h.el, h.opts, h.box, false)) { follow(false); return; }
    menu.pid = h.id;
    menu.byHold = true;
    menu.downAt = h.at;
    menu.aimed = false;
    menu.from = { x: h.nowX, y: h.nowY };
    try { h.el.setPointerCapture(h.id); } catch (err) {}
    aimAt(h.nowX, h.nowY);
  }

  function holdMove(e) {
    if (pressed && e.pointerId === pressed.id) {
      pressed.nowX = e.clientX;
      pressed.nowY = e.clientY;
      var dx = e.clientX - pressed.x, dy = e.clientY - pressed.y;
      if (Math.sqrt(dx * dx + dy * dy) > HOLD_SLOP * pressed.z) { dropHold(); }
    } else if (menu && menu.open && e.pointerId === menu.pid) {
      aimAt(e.clientX, e.clientY);
    }
  }

  function holdUp(e) {
    // Up before the hold: a plain tap, and the element's own click goes ahead. On a slow phone the hold's timer can come
    // after the finger has already gone: a finger that was down for longer than any tap still opens the ring, so a hold
    // on the power button never switches the whole home.
    if (pressed && e.pointerId === pressed.id) {
      if (e.timeStamp - pressed.at < TAP_UP) { dropHold(); return; }
      holdNow();
    }
    var m = menu;
    if (!m || e.pointerId !== m.pid) { return; }
    // The click this lifting makes is the ring's business, never the button's underneath.
    quietUntil = performance.now() + 400;
    if (!m.open) { m.pid = null; follow(false); return; }
    aimAt(e.clientX, e.clientY);
    var first = m.byHold, mid = inMiddle(e), tapped = !first && m.downMid && mid;
    m.pid = null;
    m.byHold = false;
    m.downMid = false;
    m.disc.classList.remove('hm-press');
    follow(false);
    if (m.aim >= 0) { pickWedge(m.aim); }
    // A slow tap the ring caught: up in the middle soon after landing, never aimed anywhere. The ring goes and the
    // button does what a tap on it does.
    else if (first && (!m.ready || mid) && !m.aimed && e.timeStamp - m.downAt < TAP_UP) {
      var el = m.trigger;
      closeMenu();
      el.click();
    }
    // The holding finger lifted in the middle, or without having gone anywhere: the ring stays open to tap.
    else if (first && (!m.ready || mid)) { return; }
    // A tap on the middle of a ring left open: every setting of what the ring is for.
    else if (tapped) { openFromMenu(); }
    else { closeMenu(); }
  }

  function inMiddle(e) {
    var m = menu, dx = e.clientX / m.z - m.cx, dy = e.clientY / m.z - m.cy;
    return Math.sqrt(dx * dx + dy * dy) < HOLE;
  }

  // The middle of the ring: the sheet of the room the ring is for, or the whole home's.
  function openFromMenu() {
    var t = menu.target;
    closeMenu();
    if (t) { openSheet(t); }
  }

  // The phone took the finger away (a call, a system gesture): nothing is picked and nothing is left waiting.
  function holdCancel(e) {
    if (pressed && e.pointerId === pressed.id) { dropHold(); return; }
    if (!menu || e.pointerId !== menu.pid) { return; }
    menu.pid = null;
    menu.downMid = false;
    menu.disc.classList.remove('hm-press');
    follow(false);
    closeMenu();
  }

  // Which wedge a point is on: none in the middle, and none at all until the finger has shown it means it (MEANT
  // above). For the finger that opened the ring only the direction counts, however far it has slid: past the ring's
  // edge it still aims at the wedge it points to, so a quick flick picks, even
  // with the finger just outside the ring. Back in the middle it aims at nothing again. A tap or a mouse on a ring left open
  // must be on a wedge as drawn (grown, for the one it is on): a press anywhere else closes the ring.
  function aimAt(x, y) {
    var m = menu, dx = x / m.z - m.cx, dy = y / m.z - m.cy, d = Math.sqrt(dx * dx + dy * dy);
    if (!m.ready) {
      var fx = x - m.from.x, fy = y - m.from.y;
      if (d >= HOLE && Math.sqrt(fx * fx + fy * fy) <= MEANT * m.z) { return; }
      m.ready = true;
    }
    var i = -1;
    if (d >= HOLE) {
      var k = Math.floor((((Math.atan2(dx, -dy) * 180 / Math.PI - 210) % 360 + 360) % 360) / 60);
      if ((m.byHold || d <= RING * (k === m.aim ? GROW : 1)) && m.items[k].el.style.visibility !== 'hidden') { i = k; }
    }
    setAim(i);
  }

  function setAim(i) {
    var m = menu;
    if (m.aim === i) { return; }
    if (m.aim >= 0) { m.items[m.aim].el.classList.remove('hm-on'); }
    m.aim = i;
    if (i >= 0) { m.items[i].el.classList.add('hm-on'); m.aimed = true; }
    m.ring.classList.toggle('hm-aimed', i >= 0);
  }

  // Opens the ring round a button: centred on it, or as near as keeps the whole ring on the screen, clear of the
  // status bar and the home indicator. It grows out of the button either way.
  function openMenu(el, opts, box, keys) {
    var t = opts.target();
    if (!t || !settable(t) || !scenes.length || (menu && menu.open)) { return false; }
    var m = menu || (menu = buildMenu());
    clearTimeout(m.closing);
    var z = zoomNow(), safe = m.safe.getBoundingClientRect();
    var tx = (box.left + box.width / 2) / z, ty = (box.top + box.height / 2) / z;
    var fit = function (v, lo, hi) { return Math.round(hi - lo < 2 * RING ? (lo + hi) / 2 : Math.max(lo + RING, Math.min(hi - RING, v))); };
    m.cx = fit(tx, safe.left / z, safe.right / z);
    m.cy = fit(ty, safe.top / z, safe.bottom / z);
    m.ring.style.left = (m.cx - RING) + 'px';
    m.ring.style.top = (m.cy - RING) + 'px';
    m.ring.style.transformOrigin = (tx - m.cx + RING).toFixed(1) + 'px ' + (ty - m.cy + RING).toFixed(1) + 'px';
    m.ring.setAttribute('aria-label', t.name);
    m.ring.classList.remove('hm-aimed', 'hm-done');
    m.disc.innerHTML = opts.icon;
    m.disc.setAttribute('aria-label', t.name + ': every setting');
    m.disc.classList.remove('hm-press');
    m.downMid = false;
    var five = fiveScenes();
    m.items.forEach(function (it, i) {
      it.el.classList.remove('hm-on', 'hm-took');
      if (i === 5) { return; }
      var s = scene(five[i]) || null;
      it.scene = s;
      it.el.style.visibility = s ? '' : 'hidden';
      if (!s) { return; }
      it.el.style.background = sceneLook(s);
      it.el.setAttribute('aria-label', s.name);
      it.name.textContent = s.name;
    });
    m.opts = opts;
    m.trigger = el;
    m.z = z;
    m.aim = -1;
    m.pid = null;
    m.byHold = false;
    m.ready = false;
    m.from = { x: 0, y: 0 };
    m.open = true;
    paintMenu();
    // Read once so the ring starts small where it now stands, then grows.
    void m.ring.offsetWidth;
    m.el.classList.add('open');
    // Opened from the keyboard, the keyboard is in it: arrows go round, Enter picks, Escape leaves.
    if (keys) { m.items[0].el.focus(); }
    return true;
  }

  // What changes while the ring is up: which scene the room has on now, and whether power will switch it off (lit in
  // the room's own light, as its power button is) or on.
  function paintMenu() {
    var m = menu;
    if (!m || !(m.open || m.el.classList.contains('open'))) { return; }
    var t = m.opts.target();
    if (!t || !settable(t)) { closeMenu(); return; }
    m.target = t;
    var now = showing(t), s = summary(t.members), power = m.items[5].el;
    m.on = s.on > 0;
    m.items.forEach(function (it, i) {
      if (i === 5 || !it.scene) { return; }
      var is = m.on && it.scene.id === now;
      it.el.classList.toggle('hm-now', is);
      if (is) { it.el.setAttribute('aria-current', 'true'); } else { it.el.removeAttribute('aria-current'); }
    });
    power.classList.toggle('hm-lit', m.on);
    power.setAttribute('aria-label', m.on ? 'Switch off' : 'Switch on');
    if (!m.on) { return; }
    var cs = s.shades.length ? s.shades : [miredHex(s.warmth)];
    power.style.setProperty('--c', cs[0]);
    power.style.setProperty('--theme', mixed(cs));
    power.style.setProperty('--ink', inkOn(cs));
  }

  // The picked wedge stands out for a moment while the lights already change behind it, then the ring goes.
  function pickWedge(i) {
    var m = menu, it = m.items[i], t = m.target, on = m.on;
    setAim(i);
    it.el.classList.add('hm-took');
    m.ring.classList.add('hm-done');
    closeMenu(TOOK_FOR);
    if (it.scene) { setScene(t, it.scene.id); } else { change(t, { on: !on }); }
  }

  function closeMenu(after) {
    var m = menu;
    if (!m || !m.open) { return; }
    m.open = false;
    // A finger still down when the ring goes (Escape, a call coming in) is followed until it lifts, so that lifting
    // does not land on the button underneath.
    if (m.pid == null) { follow(false); }
    if (m.el.contains(document.activeElement)) { try { m.trigger.focus(); } catch (err) {} }
    if (after) { m.closing = setTimeout(function () { m.el.classList.remove('open'); }, after); }
    else { m.el.classList.remove('open'); }
  }

  // While the ring is up, and for a moment after a finger it followed has lifted, a click made by a pointer goes
  // nowhere: the ring has already acted on that finger, and the button under it must not act on it again. The
  // keyboard's own click (Enter on a wedge) goes through, but not one on the page under an open ring.
  window.addEventListener('click', function (e) {
    var up = menu && (menu.open || menu.el.classList.contains('open'));
    if (e.detail === 0 ? !up || menu.el.contains(e.target) : !up && performance.now() >= quietUntil) { return; }
    if (!up) { quietUntil = 0; }
    e.stopImmediatePropagation();
    e.preventDefault();
  }, true);

  window.addEventListener('keydown', function (e) {
    var m = menu;
    if (!m || !m.open) { return; }
    if (e.key === 'Escape' || e.key === 'Tab') { e.preventDefault(); e.stopPropagation(); closeMenu(); return; }
    var step = { ArrowRight: 1, ArrowDown: 1, ArrowLeft: -1, ArrowUp: -1 }[e.key];
    if (!step) { return; }
    e.preventDefault();
    // Round the wedges that are there, then the middle (every setting).
    var stops = m.items.filter(function (it) { return it.el.style.visibility !== 'hidden'; }).map(function (it) { return it.el; }).concat([m.disc]);
    var at = stops.indexOf(document.activeElement);
    stops[at < 0 ? (step > 0 ? 0 : stops.length - 2) : (at + step + stops.length) % stops.length].focus();
  }, true);

  // A scroll, a turned or resized screen, or the page going to the background takes the ring away, and a hold with it.
  function leaveMenu() {
    if (pressed) { dropHold(); }
    closeMenu();
  }
  window.addEventListener('scroll', leaveMenu, true);
  window.addEventListener('wheel', leaveMenu, { passive: true });
  window.addEventListener('resize', leaveMenu);
  window.addEventListener('pagehide', leaveMenu);
  document.addEventListener('visibilitychange', function () { if (document.hidden) { leaveMenu(); } });

  // Every room button and whole-home power button under an element gets the ring. Called whenever such buttons are
  // (re)built; a button that already has it is left alone.
  function attachHoldMenus(root) {
    Array.prototype.forEach.call((root || document).querySelectorAll(HOLD_ROOMS), function (b) {
      var name = b.getAttribute('data-room');
      // The middle of the ring shows the room's own picture, the one on its button.
      holdMenu(b, { icon: b.innerHTML, target: function () {
        var card = cards.filter(function (c) { return c.target.kind === 'room' && c.target.name === name; })[0];
        return card ? card.target : null;
      } });
    });
    Array.prototype.forEach.call((root || document).querySelectorAll(HOLD_HOME), function (b) {
      holdMenu(b, { icon: HOLD_HOUSE, target: function () { return house ? home() : null; } });
    });
  }
  // The buttons the ring hangs on: the round room buttons on the phone's plan and its whole-home power button. The
  // list of room cards (the page when the floor plan could not be fetched) keeps its plain taps.
  var HOLD_ROOMS = 'button.picon[data-room]';
  var HOLD_HOME = '[data-home-power], #homepower';
  attachHoldMenus(document);

  // Notifications: only the home-screen app can get them on an iPhone. Once allowed, the phone signs
  // up again on every open, so one that iOS quietly signed out comes back by itself.
  function standalone() {
    return window.navigator.standalone === true || window.matchMedia('(display-mode: standalone)').matches;
  }

  // Notifications can be asked for here: the home-screen app, with what a push needs.
  function pushable() {
    return standalone() && 'serviceWorker' in navigator && 'PushManager' in window && 'Notification' in window;
  }

  // Opened inside the launcher (the site shows each app full screen in a frame named "osmosis-app:<n>"), the page
  // looks like the home-screen app but can never be granted notifications: there it never asks.
  function framed() {
    if (document.documentElement.classList.contains('osmosis-framed')) { return true; }
    try { return /^osmosis-app:/.test(window.name) && window.top !== window.self; } catch (e) { return true; }
  }

  // "Not now" holds for a week, not only until the next open (this phone only).
  var LATER_KEY = 'home-control-push-later', WEEK = 7 * 24 * 3600 * 1000;
  function later() {
    try { return Date.now() - Number(localStorage.getItem(LATER_KEY) || 0) < WEEK; } catch (e) { return false; }
  }

  // Every phone and computer keeps the page that shows the way to the lights without internet, with or without
  // notifications. Asked for once the opening is over.
  function keepOfflinePage() {
    if (!('serviceWorker' in navigator)) { return; }
    setTimeout(function () { navigator.serviceWorker.register('/sw.js').catch(function () {}); }, 4000);
  }

  function setUpPush() {
    if (!pushable()) { return; }
    navigator.serviceWorker.register('/sw.js').then(function (reg) {
      if (Notification.permission === 'granted') { $('pushask').hidden = true; subscribe(reg).catch(function () {}); return; }
      if (framed() || later()) { $('pushask').hidden = true; return; }
      ask(Notification.permission === 'denied');
    }).catch(function () { $('pushask').hidden = true; });
  }

  // Whether this phone saw the whole house last time, so the ask can take its place before the cards, rather than
  // arrive a second later and shove every card down by its height.
  var WHOLE_KEY = 'home-control-whole-house';
  function rememberWhole(whole) {
    try { if (whole) { localStorage.setItem(WHOLE_KEY, '1'); } else { localStorage.removeItem(WHOLE_KEY); } } catch (e) {}
  }
  function remembersWhole() {
    try { return localStorage.getItem(WHOLE_KEY) === '1'; } catch (e) { return false; }
  }
  function askEarly() {
    if (!remembersWhole() || !pushable() || framed() || later()) { return; }
    if (Notification.permission === 'granted') { return; }
    ask(Notification.permission === 'denied');
  }

  // One slim line: the words, "Turn on" (hidden while notifications are off in Settings, where only Settings can turn
  // them on) and an x for "Not now". "Turn on" says "Turning on..." while iOS asks; a failed sign-up turns the words red.
  function ask(denied, failed) {
    var box = $('pushask'), on = $('pushon');
    $('pushsay').textContent = failed ? 'Notifications did not turn on'
      : denied ? 'Notifications are off for Home Control. Turn them on in Settings › Notifications › Home Control.'
      : 'Get a notification when the air needs a window opened.';
    box.classList.toggle('bad', !!failed);
    on.hidden = denied && !failed;
    on.disabled = false;
    on.textContent = failed ? 'Try again' : 'Turn on';
    box.hidden = false;
    $('pushlater').onclick = function () {
      box.hidden = true;
      try { localStorage.setItem(LATER_KEY, String(Date.now())); } catch (e) {}
    };
    on.onclick = function () {
      if (on.disabled) { return; }
      on.disabled = true;
      on.textContent = 'Turning on…';
      // Straight from the tap, or iOS refuses to ask.
      Notification.requestPermission().then(function (p) {
        if (p !== 'granted') { ask(p === 'denied'); return; }
        return navigator.serviceWorker.register('/sw.js').then(subscribe)
          .then(function () { box.hidden = true; }, function () { ask(false, true); });
      });
    };
  }

  function subscribe(reg) {
    return fetch('/api/push/key', { credentials: 'same-origin', cache: 'no-store' })
      .then(function (r) { return r.ok ? r.json() : Promise.reject(new Error('no key')); })
      .then(function (answer) {
        var key = bytes(answer.key);
        return reg.pushManager.getSubscription().then(function (sub) {
          // Signed up with another key (the server's was replaced): sign up again, or nothing arrives.
          if (sub && sub.options.applicationServerKey && !same(new Uint8Array(sub.options.applicationServerKey), key)) {
            return sub.unsubscribe().then(function () { return null; });
          }
          return sub;
        }).then(function (sub) {
          return sub || reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: key });
        });
      })
      .then(function (sub) { return post('/api/push/subscription', sub.toJSON()); });
  }

  function bytes(b64url) {
    var s = atob(b64url.replace(/-/g, '+').replace(/_/g, '/') + '==='.slice((b64url.length + 3) % 4));
    var out = new Uint8Array(s.length);
    for (var i = 0; i < s.length; i++) { out[i] = s.charCodeAt(i); }
    return out;
  }

  function same(a, b) {
    if (a.length !== b.length) { return false; }
    for (var i = 0; i < a.length; i++) { if (a[i] !== b[i]) { return false; } }
    return true;
  }

  // Where the page was scrolled to, kept for this visit: when iOS drops the app in the background and loads it again,
  // it opens where it was instead of back at the top. The faint cards take the place at once, the real ones as they are
  // built, until the first touch or a few seconds have passed.
  var SCROLL_KEY = 'page-scroll', keptScroll = 0, scrollSave = 0;
  try { keptScroll = +sessionStorage.getItem(SCROLL_KEY) || 0; } catch (e) {}
  if (keptScroll) { $('page').scrollTop = keptScroll; }
  var dropKept = function () { keptScroll = 0; };
  $('page').addEventListener('touchstart', dropKept, { passive: true, once: true });
  $('page').addEventListener('wheel', dropKept, { passive: true, once: true });
  setTimeout(dropKept, 5000);
  $('page').addEventListener('scroll', function () {
    if (scrollSave) { return; }
    scrollSave = requestAnimationFrame(function () {
      scrollSave = 0;
      try { sessionStorage.setItem(SCROLL_KEY, String(Math.round($('page').scrollTop))); } catch (e) {}
    });
  }, { passive: true });

  // The scenes first, so the cards can show them; the house follows on the live stream. Not read: ask again (5 s,
  // then up to every minute), or the cards and sheets go without their scenes until the app is opened again.
  // ── The last picture of the house, kept on the phone ──
  // As the home-screen app the page keeps what the live stream last said, who this is, the scenes, the energy and where
  // the sensor stands (osmosisSnap, the fleet's shared store), and draws that at once on the next open instead of
  // waiting for the stream. The lights, the people and the air may have changed since, so it shows faded and can't be
  // tapped until the fresh stream has spoken and the opening has played; then the fresh news is drawn in place.
  var snap = window.osmosisSnap || null;
  var KEPT_FOR = 3 * 864e5;
  var STREAM_ORDER = ['house', 'used', 'speaker', 'laundry', 'homeair', 'sensor', 'sensors', 'reflex', 'follow', 'where', 'air', 'lefton', 'brightest', 'daylight'];
  var lastSaid = {}, keepSoon = 0, keptScenes = null, wholeStarted = false;
  var holding = false, batching = false, replaying = false, heldQ = [], meReady = false, freshIn = false, freshTimer = 0;
  var mapIn = null;

  function keepLater() {
    if (!snap || holding) { return; }
    clearTimeout(keepSoon);
    keepSoon = setTimeout(keepNow, 1000);
  }
  function keepNow() {
    clearTimeout(keepSoon);
    if (!holding && lastSaid.house) { keepAs('stream', JSON.stringify(lastSaid)); }
  }
  // Nothing is kept again once this visitor was found signed out or shut out, until the page starts over.
  var keptGone = false;
  function keepAs(name, text) {
    if (snap && !keptGone) { snap.keep(name, text); }
  }
  function keptJson(name) {
    try { return JSON.parse(snap.get(name, KEPT_FOR) || 'null'); } catch (e) { return null; }
  }

  function drawKept() {
    if (!snap) { return; }
    var me = keptJson('me'), stream = keptJson('stream');
    // On a shared phone it may be another person's: nothing of theirs is drawn, or stays.
    if (me && (!whose || me.whose !== whose)) { snap.forget(); return; }
    if (!me || !stream || !stream.house) { return; }
    access = { whole: !!me.whole, kept: true };
    keptScenes = snap.get('scenes', KEPT_FOR);
    try { if (keptScenes) { scenes = JSON.parse(keptScenes); } } catch (e) { keptScenes = null; }
    setGuest(!access.whole);
    if (access.whole) {
      energy = keptJson('energy');
      placement = keptJson('placement');
    } else {
      $('pushask').hidden = true;
    }
    replaying = true;
    STREAM_ORDER.forEach(function (name) {
      if (stream[name] == null) { return; }
      try { HEARD[name](JSON.parse(stream[name])); lastSaid[name] = stream[name]; } catch (e) { /* drawn without it */ }
    });
    replaying = false;
    document.documentElement.classList.add('kept');
    opening = false;
    render();
    holding = true;
    // The opening waits for the floor plan's map too, so it never pops in mid-move (at most 1.8 s, the opening's own cap).
    try { window.osmosisStartHold = new Promise(function (r) { mapIn = r; }); } catch (e) {}
    loadFlat();
    if (access.whole) { startWholeHouse(); }
  }

  // Fresh news while the kept picture shows waits in line; the stream's opening has all arrived once the daylight plan
  // (a guest's: the follow switches) is in, as when the page opens without one.
  function holdNews(name, e) {
    heldQ.push([name, e]);
    if (name === 'daylight' || name === 'follow') { freshIn = true; letFreshIn(); }
    if (name === 'house' && !freshTimer) { freshTimer = setTimeout(function () { freshIn = true; letFreshIn(); }, 400); }
  }
  // The fresh state goes in the moment it is all here, even while the opening still plays: the cards are updated in
  // place, so nothing the opening moves is replaced. Waiting for the opening to finish first kept the faded picture up
  // for half a second after the real one had arrived.
  function letFreshIn() {
    if (!holding || !freshIn || !meReady) { return; }
    clearTimeout(freshTimer);
    holding = false;
    var q = heldQ;
    heldQ = [];
    batching = true;
    q.forEach(function (p) { hear(p[0], p[1]); });
    batching = false;
    render();
    paintEnergyCard();
    paintMapSensor();
    document.documentElement.classList.remove('kept');
    keepNow();
  }
  // Signed out or no longer allowed: nothing kept stays on the phone or on the screen.
  function forgetKept() {
    keptGone = true;
    if (snap) { snap.forget(); }
    if (!holding) { return; }
    holding = false;
    heldQ = [];
    document.documentElement.classList.remove('kept');
    house = null;
    cards = [];
    built = '';
    $('rooms').innerHTML = '';
    pagerEl = null;
    setPaged(false);
    $('alloff').hidden = true;
  }

  function loadScenes(wait) {
    (early('scenes') || fetch('/api/scenes', { credentials: 'same-origin' }))
      .then(function (r) { return r.ok ? r.json() : Promise.reject(new Error('scenes ' + r.status)); })
      .then(function (list) {
        var text = JSON.stringify(list);
        keepAs('scenes', text);
        scenes = list;
        // The same as the kept list the page was drawn with: the cards stay as they are.
        if (text === keptScenes) { return; }
        built = '';
        render();
      })
      .catch(function () { setTimeout(function () { loadScenes(Math.min(wait * 2, 60000)); }, wait); });
  }
  drawKept();
  loadScenes(5000);
  askEarly();
  connect();
  loadAccess();
  keepOfflinePage();

  // Everything past the lights, once the login service has said this person may see the whole house.
  function startWholeHouse() {
    if (wholeStarted) { return; }
    wholeStarted = true;
    rememberWhole(true);
    setUpPush();
    loadEnergy();
    setInterval(loadEnergy, 60000);
    loadPlacement();
    setInterval(loadPlacement, 60000);
    // The lights' history and the sensors, once the page is idle, so their sheets open with everything in place.
    (window.requestIdleCallback || function (f) { return setTimeout(f, 1500); })(function () { loadLog(); firstSensors(); });
  }
})();
