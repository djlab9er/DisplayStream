/* Only receives a video from Android's Share menu and hands it to the page. Caches nothing else. */
self.addEventListener('install', function () { self.skipWaiting(); });
self.addEventListener('activate', function (e) { e.waitUntil(self.clients.claim()); });
self.addEventListener('fetch', function (event) {
  if (event.request.method !== 'POST' || !/\/shots\/receive$/.test(new URL(event.request.url).pathname)) return;
  event.respondWith((async function () {
    try {
      var f = (await event.request.formData()).get('video');
      await caches.delete('lens-shots-inbox');
      var c = await caches.open('lens-shots-inbox');
      await c.put('video', new Response(f, { headers: { 'Content-Type': f.type || 'video/mp4', 'X-Name': encodeURIComponent(f.name || 'recording.mp4') } }));
    } catch (e) { /* the page says that nothing arrived */ }
    return Response.redirect(new URL('./?shared=1', self.registration.scope).href, 303);
  })());
});
