/*
 * Shared by Air-Paint on the glasses (index.html) and its phone page (phone/index.html): how ink is drawn, and how a
 * drawing travels. Two free public MQTT relays carry it (either is enough). Everyone can see those, so the drawing is
 * encrypted on the glasses with a key made from the pairing code. The code and the key are never sent.
 */
window.Air = (function () {
  var RELAYS = window.AIR_RELAYS || ['wss://broker.emqx.io:8084/mqtt', 'wss://broker.hivemq.com:8884/mqtt'];
  var COLORS = ['#3ef0ff', '#ff3ea5', '#ffa43b', '#9dff5c', '#9b5cff']; // same neon as the Gemini app (Retro.kt)
  var SIZES = [5, 9, 16];
  var ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789', CODE = /^[A-HJKMNP-Z2-9]{12}$/;

  // ---- Ink ----
  function trace(g, p) {
    g.beginPath(); g.moveTo(p[0][0], p[0][1]);
    for (var i = 1; i < p.length - 1; i++) g.quadraticCurveTo(p[i][0], p[i][1], (p[i][0] + p[i + 1][0]) / 2, (p[i][1] + p[i + 1][1]) / 2);
    g.lineTo(p[p.length - 1][0], p[p.length - 1][1]);
  }
  function paint(g, s) {
    if (s.p.length < 2) return;
    var w = SIZES[s.w];
    g.lineCap = g.lineJoin = 'round'; g.strokeStyle = COLORS[s.c];
    trace(g, s.p);
    g.globalAlpha = .22; g.lineWidth = w * 2.4; g.stroke();
    g.globalAlpha = 1; g.lineWidth = w; g.stroke();
    g.globalAlpha = .55; g.strokeStyle = '#fff'; g.lineWidth = w * .3; g.stroke();
    g.globalAlpha = 1;
  }
  // Anything read from storage or the relays goes through here before it is drawn.
  function clean(list) {
    if (!Array.isArray(list)) return [];
    return list.slice(0, 400).filter(function (s) {
      return s && COLORS[s.c] && SIZES[s.w] && Array.isArray(s.p) && s.p.length > 1 && s.p.length < 5000 &&
        s.p.every(function (q) { return Array.isArray(q) && Math.abs(q[0]) < 5000 && Math.abs(q[1]) < 5000; });
    }).map(function (s) { return { c: s.c, w: s.w, p: s.p.map(function (q) { return [+q[0], +q[1]]; }) }; });
  }

  // ---- Code and encryption ----
  function makeCode() {
    var out = '', b = new Uint8Array(1);
    while (out.length < 12) { crypto.getRandomValues(b); if (b[0] < 248) out += ALPHABET[b[0] % 31]; }
    return out;
  }
  function tidyCode(t) { return String(t).toUpperCase().replace(/[^A-Z0-9]/g, ''); }
  function utf8(t) { return new TextEncoder().encode(t); }
  function hex(b) { return Array.from(new Uint8Array(b)).map(function (x) { return ('0' + x.toString(16)).slice(-2); }).join(''); }
  function randomId() { return hex(crypto.getRandomValues(new Uint8Array(8))); }
  function keys(code) { // slow on purpose, so nobody can guess codes in bulk
    return crypto.subtle.importKey('raw', utf8(code), 'PBKDF2', false, ['deriveBits'])
      .then(function (k) { return crypto.subtle.deriveBits({ name: 'PBKDF2', hash: 'SHA-256', salt: utf8('air-paint-1'), iterations: 150000 }, k, 512); })
      .then(function (bits) {
        var topic = 'airpaint/' + hex(bits.slice(32, 48));
        return crypto.subtle.importKey('raw', bits.slice(0, 32), 'AES-GCM', false, ['encrypt', 'decrypt'])
          .then(function (key) { return { key: key, topic: topic, ok: topic + '/ok' }; });
      });
  }
  function squeeze(bytes, Kind) {
    return new Response(new Blob([bytes]).stream().pipeThrough(new Kind('deflate-raw'))).arrayBuffer().then(function (b) { return new Uint8Array(b); });
  }
  function seal(k, obj) {
    var iv = crypto.getRandomValues(new Uint8Array(12)), raw = utf8(JSON.stringify(obj)), zip = !!window.CompressionStream;
    return (zip ? squeeze(raw, CompressionStream) : Promise.resolve(raw)).then(function (body) {
      return crypto.subtle.encrypt({ name: 'AES-GCM', iv: iv, additionalData: new Uint8Array([zip ? 1 : 0]) }, k.key, body);
    }).then(function (c) {
      var out = new Uint8Array(13 + c.byteLength); out[0] = zip ? 1 : 0; out.set(iv, 1); out.set(new Uint8Array(c), 13); return out;
    });
  }
  function unseal(k, b) { // fails if it was not made with the same code
    if (b.length < 30) return Promise.reject(new Error('empty'));
    return crypto.subtle.decrypt({ name: 'AES-GCM', iv: b.slice(1, 13), additionalData: b.slice(0, 1) }, k.key, b.slice(13))
      .then(function (raw) { return b[0] ? squeeze(raw, DecompressionStream) : new Uint8Array(raw); })
      .then(function (raw) { return JSON.parse(new TextDecoder().decode(raw)); });
  }

  // ---- The few MQTT packets needed ----
  function join(parts) {
    var n = 0, at = 0; parts.forEach(function (p) { n += p.length; });
    var out = new Uint8Array(n); parts.forEach(function (p) { out.set(p, at); at += p.length; }); return out;
  }
  function str(t) { var b = utf8(t); return join([[b.length >> 8, b.length & 255], b]); }
  function packet(first, parts) {
    var body = join(parts), head = [first], n = body.length;
    do { var b = n & 127; n >>= 7; head.push(n ? b | 128 : b); } while (n);
    return join([head, body]);
  }
  /*
   * Stays connected to every relay until stop(). on.ready(relay) runs each time one is ready, on.message(topic, bytes)
   * for each message, on.sent() when a relay confirms it has a message, on.state(count) when the number connected changes.
   */
  function connect(listenTo, on) {
    var stopped = false, live = [], timers = [], all = [];
    function one(url) {
      if (stopped) return;
      var ws, buf = new Uint8Array(0), beat, me = { send: function (topic, bytes, keep) {
        if (ws.readyState === 1) ws.send(packet(0x32 | (keep ? 1 : 0), [str(topic), [0, 7], bytes])); // confirmed delivery
      } };
      function gone() {
        clearInterval(beat);
        var i = live.indexOf(me); if (i >= 0) { live.splice(i, 1); if (on.state && !stopped) on.state(live.length); }
        if (!stopped) timers.push(setTimeout(function () { one(url); }, 3000));
      }
      try { ws = new WebSocket(url, 'mqtt'); } catch (e) { gone(); return; }
      all.push(ws); ws.binaryType = 'arraybuffer';
      ws.onopen = function () { ws.send(packet(0x10, [str('MQTT'), [4, 2, 0, 60], str('air' + randomId())])); };
      ws.onclose = gone;
      ws.onmessage = function (m) {
        buf = join([buf, new Uint8Array(m.data)]);
        for (;;) {
          var len = 0, i = 1, b;
          do { if (i >= buf.length) return; b = buf[i]; len |= (b & 127) << (7 * (i - 1)); i++; } while (b & 128 && i < 5);
          if (buf.length < i + len) return;
          var type = buf[0] >> 4, qos = (buf[0] >> 1) & 3, body = buf.slice(i, i + len);
          buf = buf.slice(i + len);
          if (type === 2 && body[1] === 0) {
            ws.send(packet(0x82, [[0, 1], str(listenTo), [1]]));
            beat = setInterval(function () { if (ws.readyState === 1) ws.send(new Uint8Array([0xC0, 0])); }, 25000);
          } else if (type === 9) { live.push(me); if (on.state) on.state(live.length); if (on.ready) on.ready(me); }
          else if (type === 4) { if (on.sent) on.sent(); }
          else if (type === 3) {
            var n = (body[0] << 8) | body[1], at = 2 + n;
            if (qos) { ws.send(packet(0x40, [body.slice(at, at + 2)])); at += 2; }
            if (body.length > at && on.message) on.message(new TextDecoder().decode(body.slice(2, 2 + n)), body.slice(at)); // empty = cleared
          }
        }
      };
    }
    RELAYS.forEach(one);
    return {
      send: function (topic, bytes, keep) { live.forEach(function (r) { r.send(topic, bytes, keep); }); },
      stop: function () { stopped = true; timers.forEach(clearTimeout); all.forEach(function (w) { try { w.close(); } catch (e) {} }); }
    };
  }

  return { COLORS: COLORS, SIZES: SIZES, CODE: CODE, paint: paint, clean: clean, makeCode: makeCode, tidyCode: tidyCode,
    randomId: randomId, keys: keys, seal: seal, unseal: unseal, connect: connect };
})();
