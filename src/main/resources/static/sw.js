// Home Control's notifications. The server encrypts each one for this phone; the phone's push service wakes this
// worker, which draws it. iOS cancels the subscription of an app that receives a push without showing one, so every
// push shows a notification. Silent: an alert about the air must not wake anyone at night.
self.addEventListener('install', function () { self.skipWaiting(); });
// An older version kept a copy of the page here; drop it, so every open is current.
self.addEventListener('activate', function (event) {
  event.waitUntil(caches.delete('page').then(function () { return self.clients.claim(); }));
});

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
        return open[i].focus();
      }
    }
    return self.clients.openWindow(url);
  }));
});
