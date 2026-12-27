// Network first, so your edits show up at once; the cached copy is used when the server is off.
// Add new files to SHELL and change the version number when you remove some.
const CACHE = 'pwa-starter-v1';
const SHELL = ['./', 'index.html', 'app.js', 'manifest.webmanifest', 'icon-192.png', 'icon-512.png'];
const SHELL_URLS = new Set(SHELL.map(path => new URL(path, self.location).href));

self.addEventListener('install', event => {
  event.waitUntil(caches.open(CACHE).then(cache => cache.addAll(SHELL)).then(() => self.skipWaiting()));
});

self.addEventListener('activate', event => {
  event.waitUntil(caches.keys()
    .then(keys => Promise.all(keys.filter(k => k.startsWith('pwa-starter-') && k !== CACHE).map(k => caches.delete(k))))
    .then(() => self.clients.claim()));
});

self.addEventListener('fetch', event => {
  const url = event.request.url.split('?')[0];
  if (event.request.method !== 'GET' || !SHELL_URLS.has(url)) return;
  event.respondWith(fetch(event.request)
    .then(response => {
      if (response.ok) {
        const copy = response.clone();
        event.waitUntil(caches.open(CACHE).then(cache => cache.put(url, copy)));
      }
      return response;
    })
    .catch(() => caches.match(url)));
});
