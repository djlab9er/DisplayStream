/*
 * Launcher for the Gemini Glasses phone app. Opening this app on the glasses calls the phone
 * through PeerJS's public broker (the same one Cast uses). The phone app takes the incoming call as "start",
 * connects to the glasses and shows its Ask screen. The code is made once here and typed into the phone app once.
 */
(function () {
  // The call only has to ring, never connect, so don't look up this device's public address for it.
  (window.PG_CONFIG = window.PG_CONFIG || {}).ICE_SERVERS = [];
  var ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';
  var KEY = 'pgem.code';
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
  function showCode(on) { $('pair').hidden = !on; $('show').hidden = !!on; }

  var code = loadCode();
  $('code').textContent = code;
  var peer = null, answered = false, timer = null, tries = 0, retry = null;

  function close() {
    if (timer) { clearTimeout(timer); timer = null; }
    if (retry) { clearTimeout(retry); retry = null; }
    // Forget the peer before destroying it: destroy() reports "disconnected" at once, which counted every failure twice.
    var old = peer; peer = null;
    if (old) { try { old.destroy(); } catch (e) {} }
  }
  function noPhone(msg) {
    setStatus(msg);
    showCode(true);
    close();
  }
  var run = 0; // changes on every start(), so a late probe never writes over a newer status

  // Is it the glasses' internet, or only the relays? Fetch a tiny file from this app's own site.
  function probe(cb) {
    var ctl = (typeof AbortController === 'function') ? new AbortController() : null;
    var t = setTimeout(function () { if (ctl) ctl.abort(); }, 4000);
    fetch('probe.txt?t=' + Date.now(), { cache: 'no-store', signal: ctl ? ctl.signal : undefined })
      .then(function (r) { clearTimeout(t); cb(r.ok); }, function () { clearTimeout(t); cb(false); });
  }

  // Which sites can the glasses reach at all? Shown small under the message, once per start, to tell a blocked
  // relay from glasses that refuse every other site. "no-cors" succeeds whenever the server answers.
  function diagnose() {
    var mine = run;
    var sites = [['this site', 'probe.txt?d=' + Date.now()], ['google', 'https://www.google.com/generate_204'],
      ['github', 'https://api.github.com/zen'], ['cdn', 'https://unpkg.com/'],
      ['peerjs', 'https://0.peerjs.com/']];
    Promise.all(sites.map(function (x) {
      var ctl = (typeof AbortController === 'function') ? new AbortController() : null;
      var t = setTimeout(function () { if (ctl) ctl.abort(); }, 6000);
      return fetch(x[1], { mode: 'no-cors', cache: 'no-store', signal: ctl ? ctl.signal : undefined })
        .then(function () { clearTimeout(t); return x[0] + ' ok'; },
              function (e) { clearTimeout(t); return x[0] + (e && e.name === 'AbortError' ? ' slow' : ' NO'); });
    })).then(function (r) { if (mine === run && !answered) $('diag').textContent = 'Test: ' + r.join(', '); });
  }

  // The glasses' network can take a few seconds to come up right after an app opens, so a failed
  // attempt is retried for about a minute before giving up. Says why, and that the voice route still works.
  function again(why) {
    if (answered) return;
    close();
    var more = tries < 15;
    tries++;
    var n = tries, mine = run;
    if (n === 1) setStatus('Connecting…');
    if (n === 2) diagnose();
    if (more) retry = setTimeout(attempt, 3000);
    if (n > 1) probe(function (online) {
      if (answered || mine !== run || tries !== n) return;
      setStatus((online ? "Can't reach the launch service (" + why + ').'
                        : 'The glasses have no internet right now.') +
        ' Say "Hey Meta, start Gemini" instead.' + (more ? ' Still trying (' + n + ')…' : ' Or tap Start Gemini to try again.'));
    });
  }

  function start() { run++; $('diag').textContent = ''; tries = 0; missing = 0; answered = false; attempt(); }
  window.addEventListener('online', function () { if (!answered) start(); });

  // ntfy.sh used to be the first route, but since December 2026 it refuses messages sent from web pages.
  // The broker only passes on genuine PeerJS connection offers (anything else gets us disconnected), so this
  // makes a normal connect() call. It reports "peer-unavailable" at once when the phone isn't listening.
  var missing = 0;
  function sent() { answered = true; close(); $('diag').textContent = ''; setStatus('Your phone got it. Gemini should appear in a few seconds.'); }

  function attempt() {
    close();
    showCode(firstVisit);
    if (!tries && !missing) setStatus('Contacting your phone…');
    window.pgPeerReady.then(function () {
      if (answered) return;
      var me, conn;
      try { me = peer = window.pgMakePeer('pgglaunch-' + makeCode()); }
      catch (e) { again('start'); return; }
      timer = setTimeout(function () { if (me === peer) again('timeout'); }, 10000);
      me.on('open', function () {
        if (me !== peer) return;
        conn = me.connect('pggem-' + code, { reliable: true });
        if (!conn) { again('connect'); return; }
        check();
      });
      // Once the offer is out, two quiet seconds mean the broker handed it to the phone.
      function check() {
        if (me !== peer) return;
        var pc = conn.peerConnection;
        clearTimeout(timer);
        if (pc && pc.localDescription) timer = setTimeout(function () { if (me === peer && !me.disconnected) sent(); }, 2000);
        else if ((check.n = (check.n || 0) + 1) > 40) again('offer');
        else timer = setTimeout(check, 200);
      }
      me.on('error', function (e) {
        if (me !== peer) return;
        var type = (e && e.type) || 'error';
        if (type !== 'peer-unavailable') { again(type); return; }
        // The phone reconnects to the broker within a few seconds of losing it, so give it a little time.
        if (++missing > 4) { noPhone('Your phone isn\'t listening. Open the Gemini Glasses app on it, or say "Hey Meta, start Gemini".'); return; }
        close();
        setStatus('Looking for your phone…');
        retry = setTimeout(attempt, 3000);
      });
      me.on('disconnected', function () { if (me === peer) again('offline'); });
    }, function () { again('library'); });
  }

  $('go').addEventListener('click', start);
  $('show').addEventListener('click', function () { showCode(true); $('go').focus(); });
  document.addEventListener('keydown', function (e) { if (e.key === 'Enter' && document.activeElement !== $('show')) start(); });
  start();
})();
