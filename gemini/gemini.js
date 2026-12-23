/*
 * Launcher for the Gemini Glasses phone app. Opening this app on the glasses sends a "start" ping
 * through PeerJS's public broker (the same one Cast uses) to the phone, which then connects to the
 * glasses and shows its Ask screen. The code is made once here and typed into the phone app once.
 */
(function () {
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
  // What went wrong last time on the first route (ntfy), for the message below.
  var ntfyWhy = '';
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
      ['ntfy', 'https://ntfy.sh/v1/health'], ['peerjs', 'https://0.peerjs.com/']];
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
      setStatus((online ? "Can't reach the launch service (" + (ntfyWhy || 'ntfy ?') + ', ' + why + ').'
                        : 'The glasses have no internet right now.') +
        ' Say "Hey Meta, start Gemini" instead.' + (more ? ' Still trying (' + n + ')…' : ' Or tap Start Gemini to try again.'));
    });
  }

  // Primary route: a plain HTTPS request to ntfy.sh (the phone app listens on the same topic).
  // If that fails, fall back to the PeerJS broker route below.
  function start() { run++; $('diag').textContent = ''; tries = 0; answered = false; attempt(); }
  window.addEventListener('online', function () { if (!answered) start(); });

  function attempt() {
    close();
    showCode(firstVisit);
    if (!tries) setStatus('Contacting your phone…');
    var done = false;
    var ctl = (typeof AbortController === 'function') ? new AbortController() : null;
    var t = setTimeout(function () { if (ctl) ctl.abort(); }, 6000);
    fetch('https://ntfy.sh/pggem-' + code.toLowerCase(), { method: 'POST', body: 'launch', signal: ctl ? ctl.signal : undefined })
      .then(function (r) {
        clearTimeout(t); done = true;
        if (r.ok) sent();
        else { ntfyWhy = 'ntfy ' + r.status; go(); }
      }, function (e) { clearTimeout(t); if (!done) { ntfyWhy = 'ntfy ' + ((e && e.name) === 'AbortError' ? 'timeout' : 'failed'); byLink(); } });
  }
  function sent() { answered = true; close(); $('diag').textContent = ''; setStatus('Sent. Gemini should appear in a few seconds.'); }

  // Second way to reach ntfy: its "send by opening a link" address, asked for without reading the answer, in case
  // the glasses refuse the normal request. Then PeerJS.
  function byLink() {
    var mine = run, ctl = (typeof AbortController === 'function') ? new AbortController() : null;
    var t = setTimeout(function () { if (ctl) ctl.abort(); }, 5000);
    fetch('https://ntfy.sh/pggem-' + code.toLowerCase() + '/publish?message=launch', { mode: 'no-cors', cache: 'no-store', signal: ctl ? ctl.signal : undefined })
      .then(function () { clearTimeout(t); if (mine === run) sent(); }, function () { clearTimeout(t); if (mine === run) go(); });
  }

  function go() {
    close();
    if (!tries) setStatus('Contacting your phone…');
    // Same PeerJS loader and broker connection the Cast app uses on the glasses.
    window.pgPeerReady.then(function () {
      if (answered) return;
      var me;
      try { me = peer = window.pgMakePeer('pgglaunch-' + makeCode()); }
      catch (e) { again('start'); return; }
      me.on('open', function () {
        if (me !== peer) return;
        me.socket.on('message', function (m) {
          if (me !== peer || !m) return;
          if (m.type === 'ANSWER') {
            answered = true;
            setStatus('Starting Gemini… it will appear in a moment.');
            close();
          } else if (m.type === 'EXPIRE') {
            noPhone('Phone is not listening.');
          }
        });
        me.socket.send({ type: 'OFFER', dst: 'pggem-' + code,
          payload: { type: 'launch', connectionId: 'launch' } });
        timer = setTimeout(function () { if (!answered) noPhone('Phone did not answer.'); }, 8000);
      });
      me.on('error', function (e) { if (me === peer) again((e && e.type) || 'error'); });
      me.on('disconnected', function () { if (me === peer && !answered && !timer) again('offline'); });
    }, function () { again('library'); });
  }

  $('go').addEventListener('click', start);
  $('show').addEventListener('click', function () { showCode(true); $('go').focus(); });
  document.addEventListener('keydown', function (e) { if (e.key === 'Enter' && document.activeElement !== $('show')) start(); });
  start();
})();
