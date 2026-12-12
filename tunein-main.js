/* Soranix: TuneIn radio (live stations and podcasts), the background part.
   Uses TuneIn's public RadioTime OPML API (opml.radiotime.com, JSON with render=json): no account
   and no key. It is not an official, documented API, so TuneIn may change it.
   Answers come back in the same shapes as Navidrome / Plex / SoundCloud, so the player, equalizer,
   visualizer and playlists treat a station like any other song (a live one, with no length).
   Favorite stations are kept on this PC in tunein.json in Soranix's settings folder. */
const fs = require('fs');
const path = require('path');

const API = 'https://opml.radiotime.com';
// the stream kinds Soranix can play (without this TuneIn answers some stations with a
// "not compatible" message instead of their stream)
const FORMATS = 'mp3,aac,ogg,hls';

function register(ipcMain, app) {
  const FILE = path.join(app.getPath('userData'), 'tunein.json');
  let favs = null;   // [song, ...] newest first
  const seen = new Map();   // id -> song, every station / episode answered lately (for Favorites)
  const streams = new Map();   // id -> { url, hls }: the stream that plays, for its song titles
  const nowAt = new Map();     // id -> { at, v }: the last answer of nowPlaying (asked at most every 15 s)

  function loadFavs() {
    if (favs) return favs;
    try { const j = JSON.parse(fs.readFileSync(FILE, 'utf8')); favs = Array.isArray(j.favorites) ? j.favorites : []; }
    catch { favs = []; }
    return favs;
  }
  function saveFavs() { fs.writeFileSync(FILE, JSON.stringify({ favorites: favs })); }

  async function call(p, q = {}) {
    const u = new URL(p, API + '/');
    for (const [k, v] of Object.entries(q)) if (v != null && v !== '') u.searchParams.set(k, v);
    u.searchParams.set('render', 'json');
    let r;
    try { r = await fetch(u, { signal: AbortSignal.timeout(15000) }); }
    catch { throw new Error('Could not reach TuneIn. Check your internet.'); }
    if (!r.ok) throw new Error(`TuneIn answered ${r.status}.`);
    const j = await r.json().catch(() => null);
    if (!j) throw new Error('TuneIn sent an answer Soranix could not read.');
    const st = String(j.head?.status || '200');
    if (st !== '200') throw new Error(j.head?.fault || `TuneIn answered ${st}.`);
    const body = Array.isArray(j.body) ? j.body : [];
    body.title = String(j.head?.title || '');
    return body;
  }

  // ---- data shapes matching Navidrome / Plex / SoundCloud
  const https = u => String(u || '').replace(/^http:\/\/(cdn-[\w-]+\.tunein\.com)\//i, 'https://$1/');
  // "88.1 | Colorado Public Radio Classical (Public Radio)" -> the station's name
  const cleanName = t => String(t || '').replace(/^[\d.]+\s*\|\s*/, '').trim();

  function song(o, show = '') {
    if (!o || o.type !== 'audio' || !o.guide_id) return null;
    const topic = o.item === 'topic';
    const s = {
      kind: 'track',
      videoId: String(o.guide_id),
      url: '',
      type: '',
      title: topic ? String(o.text || '').replace(/\s*\((\d+h,?\s*)?(\d+m)?\)\s*$/, '').trim() : cleanName(o.text),
      artists: [topic ? show : o.subtext || ''].filter(Boolean),
      album: topic ? show : 'Live radio',
      dur: topic ? (Number(o.topic_duration) || 0) * 1000 : 0,
      img: https(o.image),
      imgLarge: https(o.image),
      live: !topic,
    };
    seen.set(s.videoId, s);
    if (seen.size > 5000) seen.delete(seen.keys().next().value);
    return s;
  }
  function show(o) {
    return {
      type: 'album',
      id: String(o.guide_id),
      name: o.text || '',
      sub: ['Podcast', o.subtext || ''].filter(Boolean).join(' • '),
      img: https(o.image),
      imgLarge: https(o.image),
    };
  }
  // a category, genre, region or language to look into: its Browse.ashx question is its id
  function folder(o) {
    let id = '';
    try {
      const u = new URL(o.URL);
      if (!/Browse\.ashx$/i.test(u.pathname)) return null;
      u.searchParams.delete('render'); u.searchParams.delete('formats');
      id = u.searchParams.toString();
    } catch { return null; }
    if (!id || /(^|&)id=m\d/.test(id)) return null;   // (artists: TuneIn has no music to play for them)
    return { type: 'playlist', id, name: o.text || '', sub: 'TuneIn', img: https(o.image) };
  }

  // every outline, children included (TuneIn groups them: "Local Stations", "Shows", "Stations"...)
  function flat(body, out = []) {
    for (const o of body || []) {
      if (Array.isArray(o.children)) flat(o.children, out);
      else out.push(o);
    }
    return out;
  }
  // what's in a TuneIn answer: stations and episodes to play, podcasts and folders to open
  function items(body, showName = '') {
    const out = [], ids = new Set();
    for (const o of flat(body)) {
      let it = null;
      if (o.type === 'audio') it = song(o, showName);
      else if (o.type === 'link' && o.item === 'show') it = show(o);
      else if (o.type === 'link' && !o.item) it = folder(o);
      const key = it && (it.videoId || it.id);
      if (!key || ids.has(key)) continue;
      ids.add(key); out.push(it);
    }
    return out;
  }
  const songsOf = list => list.filter(x => x.kind === 'track');

  async function browse(id) {
    const q = Object.fromEntries(new URLSearchParams(String(id || '')));
    const list = items(await call('Browse.ashx', { ...q, formats: FORMATS }));
    // a folder of folders only (Sports, By location...): the first few looked into, so there is
    // something to play right away; the folders stay too, to go further in
    if (!songsOf(list).length) {
      const inside = await Promise.all(list.filter(x => x.type === 'playlist').slice(0, 6)
        .map(f => call('Browse.ashx', { ...Object.fromEntries(new URLSearchParams(f.id)), formats: FORMATS }).then(b => songsOf(items(b)), () => [])));
      const ids = new Set();
      return [...inside.flat().filter(s => !ids.has(s.videoId) && ids.add(s.videoId)), ...list];
    }
    return list;
  }

  const TI_FN = {
    // no account: TuneIn plays for everyone, and Favorites live on this PC
    async signedIn() { return true; },
    async account() { return { name: 'TuneIn', handle: 'TuneIn' }; },
    async logout() { return true; },
    async ping() { await call('Browse.ashx'); return true; },

    // search: stations ('' / all) or podcasts ('albums')
    async findPage(q, filter) {
      const list = items(await call('Search.ashx', { query: String(q || '').trim(), formats: FORMATS }));
      const pick = filter === 'albums' ? list.filter(x => x.type === 'album') : songsOf(list).filter(s => s.live);
      return { items: pick, next: null };
    },

    // Discover: trending, local radio, and the main categories to look into
    async home() {
      const defs = [
        ['Trending', 'c=trending'],
        ['Local radio', 'c=local'],
        ['Music', 'c=music'],
        ['News & talk', 'c=talk'],
        ['Sports', 'c=sports'],
        ['By location', 'id=r0'],
        ['By language', 'c=lang'],
        ['Podcasts', 'c=podcast'],
      ];
      const shelves = await Promise.all(defs.map(async ([title, id]) => {
        try {
          const q = Object.fromEntries(new URLSearchParams(id));
          return { title, items: items(await call('Browse.ashx', { ...q, formats: FORMATS })).slice(0, 200), more: null };
        } catch { return { title, items: [], more: null }; }
      }));
      return shelves.filter(s => s.items.length);
    },

    browse,
    // a folder opened as a list: its stations (and episodes)
    async playlist(id) { return songsOf(await browse(id)); },
    async playlists() { return []; },

    // a podcast: its recent episodes
    async album(id) {
      const body = await call('Tune.ashx', { c: 'pbrowse', id: String(id), formats: FORMATS });
      const name = body.title.replace(/\s+Listening Options$/i, '').trim();
      const list = songsOf(items(body, name));
      if (!list.length) throw new Error('TuneIn has no episodes of this podcast to play here.');
      return list;
    },
    async artist() { return []; },

    async liked() { return loadFavs(); },
    async like(ids) {
      const list = loadFavs();
      for (const id of (ids || []).map(String).reverse()) {
        if (list.some(s => s.videoId === id)) continue;
        let s = seen.get(id);
        if (!s) {
          const o = (await call('Describe.ashx', { id }).catch(() => [])).find(x => x.guide_id === id) || {};
          s = { kind: 'track', videoId: id, url: '', type: '', title: cleanName(o.text) || id, artists: [], album: 'Live radio', dur: 0, img: https(o.image), imgLarge: https(o.image), live: /^s/.test(id) };
        }
        list.unshift(s);
      }
      saveFavs();
      return true;
    },
    async unlike(ids) {
      const gone = new Set((ids || []).map(String));
      favs = loadFavs().filter(s => !gone.has(s.videoId));
      saveFavs();
      return true;
    },

    // what to play: TuneIn's best stream link for the station or episode
    async stream(id) {
      id = String(id || '');
      if (!/^[st]\d+$/.test(id)) throw new Error('not a TuneIn station or episode');
      const body = await call('Tune.ashx', { id, formats: FORMATS });
      const opts = body.filter(o => o.element === 'audio' && o.url && !/notcompatible/i.test(o.url));
      if (!opts.length) throw new Error('TuneIn has no stream of this station that plays here (it may be limited to some countries).');
      // most reliable first, https before http, then the better sound
      opts.sort((a, b) => (Number(b.reliability) || 0) - (Number(a.reliability) || 0)
        || /^https:/.test(b.url) - /^https:/.test(a.url) || (Number(b.bitrate) || 0) - (Number(a.bitrate) || 0));
      const o = opts[0];
      let url = o.url;
      // a .pls / .m3u playlist: the first stream link in it
      if (/\.(pls|m3u)(\?|$)/i.test(url) && o.media_type !== 'hls') {
        try {
          const t = await (await fetch(url, { signal: AbortSignal.timeout(10000) })).text();
          url = (t.match(/https?:\/\/[^\s"'<>]+/) || [url])[0];
        } catch {}
      }
      streams.set(id, { url, hls: o.media_type === 'hls' || /\.m3u8(\?|$)/i.test(url) });
      const track = seen.get(id) || { kind: 'track', videoId: id, title: id, artists: [], album: 'Live radio', dur: 0, img: '', imgLarge: '', live: /^s/.test(id) };
      return { url, hls: o.media_type === 'hls' || /\.m3u8(\?|$)/i.test(url), kbps: Number(o.bitrate) || 0, mime: o.media_type || '', track };
    },

    /* what's on a station now: the song from the stream itself (most music stations send its
       "Artist - Title" in the stream, ICY metadata), or else TuneIn's show / game on air */
    async nowPlaying(id) {
      id = String(id || '');
      if (!/^s\d+$/.test(id)) return null;
      const kept = nowAt.get(id);
      if (kept && Date.now() - kept.at < 15000) return kept.v;
      const name = (seen.get(id)?.title || '').toLowerCase().replace(/[^a-z0-9]/g, '');
      // ("Artist - Title"; a title that is only the station's name, an ad or empty is no song)
      let v = null;
      const st = streams.get(id);
      const raw = st && !st.hls ? await icyTitle(st.url).catch(() => '') : '';
      const flatRaw = raw.toLowerCase().replace(/[^a-z0-9]/g, '');
      if (raw && flatRaw && !(name && (flatRaw.includes(name) || name.includes(flatRaw))) && !/^(advert|commercial|ad break|spot)/i.test(raw)) {
        const m = /^(.+?)\s+[-–—]\s+(.+)$/.exec(raw);
        v = m ? { kind: 'song', artist: m[1].trim(), title: m[2].trim() } : { kind: 'song', artist: '', title: raw };
      }
      if (!v) {
        try {
          const r = await fetch(`https://feed.tunein.com/profiles/${id}/nowPlaying`, { signal: AbortSignal.timeout(8000) });
          const j = r.ok ? await r.json() : null;
          const sec = j?.Secondary;
          if (sec?.Title) v = { kind: 'show', artist: '', title: String(sec.Title), img: https(sec.Image) };
        } catch {}
      }
      nowAt.set(id, { at: Date.now(), v });
      if (nowAt.size > 200) nowAt.delete(nowAt.keys().next().value);
      return v;
    },
  };

  // the song title in a stream: asked with Icy-MetaData, read up to the first title block, then let go
  async function icyTitle(url) {
    const ac = new AbortController(), stop = setTimeout(() => ac.abort(), 10000);
    try {
      const r = await fetch(url, { headers: { 'Icy-MetaData': '1' }, signal: ac.signal });
      const every = Number(r.headers.get('icy-metaint')) || 0;
      if (!r.ok || !every || every > 256000) return '';
      const rd = r.body.getReader();
      let buf = Buffer.alloc(0);
      while (buf.length <= every || buf.length < every + 1 + buf[every] * 16) {
        const { value, done } = await rd.read();
        if (done) return '';
        buf = Buffer.concat([buf, Buffer.from(value)]);
        if (buf.length > every + 5000) break;
      }
      const meta = buf.subarray(every + 1, every + 1 + buf[every] * 16).toString('utf8').replace(/\0+$/, '');
      return (/StreamTitle='(.*?)';/s.exec(meta)?.[1] || '').trim();
    } finally { clearTimeout(stop); ac.abort(); }
  }

  ipcMain.handle('tiapi', async (_e, fn, args) => {
    if (!Object.hasOwn(TI_FN, fn)) throw new Error('unknown TuneIn call');
    return TI_FN[fn](...(Array.isArray(args) ? args : []));
  });
}

module.exports = { register };
