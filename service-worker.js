/* Pulse Life OS — Service Worker (Network-first shell, never caches GAS API) */
const CACHE = 'pulse-shell-v3.2.0';
const SHELL = ['./', './index.html', './manifest.json', './icon.png'];

self.addEventListener('install', function (e) {
  self.skipWaiting();
  e.waitUntil(
    caches.open(CACHE).then(function (c) {
      return Promise.all(
        SHELL.map(function (url) {
          return c.add(url).catch(function () {});
        })
      );
    })
  );
});

self.addEventListener('activate', function (e) {
  e.waitUntil(
    caches.keys().then(function (keys) {
      return Promise.all(
        keys.filter(function (k) { return k !== CACHE; })
          .map(function (k) { return caches.delete(k); })
      );
    }).then(function () { return self.clients.claim(); })
  );
});

self.addEventListener('fetch', function (e) {
  if (e.request.method !== 'GET') return;
  const url = e.request.url || '';
  if (url.indexOf('script.google.com') !== -1 || url.indexOf('script.googleusercontent.com') !== -1) {
    return;
  }
  e.respondWith(
    fetch(e.request)
      .then(function (resp) {
        if (resp && resp.status === 200 && url.indexOf(self.location.origin) === 0) {
          const clone = resp.clone();
          caches.open(CACHE).then(function (c) { c.put(e.request, clone); }).catch(function () {});
        }
        return resp;
      })
      .catch(function () {
        return caches.match(e.request).then(function (hit) {
          return hit || caches.match('./index.html');
        });
      })
  );
});
