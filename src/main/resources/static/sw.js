// Home Control's notifications, and what it shows when it can't be opened. The server encrypts each notification for
// this phone; the phone's push service wakes this worker, which draws it. iOS cancels the subscription of an app that
// receives a push without showing one, so every push shows a notification. Silent: an alert about the air must not wake
// anyone at night.

// The page with the way to the lights without internet, kept on the phone. Its name carries what the page holds (the
// build fills it in), so a changed page is fetched anew.
var KEPT = 'offline-@OFFLINE_PAGE@', OFFLINE = '/offline.html';
// How long opening the app may take before the phone counts as cut off. The page kept goes on trying by itself.
var PATIENCE = 5000;

function keep() {
  return fetch(OFFLINE, { cache: 'reload' }).then(function (r) {
    // Only the page itself: never a sign-in page or an error in its place.
    if (!r.ok || r.redirected) { return; }
    return caches.open(KEPT).then(function (c) { return c.put(OFFLINE, r); });
  }).catch(function () {});
}

self.addEventListener('install', function (event) {
  self.skipWaiting();
  event.waitUntil(keep());
});
self.addEventListener('activate', function (event) {
  event.waitUntil(caches.keys().then(function (names) {
    return Promise.all(names.filter(function (n) { return n !== KEPT; }).map(function (n) { return caches.delete(n); }));
  }).then(function () {
    // The page is asked for while this worker is still starting, so the worker doesn't hold up an opening.
    if (self.registration.navigationPreload) { return self.registration.navigationPreload.enable(); }
  }).then(function () { return self.clients.claim(); }));
});

// Every open still gets the page fresh from the server; the kept one only stands in when nothing comes.
self.addEventListener('fetch', function (event) {
  if (event.request.mode === 'navigate' && event.request.method === 'GET') { event.respondWith(load(event)); }
});

function load(event) {
  var page = Promise.resolve(event.preloadResponse).then(function (r) { return r || fetch(event.request); });
  var late = new Promise(function (done) { setTimeout(done, PATIENCE); });
  return Promise.race([page, late]).catch(function () {}).then(function (r) {
    var kept = caches.match(OFFLINE);
    // The site's front door answering for a server that is gone (502 and up) is no page either.
    if (!r || r.status >= 502) { return kept.then(function (k) { return k || page; }); }
    event.waitUntil(kept.then(function (k) { return k || keep(); }));
    return r;
  });
}

self.addEventListener('push', function (event) {
  var m = {};
  try { m = event.data ? event.data.json() : {}; } catch (e) { m = { body: event.data ? event.data.text() : '' }; }
  event.waitUntil(self.registration.showNotification(m.title || 'Home Control', {
    body: m.body || '',
    // A newer alert of the same kind replaces the one before.
    tag: m.tag || undefined,
    icon: '/icon-192.png',
    silent: true,
    data: { url: m.url || '/' }
  }));
});

// A tap opens the app, or brings it forward if it is already open.
self.addEventListener('notificationclick', function (event) {
  event.notification.close();
  var url = new URL((event.notification.data && event.notification.data.url) || '/', self.location.origin).href;
  event.waitUntil(self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then(function (open) {
    for (var i = 0; i < open.length; i++) {
      if ('focus' in open[i]) {
        // The app is already open: tell it what the notification was for (the question opens its answers).
        if (url.indexOf('ask=where') >= 0) { open[i].postMessage({ open: 'ask' }); }
        if (url.indexOf('ask=calibrate') >= 0) { open[i].postMessage({ open: 'calibrate' }); }
        return open[i].focus();
      }
    }
    return self.clients.openWindow(url);
  }));
});
