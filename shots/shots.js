/*
 * Lens Shots: finds the moments in a Meta display recording where the lens changed and turns them into screenshots.
 * Everything happens in this browser; the video is never uploaded.
 */
(function () {
  'use strict';
  var $ = function (i) { return document.getElementById(i); };
  var video = $('video'), view = $('view');
  // Where the 600x600 lens sits in a display recording (measured on 976x1296 clips; share of width and height), plus a little margin.
  var LENS = { x: 0.205, y: 0.395, w: 0.590, h: 0.445 };
  var MAX_SHOTS = 12, SAMPLES = 150;
  var SAME = 5; // colour steps of difference below which two moments count as the same screen
  var shots = [], job = 0, name = 'recording', url = null;

  function status(t) { $('status').textContent = t; }
  function area(full) {
    var W = video.videoWidth, H = video.videoHeight;
    // Only display recordings have the lens in this place: they are upright, about 3:4.
    if (full || W / H < 0.7 || W / H > 0.8) return { x: 0, y: 0, w: W, h: H };
    return { x: LENS.x * W, y: LENS.y * H, w: LENS.w * W, h: LENS.h * H };
  }
  function seek(t) {
    return new Promise(function (ok, no) {
      t = Math.max(0, Math.min(t, video.duration - 0.04));
      if (Math.abs(video.currentTime - t) < 0.005 && video.readyState >= 2) { ok(); return; }
      var k = setTimeout(function () { off(); no(new Error('the video stopped responding')); }, 8000);
      function off() { clearTimeout(k); video.removeEventListener('seeked', done); }
      function done() { off(); ok(); }
      video.addEventListener('seeked', done);
      video.currentTime = t;
    });
  }
  function paint(canvas, full) {
    var a = area(full);
    canvas.width = Math.round(a.w); canvas.height = Math.round(a.h);
    canvas.getContext('2d').drawImage(video, a.x, a.y, a.w, a.h, 0, 0, canvas.width, canvas.height);
  }

  // ----- Finding the moments -----
  var tiny = document.createElement('canvas'); tiny.width = tiny.height = 48;
  var tg = tiny.getContext('2d', { willReadFrequently: true });
  // Shrunk in two steps, so fine patterns (curtains, wood) average out instead of flickering with every head movement.
  var mid = document.createElement('canvas'); mid.width = mid.height = 192;
  var mg = mid.getContext('2d');
  mg.imageSmoothingQuality = tg.imageSmoothingQuality = 'high';
  function look() {
    var a = area(false);
    mg.drawImage(video, a.x, a.y, a.w, a.h, 0, 0, 192, 192);
    tg.drawImage(mid, 0, 0, 48, 48);
    var d = tg.getImageData(0, 0, 48, 48).data, out = new Float32Array(48 * 48 * 3), n = 0;
    for (var i = 0; i < d.length; i += 4) { out[n++] = d[i]; out[n++] = d[i + 1]; out[n++] = d[i + 2]; }
    return out;
  }
  function apart(a, b) { var s = 0; for (var i = 0; i < a.length; i++) s += Math.abs(a[i] - b[i]); return s / a.length; }

  /** Difference between two moments once a small head movement (the whole picture shifting) is taken out. */
  function changed(a, b) {
    var least = Infinity, N = 48, R = 6;
    for (var dy = -R; dy <= R; dy++) for (var dx = -R; dx <= R; dx++) {
      var s = 0, n = 0;
      for (var y = R; y < N - R; y++) for (var x = R; x < N - R; x++) {
        var i = (y * N + x) * 3, j = ((y + dy) * N + x + dx) * 3;
        s += Math.abs(a[i] - b[j]) + Math.abs(a[i + 1] - b[j + 1]) + Math.abs(a[i + 2] - b[j + 2]); n += 3;
      }
      if (s / n < least) least = s / n;
    }
    return least;
  }

  /**
   * Picks the moments that differ most from each other: start with the calmest one, then keep adding whichever is least
   * like anything picked so far. Every distinct screen gets in before any near-duplicate; moments in the middle of a
   * change (fading screens) count for less. frames: [{t, px}] in order.
   */
  async function choose(frames, me) {
    var n = frames.length, rush = frames.map(function (f, i) {
      return Math.max(i ? apart(frames[i - 1].px, f.px) : 0, i < n - 1 ? apart(f.px, frames[i + 1].px) : 0);
    });
    var gap = frames.map(function () { return Infinity; }), picks = [], next = rush.indexOf(Math.min.apply(null, rush));
    while (next >= 0 && picks.length < MAX_SHOTS) {
      picks.push(frames[next]);
      var best = SAME; var p = frames[next]; next = -1;
      for (var i = 0; i < n; i++) {
        if (Math.abs(frames[i].t - p.t) < 0.35) gap[i] = 0;
        if (gap[i] > SAME) gap[i] = Math.min(gap[i], changed(p.px, frames[i].px));
        var worth = gap[i] - 0.7 * rush[i];
        if (gap[i] > SAME && worth > best) { best = worth; next = i; }
      }
      await new Promise(function (r) { setTimeout(r); }); // let the page breathe
      if (me !== job) return [];
    }
    return picks.map(function (f) { return f.t; }).sort(function (a, b) { return a - b; });
  }

  function load(file) {
    var me = ++job;
    shots = []; draw();
    name = (file.name || 'recording').replace(/\.[^.]+$/, '');
    $('work').hidden = true; $('bar').hidden = false; $('bar').value = 0;
    $('pick').textContent = 'Choose another recording'; $('pick').classList.add('again');
    status('Opening the video…');
    if (url) URL.revokeObjectURL(url);
    url = URL.createObjectURL(file);
    return new Promise(function (ok, no) {
      var k = setTimeout(function () { no(new Error('it took too long to open')); }, 20000);
      video.onloadeddata = function () { clearTimeout(k); ok(); };
      video.onerror = function () { clearTimeout(k); no(new Error('this browser can\'t play it')); };
      video.src = url; video.load();
    }).then(async function () {
      if (me !== job) return;
      if (!isFinite(video.duration) || !video.videoWidth) throw new Error('it isn\'t a normal video');
      $('seek').max = video.duration;
      var gap = Math.max(0.2, video.duration / SAMPLES), frames = [];
      for (var t = 0; t < video.duration; t += gap) {
        await seek(t);
        if (me !== job) return;
        frames.push({ t: video.currentTime, px: look() });
        $('bar').value = t / video.duration;
        status('Looking for screens… ' + Math.round(100 * t / video.duration) + '%');
      }
      status('Picking the best moments…');
      var times = await choose(frames, me);
      if (me !== job) return;
      $('work').hidden = false;
      for (var i = 0; i < times.length; i++) { await add(times[i]); if (me !== job) return; }
      await show(times[0] || 0);
      $('bar').hidden = true;
      status('Done. Missing something? Move the slider and add that moment.');
    }).catch(function (e) {
      if (me !== job) return;
      $('bar').hidden = true;
      status('Couldn\'t open that video: ' + e.message + '.');
    });
  }

  // ----- Shots -----
  function blob(canvas, type) { return new Promise(function (ok) { canvas.toBlob(ok, type, 0.92); }); }
  async function add(t) {
    await seek(t);
    var c = document.createElement('canvas'); paint(c, $('full').checked);
    var same = shots.find(function (s) { return Math.abs(s.t - video.currentTime) < 0.02 && s.full === $('full').checked; });
    if (same) { same.on = true; draw(); return; }
    shots.push({ t: video.currentTime, full: $('full').checked, c: c, src: c.toDataURL('image/jpeg', 0.8), on: true });
    shots.sort(function (a, b) { return a.t - b.t; });
    draw();
  }
  function picked() { return shots.filter(function (s) { return s.on; }); }
  function draw() {
    var list = $('shots'); list.textContent = '';
    shots.forEach(function (s) {
      var li = document.createElement('li'), b = document.createElement('button'), im = document.createElement('img'), cap = document.createElement('span');
      b.type = 'button'; b.className = 'shot'; b.setAttribute('aria-pressed', s.on);
      im.src = s.src; im.alt = 'Lens at ' + s.t.toFixed(1) + ' seconds'; cap.textContent = (s.on ? '✓ ' : '') + s.t.toFixed(1) + ' s';
      b.append(im, cap); li.append(b); list.append(li);
      b.onclick = function () { s.on = !s.on; draw(); show(s.t); };
    });
    var n = picked().length;
    $('count').textContent = shots.length + (shots.length === 1 ? ' shot, ' : ' shots, ') + n + ' chosen';
    $('actions').hidden = !shots.length;
    $('sheet').disabled = $('save').disabled = !n;
    $('sheet').textContent = n === 1 ? 'Share this shot' : 'Share as one picture';
  }

  var wanted = null, moving = false;
  async function show(t) { // the slider can move faster than the video can follow: only the last wish counts
    wanted = t;
    if (moving) return;
    moving = true;
    try {
      while (wanted !== null) { var w = wanted; wanted = null; await seek(w); paint(view, $('full').checked); }
      $('time').textContent = video.currentTime.toFixed(1) + ' s'; $('seek').value = video.currentTime;
    } catch (e) { status('The video stopped responding. Choose it again.'); }
    moving = false;
  }

  /** All chosen shots in one picture, each with its time: easy to send in one go. */
  function sheet(list) {
    var cell = 480, head = 40, pad = 10, cols = list.length < 2 ? 1 : list.length < 5 ? 2 : list.length < 10 ? 3 : 4;
    var tall = Math.max.apply(null, list.map(function (s) { return s.c.height / s.c.width; }));
    var ch = Math.round(cell * tall) + head, rows = Math.ceil(list.length / cols);
    var c = document.createElement('canvas'); c.width = cols * (cell + pad) + pad; c.height = rows * (ch + pad) + pad;
    var g = c.getContext('2d'); g.fillStyle = '#222'; g.fillRect(0, 0, c.width, c.height);
    list.forEach(function (s, i) {
      var x = pad + (i % cols) * (cell + pad), y = pad + Math.floor(i / cols) * (ch + pad);
      g.fillStyle = '#fff'; g.font = '600 26px system-ui, sans-serif'; g.fillText((i + 1) + '.  ' + s.t.toFixed(1) + ' s', x + 4, y + 28);
      g.drawImage(s.c, x, y + head, cell, Math.round(cell * s.c.height / s.c.width));
    });
    return c;
  }
  function download(b, n) {
    var a = document.createElement('a'); a.href = URL.createObjectURL(b); a.download = n; document.body.append(a); a.click(); a.remove();
    setTimeout(function () { URL.revokeObjectURL(a.href); }, 30000);
  }
  $('sheet').onclick = async function () {
    var l = picked(), one = l.length === 1;
    var f = new File([await blob(one ? l[0].c : sheet(l), 'image/jpeg')], 'Lens shots ' + name + '.jpg', { type: 'image/jpeg' });
    if (navigator.canShare && navigator.canShare({ files: [f] })) {
      try { await navigator.share({ files: [f] }); return; } catch (e) { if (e.name === 'AbortError') return; }
    }
    download(f, f.name); status('Saved to your downloads.');
  };
  $('save').onclick = async function () {
    var l = picked();
    for (var i = 0; i < l.length; i++) {
      download(await blob(l[i].c, 'image/png'), 'Lens ' + name + ' ' + l[i].t.toFixed(1).replace('.', '-') + 's.png');
      await new Promise(function (r) { setTimeout(r, 350); }); // browsers drop downloads that come all at once
    }
    status(l.length === 1 ? 'Saved 1 picture to your downloads.' : 'Saved ' + l.length + ' pictures to your downloads.');
  };

  $('file').onchange = function () { if (this.files[0]) load(this.files[0]); this.value = ''; };
  $('seek').oninput = function () { show(+this.value); };
  $('back').onclick = function () { show(video.currentTime - 0.1); };
  $('fwd').onclick = function () { show(video.currentTime + 0.1); };
  $('add').onclick = function () { add(video.currentTime); };
  $('full').onchange = function () { show(video.currentTime); };

  // ----- "Share" from the gallery (after installing the page as an app) -----
  if ('serviceWorker' in navigator) navigator.serviceWorker.register('sw.js').catch(function () {});
  if (/[?&]shared=/.test(location.search)) {
    history.replaceState(null, '', location.pathname);
    caches.open('lens-shots-inbox').then(async function (c) {
      var r = await c.match('video');
      if (!r) { status('That video didn\'t arrive. Choose it with the button instead.'); return; }
      var b = await r.blob(), n = decodeURIComponent(r.headers.get('X-Name') || 'recording.mp4');
      await caches.delete('lens-shots-inbox');
      load(new File([b], n, { type: b.type || 'video/mp4' }));
    }).catch(function () { status('That video didn\'t arrive. Choose it with the button instead.'); });
  }
})();
