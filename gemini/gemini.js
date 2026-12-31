/*
 * Launcher for the Gemini Glasses phone app. Opening this app on the glasses sends a "start" message to the phone
 * over two free public MQTT relays at once (either is enough), and the phone answers "ok" and opens its home screen
 * on the glasses. The code is made once here and typed into the phone app once.
 * The relays are public, so the code itself is never sent: the channel name is a hash of it and every message is
 * signed with it. The phone's half is LaunchListener.kt and Mqtt.kt.
 */
(function () {
  // Keep in step with RELAYS in LaunchListener.kt.
  var RELAYS = window.PGEM_RELAYS || { emqx: 'wss://broker.emqx.io:8084/mqtt', hivemq: 'wss://broker.hivemq.com:8884/mqtt' };
  var ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';
  var KEY = 'pgem.code'; // the glasses keep separate storage for each web app, so Gemini and Gemini Live each have their own
  var LIVE = !!window.PGEM_LIVE; // live.html: skip the menu and open the Live conversation
  var WHAT = LIVE ? 'Live' : 'Gemini';
  var $ = function (id) { return document.getElementById(id); };

  function makeCode() {
    var out = '';
    var buf = new Uint8Array(8);
    (window.crypto || window.msCrypto).getRandomValues(buf);
    for (var i = 0; i < 8; i++) out += ALPHABET[buf[i] % ALPHABET.length];
    return out;
  }
  function loadCode() {
    try { var c = localStorage.getItem(KEY); if (c && /^[A-Z2-9]{8}$/.test(c)) return c; } catch (e) {}
    var n = makeCode();
    try { localStorage.setItem(KEY, n); } catch (e) {}
    return n;
  }
  function setStatus(t) { $('status').textContent = t; }

  // The code is only needed once, to pair with the phone app. Show it on the first visit, when something
  // goes wrong, or when asked; otherwise keep the screen clean.
  var SEEN = 'pgem.seen';
  var firstVisit = true;
  try { firstVisit = !localStorage.getItem(SEEN); localStorage.setItem(SEEN, '1'); } catch (e) {}
  function showCode(on) { $('pair').hidden = !on; $('show').hidden = !!on; if ($('title')) $('title').className = on ? 'short' : ''; }
  // The moving title (fly.js). Optional: starting Gemini must work even if it's missing, e.g. from a half-updated cache.
  function fly(sec) { if (window.pgFly) window.pgFly.go(sec); }

  var code = loadCode();
  $('code').textContent = code;
  var run = null; // the attempt in progress; anything belonging to an older one is ignored

  // ----- The few MQTT packets needed (same as Mqtt.kt) -----
  function utf8(t) { return Array.from(new TextEncoder().encode(t)); }
  function str(t) { var b = utf8(t); return [b.length >> 8, b.length & 255].concat(b); }
  function packet(first, body) {
    var out = [first], n = body.length;
    do { var b = n & 127; n >>= 7; out.push(n ? b | 128 : b); } while (n);
    return new Uint8Array(out.concat(body));
  }
  function readPackets(buf, each) { // hands over whole packets, returns the bytes left over
    for (;;) {
      var len = 0, i = 1, b;
      do { if (i >= buf.length) return buf; b = buf[i]; len |= (b & 127) << (7 * (i - 1)); i++; } while (b & 128 && i < 5);
      if (buf.length < i + len) return buf;
      each(buf[0] >> 4, buf.slice(i, i + len), buf[0] & 15);
      buf = buf.slice(i + len);
    }
  }

  // ----- Signing with the launcher code (same as LaunchWords in Mqtt.kt) -----
  function hex(buf) { return Array.from(new Uint8Array(buf)).map(function (b) { return ('0' + b.toString(16)).slice(-2); }).join(''); }
  function bytes(t) { return new Uint8Array(utf8(t)); }
  function sign(t) {
    return crypto.subtle.importKey('raw', bytes(code), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign'])
      .then(function (k) { return crypto.subtle.sign('HMAC', k, bytes(t)); })
      .then(function (m) { return hex(m).slice(0, 32); });
  }

  // Is it the glasses' internet, or only the relays? Fetch a tiny file from this app's own site.
  function online() {
    return new Promise(function (done) {
      setTimeout(function () { done(false); }, 4000);
      fetch('probe.txt?t=' + Date.now(), { cache: 'no-store' }).then(function (r) { done(r.ok); }, function () { done(false); });
    });
  }

  // One relay: connect, listen for the phone's "ok", then repeat the request until it comes. Reconnects if dropped.
  function relay(r, name, url) {
    var ws, buf = new Uint8Array(0), beat;
    function again(why) {
      clearInterval(beat);
      r.state[name] = why;
      if (r === run) r.timers.push(setTimeout(function () { if (r === run) relay(r, name, url); }, 3000));
    }
    try { ws = new WebSocket(url, 'mqtt'); } catch (e) { again(e.name); return; }
    r.sockets.push(ws);
    r.state[name] = r.state[name] || 'connecting';
    ws.binaryType = 'arraybuffer';
    ws.onopen = function () { ws.send(packet(0x10, str('MQTT').concat([4, 2, 0, 60], str('dsg' + r.id)))); };
    ws.onclose = function (e) { again('closed ' + e.code); };
    ws.onmessage = function (m) {
      var all = new Uint8Array(buf.length + m.data.byteLength);
      all.set(buf); all.set(new Uint8Array(m.data), buf.length);
      buf = readPackets(all, function (type, body) {
        if (r !== run) return;
        if (type === 2) {
          if (body[1] !== 0) { r.state[name] = 'refused ' + body[1]; return; }
          ws.send(packet(0x82, [0, 1].concat(str(r.topic + '/ok'), [0])));
        } else if (type === 9) {
          r.state[name] = 'ok'; r.reached = true;
          var ask = function () { if (r === run && ws.readyState === 1) ws.send(packet(0x30, str(r.topic).concat(utf8(r.request)))); };
          ask(); beat = setInterval(ask, 2500);
        } else if (type === 3) {
          var n = (body[0] << 8) | body[1];
          if (new TextDecoder().decode(body.slice(2 + n)) === r.ok) finish('Starting ' + WHAT + '… it will appear in a moment.', false);
        }
      });
    };
  }

  function stop() {
    var r = run; run = null;
    if (!r) return;
    r.timers.forEach(clearTimeout);
    r.sockets.forEach(function (w) { try { w.close(); } catch (e) {} });
  }
  function finish(msg, withCode) {
    var r = run; stop();
    fly(withCode ? 0 : 6); // keep flying until Gemini takes over the lens
    setStatus(msg);
    if (withCode) showCode(true);
    $('diag').textContent = withCode && r ? why(r) : '';
  }
  function why(r) { return 'Relays: ' + Object.keys(r.state).map(function (k) { return k + ' ' + r.state[k]; }).join(', '); }
  var VOICE = ' Or say "Hey Meta, start Gemini".';

  function start() {
    stop();
    var r = run = { timers: [], sockets: [], state: {}, reached: false, id: hex(crypto.getRandomValues(new Uint8Array(8)).buffer) };
    showCode(firstVisit);
    $('diag').textContent = '';
    setStatus('Contacting your phone…');
    fly(27);
    var at = function (sec, f) { r.timers.push(setTimeout(function () { if (r === run) f(); }, sec * 1000)); };
    at(6, function () { setStatus(r.reached ? 'Looking for your phone…' : 'Connecting…'); });
    at(25, function () {
      if (r.reached) { finish('Your phone isn\'t answering. Open the Gemini Glasses app on it, then try again.' + VOICE, true); return; }
      online().then(function (yes) {
        if (r === run) finish((yes ? 'Can\'t reach the launch service.' : 'The glasses have no internet right now.') + ' Tap Start ' + WHAT + ' to try again.' + VOICE, true);
      });
    });
    var ask = (LIVE ? 'live.' : 'go.') + Math.floor(Date.now() / 1000) + '.' + r.id;
    Promise.all([crypto.subtle.digest('SHA-256', bytes('topic:' + code)), sign(ask), sign('ok.' + r.id)]).then(function (x) {
      if (r !== run) return;
      r.topic = 'dsgem/' + hex(x[0]).slice(0, 24);
      r.request = ask + '.' + x[1];
      r.ok = 'ok.' + r.id + '.' + x[2];
      Object.keys(RELAYS).forEach(function (n) { relay(r, n, RELAYS[n]); });
    }, function (e) { if (r === run) finish('Something went wrong (' + e + ').' + VOICE, true); });
  }
  window.addEventListener('online', function () { if (run && !run.reached) start(); });

  $('go').addEventListener('click', start);
  $('show').addEventListener('click', function () { showCode(true); $('go').focus(); });
  document.addEventListener('keydown', function (e) { if (e.key === 'Enter' && document.activeElement !== $('show')) start(); });
  start();
})();
