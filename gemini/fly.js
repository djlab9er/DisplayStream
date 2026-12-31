/*
 * The launcher's moving title: GEMINI over a sunset, above a neon checkerboard floor flying towards you, in the style of
 * arcade games that faked 3D. Same picture as the phone app's still version (RetroFloor.kt, Retro.kt).
 * pgFly.go(seconds) flies for that long, then holds still; it also rests while the page is hidden.
 */
(function () {
  'use strict';
  var cv = document.getElementById('sky');
  var g = cv && cv.getContext && cv.getContext('2d');
  window.pgFly = { go: function () {} };
  if (!g) return;
  var W = 300, H = 60, TOP = 140, CX = 150; // the floor is worked out small and shown at double size: cheaper, and chunkier like the arcade
  var floor = document.createElement('canvas'); floor.width = W; floor.height = H;
  var f = floor.getContext('2d'), img = f.createImageData(W, H), px = new Uint32Array(img.data.buffer);
  var NAME = window.PGEM_LIVE ? 'LIVE' : 'GEMINI';
  var SPEED = 4, TILE = 57, DEPTH = 1.5, REPEAT = 21;
  var ORBS = [[3, -190, 0], [10, 210, 1], [16, -320, 1], [19, 300, 0]];
  function mix(a, b, t) { return [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t]; }
  function pack(c, l) { return (255 << 24 | (c[2] * l & 255) << 16 | (c[1] * l & 255) << 8 | (c[0] * l & 255)) >>> 0; }
  var rows = [];
  for (var y = 0; y < H; y++) {
    var far = H / (y + 0.5), haze = Math.min(1, Math.max(0, (far - 1.5) / 9)), light = 0.55 + 0.45 * Math.min(1, Math.max(0, 1 - (far - 1) / 6));
    rows.push({ far: far, a: pack(mix([224, 64, 143], [122, 42, 120], haze), light), b: pack(mix([36, 16, 74], [122, 42, 120], haze), light) });
  }

  // The parts that never move are painted once.
  var still = document.createElement('canvas'); still.width = 600; still.height = TOP + 2;
  (function (s) {
    var r = 76, sun = s.createLinearGradient(0, TOP - r, 0, TOP);
    sun.addColorStop(0, '#ffe45c'); sun.addColorStop(1, '#ff3ea5');
    s.fillStyle = sun; s.beginPath(); s.arc(300, TOP, r, Math.PI, 0); s.fill();
    s.fillStyle = '#000';
    for (var y = TOP - 40, band = 3; y < TOP; y += band + 9, band += 2.2) s.fillRect(300 - r, y, r * 2, band);
    s.fillStyle = '#3ef0ff'; s.fillRect(0, TOP - 1, 600, 3);
    s.font = '700 84px ui-monospace, "Roboto Mono", "Droid Sans Mono", monospace'; s.textAlign = 'center';
    if ('letterSpacing' in s) s.letterSpacing = '8px';
    s.lineJoin = 'round'; s.shadowColor = '#3ef0ff'; s.shadowBlur = 16; s.strokeStyle = '#9b5cff'; s.lineWidth = 8;
    s.strokeText(NAME, 304, 84); s.shadowBlur = 0;
    var chrome = s.createLinearGradient(0, 20, 0, 88);
    chrome.addColorStop(0, '#fff'); chrome.addColorStop(0.45, '#3ef0ff'); chrome.addColorStop(0.55, '#2a6bff'); chrome.addColorStop(1, '#fff');
    s.fillStyle = chrome; s.fillText(NAME, 304, 84);
  })(still.getContext('2d'));

  function draw(travel) {
    for (var y = 0; y < H; y++) {
      var r = rows[y], row = Math.floor(travel + r.far * DEPTH);
      for (var x = 0, i = y * W; x < W; x++, i++) px[i] = (row + Math.floor((x + 0.5 - CX) * r.far / TILE + 0.5)) & 1 ? r.b : r.a;
    }
    f.putImageData(img, 0, 0);
    g.fillStyle = '#000'; g.fillRect(0, 0, 600, 260);
    g.imageSmoothingEnabled = false;
    g.drawImage(floor, 0, 0, W, H, 0, TOP, 600, 260 - TOP);
    var seen = ORBS.map(function (o) {
      var far = (((o[0] - travel) % REPEAT + REPEAT) % REPEAT) / DEPTH;
      return { far: far, side: o[1], kind: o[2] };
    }).filter(function (o) { return o.far > 0.72 && o.far < 11; }).sort(function (a, b) { return b.far - a.far; });
    seen.forEach(function (o) {
      var r = 30 / o.far, x = 300 + o.side / o.far, ground = TOP + 120 / o.far, y = ground - 80 / o.far;
      g.globalAlpha = Math.min(1, (11 - o.far) / 4);
      g.fillStyle = 'rgba(0,0,0,.6)'; g.beginPath(); g.ellipse(x, ground, r * 1.2, r * 0.28, 0, 0, 7); g.fill();
      var c = g.createRadialGradient(x - r * 0.35, y - r * 0.4, 0, x - r * 0.35, y - r * 0.4, r * 1.5);
      c.addColorStop(0, o.kind ? '#ffe45c' : '#3ef0ff'); c.addColorStop(1, o.kind ? '#ffa43b' : '#9b5cff');
      g.fillStyle = c; g.beginPath(); g.arc(x, y, r, 0, 7); g.fill();
    });
    g.globalAlpha = 1;
    g.drawImage(still, 0, 0);
  }

  var travel = 8.8, until = 0, last = 0, busy = false;
  var calm = window.matchMedia && matchMedia('(prefers-reduced-motion: reduce)').matches;
  function frame(now) {
    if (now > until || document.hidden) { busy = false; return; }
    requestAnimationFrame(frame);
    if (now - last < 30) return; // about 30 frames a second is plenty and saves battery
    // Never near a whole tile per frame, or the floor would seem to run backwards.
    travel += Math.min((now - last) / 1000 * SPEED, 0.45); last = now;
    draw(travel);
  }
  function run() { if (!busy && !calm && !document.hidden) { busy = true; last = performance.now(); requestAnimationFrame(frame); } }
  window.pgFly.go = function (sec) { until = performance.now() + sec * 1000; run(); };
  document.addEventListener('visibilitychange', function () { if (performance.now() < until) run(); });
  draw(travel);
})();
