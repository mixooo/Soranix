/* Soranix: TuneIn radio (live stations and podcasts) in teal (#14D8CC).
   Works like Plex / Navidrome mode: Soranix plays the station's stream itself in SC_LOCAL's
   <audio> element (hls.js for HLS stations), so the equalizer, visualizer and MilkDrop work when the
   station allows it; tunein-main.js asks TuneIn's directory. No account: Favorites stay on this PC.
   Loaded after plex.js. */
const tiApi = (fn, ...args) => window.desktop.tiapi(fn, args).catch(e => { throw new Error(String(e?.message || e).replace(/^Error invoking remote method '\w+': (Error: )?/, '')); });
const TI_TABS = [['all', 'Stations'], ['albums', 'Podcasts']];
// the library's Browse list: TuneIn's own directory
const TI_BROWSE = [
  ['tib:c=trending', 'Trending'],
  ['tib:c=local', 'Local radio'],
  ['tib:c=music', 'Music'],
  ['tib:c=talk', 'News & talk'],
  ['tib:c=sports', 'Sports'],
  ['tib:id=r0', 'By location'],
  ['tib:c=lang', 'By language'],
  ['tib:c=podcast', 'Podcasts'],
];
const tiTreeNodes = () => [['grp', 'Browse TuneIn'], ...TI_BROWSE];

const TI_LOCAL = {
  ...SC_LOCAL,
  async hello() { return { signedIn: true, hasPlayer: true }; },
  // a live station has no length (an HLS station's growing window would look like one)
  state() { const st = SC_LOCAL.state(); if (SCP.meta?.live) st.dur = 0; return st; },
  async load(id, startMs) {
    const a = scAudio();
    const s = await tiApi('stream', String(id));
    SCP.hls?.destroy(); SCP.hls = null; SCP.cued = null;
    SCP.id = String(id); SCP.meta = s.track; SCP.ended = false; SCP.err = '';
    SCP.kbps = s.kbps || 128; SCP.khz = 44;
    TI.np = null; TI.npAt = 0; setTimeout(tiPollNow, 4000);   // (the song on air: asked once the station plays)
    a.crossOrigin = 'anonymous';   // (a station that refuses it plays anyway, without the equalizer: see scAudio)
    if (s.hls && !a.canPlayType('application/vnd.apple.mpegurl')) {
      await loadHlsJs();
      if (!window.Hls?.isSupported()) throw new Error('this computer cannot play this station');
      // (a live station starts at its live edge; an episode where it was left)
      const h = SCP.hls = new window.Hls(Number(startMs) > 0 ? { startPosition: Number(startMs) / 1000 } : {});
      h.on(window.Hls.Events.ERROR, (_e, d) => { if (d.fatal) { SCP.err = d.details || 'stream failed'; SCP.ended = true; } });
      h.loadSource(s.url); h.attachMedia(a);
    } else {
      a.src = s.url;
      if (Number(startMs) > 0) a.addEventListener('loadedmetadata', () => { a.currentTime = Number(startMs) / 1000; }, { once: true });
    }
    await a.play().catch(e => { if (!/interrupted|aborted/i.test(e.message)) throw e; });
    return true;
  },
  async cue() { return true; },
};
const tiRoute = (fn, args) => (fn in TI_LOCAL ? Promise.resolve().then(() => TI_LOCAL[fn](...args)) : window.desktop.tiapi(fn, args));
/* ---------- the song on air ----------
   Asked every 20 seconds while a live station plays (tunein-main.js reads it from the stream, or
   TuneIn's show on air), and shown as the song: title, artist, the station as its album. */
const TI = { np: null, npAt: 0, busy: false };
async function tiPollNow() {
  const a = SCP.a, id = SCP.id;
  if (!YT.on || YT.svc !== 'ti' || !SCP.meta?.live || !id || !a || a.paused || TI.busy) return;
  TI.busy = true; TI.npAt = Date.now();
  try {
    const v = await tiApi('nowPlaying', id).catch(() => null);
    if (SCP.id !== id) return;
    const was = TI.np ? TI.np.artist + '|' + TI.np.title : '', now = v ? v.artist + '|' + v.title : '';
    TI.np = v ? { ...v, id } : null;
    if (was !== now) {
      if (typeof renderNowInfo === 'function') S.player?.getCurrentState().then(s => { if (s) { onState(s); renderNowInfo(); } }).catch(() => {});
      if (v?.kind === 'song') showMsg(`ON AIR: ${(v.artist ? v.artist + ' - ' : '') + v.title}`.toUpperCase(), 3000);
    }
  } finally { TI.busy = false; }
}
setInterval(() => { if (Date.now() - TI.npAt > 20000) tiPollNow(); }, 5000);
// the player's state with the song on air in place of the station (the station becomes the album)
function tiOnAir(ct, sid) {
  const np = TI.np;
  if (!np || np.id !== sid || !np.title || !ct) return;
  const station = ct.name;
  ct.name = np.title;
  ct.artists = [{ name: np.artist || station, uri: '' }];
  ct.album = { ...ct.album, name: station };
}

// a live station, not a song: no lyrics, scrobbles or downloads for it
const tiLive = t => /^ti:s\d/.test(t?.uri || '');

/* a TuneIn folder (a category, genre, region or language): its stations as a list, or a grid of
   covers when there are podcasts and more folders in it to open */
async function tiBrowse(id, title, push = true) {
  // (a folder opened from inside another keeps the library's selection where it is)
  const view = { node: TI_BROWSE.some(([k]) => k === 'tib:' + id) ? 'tib:' + id : L.node || 'ythome', title, sub: 'TuneIn', kind: 'cards', rows: [], loading: true };
  setView(view, push);
  try {
    const rows = (await ytCached('tib:' + id, YT_KEEP.list, () => ytCall('browse', id))).map(ytItem).filter(Boolean);
    view.rows = rows;
    if (rows.every(r => r.type === 'track')) view.kind = 'track';
    if (!rows.length) view.empty = 'TuneIn has nothing here right now.';
  } catch (e) { view.empty = 'Could not load: ' + e.message; }
  view.loading = false;
  if (L.view === view) renderView();
}

