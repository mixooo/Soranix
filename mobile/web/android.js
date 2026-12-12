/* Soranix for Android: runs before the page's own scripts.
   The phone layout (with android.css): the classic windows stacked and scaled to the screen's
   width; the playlist fills the rest of the height. */
document.documentElement.classList.add('android');
// the services this app has (Pandora adds itself in android-pandora.js; it comes first)
window.desktop = window.desktop || {};
window.desktop.services = ['spotify'];
// (errors kept for the debugger: window.__errs)
window.__errs = [];
addEventListener('error', e => __errs.push(String(e.message) + ' @' + (e.filename || '').split('/').pop() + ':' + e.lineno));
addEventListener('unhandledrejection', e => __errs.push('promise: ' + (e.reason?.message || e.reason)));

/* The lock screen and the notification: the page tells "media session" what plays (as for
   Windows' and macOS's media controls); on Android that goes to Soranix's playback service
   (PlaybackService.java), which also keeps the music going with the screen off. Its buttons,
   and headphone and Bluetooth buttons, come back as the page's own media actions. */
(() => {
  const N = () => window.Capacitor?.Plugins?.SoranixNative;
  const handlers = {};
  let meta = null, state = 'none', pos = { position: 0, duration: 0 }, last = '';
  const biggest = list => [...(list || [])].sort((a, b) => (parseInt(b.sizes) || 0) - (parseInt(a.sizes) || 0))[0]?.src || '';
  function send() {
    const n = N(); if (!n) return;
    const m = { title: meta?.title || '', artist: meta?.artist || '', album: meta?.album || '', art: biggest(meta?.artwork),
      playing: state === 'playing', pos: Math.round((pos.position || 0) * 1000), dur: Math.round((pos.duration || 0) * 1000) };
    const key = JSON.stringify(m);
    if (key === last) return;
    last = key;
    n.nowPlaying(m).catch(() => {});
  }
  if (!window.MediaMetadata) window.MediaMetadata = class { constructor(o) { Object.assign(this, o || {}); } };
  const ms = {
    get metadata() { return meta }, set metadata(m) { meta = m; send(); },
    get playbackState() { return state }, set playbackState(s) { state = s; send(); },
    setActionHandler(a, fn) { handlers[a] = fn; },
    setPositionState(p) { if (p) pos = p; send(); },
    setCameraActive() {}, setMicrophoneActive() {},
  };
  Object.defineProperty(Navigator.prototype, 'mediaSession', { get: () => ms, configurable: true });
  addEventListener('load', () => N()?.addListener('media', e => {
    const a = e.action;
    if (a === 'seekto') handlers.seekto?.({ action: a, seekTime: (e.seekMs || 0) / 1000 });
    else handlers[a]?.({ action: a });
  }));
})();

(() => {
  const $ = s => document.querySelector(s);
  // the classic windows are 275 drawn pixels wide: zoomed to fill the width
  // the stacked windows, top to bottom (android.css); the playlist takes what's left
  const STACK = ['w-main', 'w-eqz', 'w-vz', 'w-qu', 'w-eq', 'w-pl'];
  function fit() {
    const z = Math.max(1, document.documentElement.clientWidth / 275);
    document.documentElement.style.setProperty('--z', z.toFixed(4));
    // the big windows open under the player
    const main = $('#w-main');
    if (main) document.documentElement.style.setProperty('--sx-top', main.offsetHeight + 'px');
    const list = $('#pllist'), pl = $('#w-pl');
    if (!list || !pl || pl.classList.contains('hidden')) return;
    // the playlist's song list takes what's left under the player and the equalizer
    const used = [...document.querySelectorAll('#desktop > .win.classic:not(.hidden)')]
      .filter(w => STACK.includes(w.id))
      .reduce((h, w) => h + w.offsetHeight, 0);
    const room = document.documentElement.clientHeight - used + list.offsetHeight * z;
    list.style.height = Math.max(58, Math.floor(room / z)) + 'px';
    const pz = $('#w-pl .zoom'); if (pz) pz.style.width = '275px';
  }
  let first = true;
  function start() {
    // first start on this phone: the equalizer and playlist show, the library waits (Eject or L)
    if (first && typeof showWin === 'function' && !localStorage.getItem('sx-android-v1')) {
      localStorage.setItem('sx-android-v1', '1');
      try { showWin('eq', true); showWin('pl', true); showWin('lib', false); } catch (e) {}
    }
    first = false;
    fit();
  }
  addEventListener('load', () => { setTimeout(start, 300); setTimeout(fit, 1500); });
  addEventListener('resize', () => requestAnimationFrame(fit));
  // windows opening and closing change what's left for the playlist
  addEventListener('load', () => {
    const mo = new MutationObserver(() => requestAnimationFrame(fit));
    document.querySelectorAll('.win').forEach(w => mo.observe(w, { attributes: true, attributeFilter: ['class'] }));
  });
  window.sxFit = fit;
})();

/* Android's Back: closes an open menu, then the full-screen window on top (library, lyrics...),
   and on the player itself sends Soranix to the background (it keeps playing). */
(() => {
  const FULL = ['lib', 'lyr', 'art', 'md', 'qu', 'mx', 'eqz', 'vz', 'chat'];   // (Back closes these, newest first)
  function back() {
    if (window.sxHiddenBack?.()) return;   // (a sign-in page in front: back to the player)
    const menuOpen = [...document.querySelectorAll('.menu')].some(m => getComputedStyle(m).display !== 'none');
    if (menuOpen && typeof closeMenus === 'function') { closeMenus(); return; }
    const open = FULL.map(k => document.querySelector(`.win[data-win="${k}"]`))
      .filter(w => w && !w.classList.contains('hidden'))
      .sort((a, b) => (+b.style.zIndex || 0) - (+a.style.zIndex || 0));
    if (typeof MD !== 'undefined' && MD.fullscreen && typeof mdFullscreen === 'function') { mdFullscreen(null); return; }
    if (open.length && open[0].dataset.win === 'lib' && document.querySelector('#libmain.sx-pane')) { window.sxLibPane(false); return; }
    if (open.length && typeof showWin === 'function') { showWin(open[0].dataset.win, false); return; }
    window.Capacitor?.Plugins?.App?.minimizeApp();
  }
  addEventListener('load', () => window.Capacitor?.Plugins?.App?.addListener('backButton', back));
})();

/* Long-press = right-click: holding a finger still for half a second opens the same menu a
   right-click opens on the desktop (songs, playlists, the player...). The tap that follows the
   long-press doesn't count as a click. */
(() => {
  let timer = 0, sx = 0, sy = 0, fired = false;
  const cancel = () => { clearTimeout(timer); timer = 0; };
  addEventListener('pointerdown', e => {
    if (e.pointerType !== 'touch') return;
    fired = false; sx = e.clientX; sy = e.clientY; cancel();
    const target = e.target;
    timer = setTimeout(() => {
      timer = 0; fired = true;
      navigator.vibrate?.(15);
      target.dispatchEvent(new MouseEvent('contextmenu', { bubbles: true, cancelable: true, clientX: sx, clientY: sy, screenX: sx, screenY: sy, button: 2, buttons: 2, view: window }));
    }, 500);
  }, true);
  addEventListener('pointermove', e => { if (timer && Math.hypot(e.clientX - sx, e.clientY - sy) > 10) cancel(); }, true);
  addEventListener('pointerup', cancel, true);
  addEventListener('pointercancel', cancel, true);
  // the browser's own long-press (text selection, its menu) stays out of the way
  addEventListener('contextmenu', e => { if (!e.isTrusted) return; e.preventDefault(); e.stopImmediatePropagation(); }, true);
  addEventListener('click', e => { if (fired) { fired = false; e.preventDefault(); e.stopImmediatePropagation(); } }, true);
})();

/* The library, phone style: a tap on a section opens it full-width (android.css); ◀ in its
   search bar, or Back, returns to the list of sections. */
(() => {
  const lm = () => document.querySelector('#libmain');
  const showPane = on => lm()?.classList.toggle('sx-pane', on);
  window.sxLibPane = showPane;
  addEventListener('load', () => {
    document.querySelector('#tree')?.addEventListener('click', e => {
      const n = e.target.closest('.node[data-id]');
      if (n && !/login/.test(n.dataset.id)) showPane(true);   // (sign-in entries open a dialog instead)
    });
    // ◀ with nothing to go back to (the page would grey it out): the list of sections
    const bk = document.querySelector('#lib-back');
    if (bk) {
      let mine = false;
      new MutationObserver(() => {
        if (mine) { mine = false; return; }
        bk.dataset.sxEmpty = bk.disabled ? '1' : '0';
        if (bk.disabled) { mine = true; bk.disabled = false; }
      }).observe(bk, { attributes: true, attributeFilter: ['disabled'] });
      bk.dataset.sxEmpty = bk.disabled ? '1' : '0'; bk.disabled = false;
      bk.addEventListener('click', e => {
        if (bk.dataset.sxEmpty === '1') { e.stopImmediatePropagation(); e.preventDefault(); showPane(false); }
      }, true);
    }
    // a search from anywhere shows its results
    document.querySelector('#b-search')?.addEventListener('click', () => showPane(true));
    document.querySelector('#q')?.addEventListener('keydown', e => { if (e.key === 'Enter') showPane(true); });
  });
})();


/* Touch: one tap does what a double-click does on the desktop, on songs and lists (play it),
   since a double-tap is awkward; a long-press still opens the menu. A tap on a Pandora station
   starts it and goes back to the player. */
(() => {
  const ROWS = '#pllist .plrow, #grid tbody tr[data-i], .upn-row, .mx-song, .mx-list';
  let touch = false, again = false;
  addEventListener('pointerdown', e => { touch = e.pointerType === 'touch'; }, true);
  addEventListener('click', e => {
    if (!touch || !e.isTrusted) return;
    const row = e.target.closest(ROWS);
    if (row) { setTimeout(() => row.dispatchEvent(new MouseEvent('dblclick', { bubbles: true, cancelable: true, view: window })), 0); return; }
    // a station in the library's list: played right away (the same as clicking it twice)
    // (looked at before the library redraws its list, which replaces the tapped entry)
    const n = e.target.closest('#tree .node[data-id]'), id = n?.dataset.id;
    if (n && !again && typeof YT !== 'undefined' && YT.on && YT.svc === 'pd' && /^(ytpl:|pl:)|^(liked|ytliked)$/.test(id)) {
      setTimeout(() => {
        const fresh = [...document.querySelectorAll('#tree .node[data-id]')].find(x => x.dataset.id === id);
        if (!fresh) return;
        again = true; fresh.click(); again = false;
        if (typeof showWin === 'function') showWin('lib', false);
      }, 30);
    }
  }, true);
})();
