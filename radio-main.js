/* Soranix: Radio Browser (https://www.radio-browser.info/) online radio stations.
   Zero-auth open API: searches 40,000+ live internet radio stations by name, genre/tag, or country,
   with local favorites stored in radio.json inside userData. */
const fs = require('fs');
const path = require('path');
const dns = require('dns').promises;

const VERSION = (() => { try { return require('./package.json').version; } catch { return '1.0.0'; } })();
const UA = `Soranix/${VERSION} (https://github.com/mixooo/Soranix)`;
const FALLBACK_SERVERS = [
  'https://de1.api.radio-browser.info',
  'https://at1.api.radio-browser.info',
  'https://nl1.api.radio-browser.info',
];

/* The song on air, from a stream's own title (most music stations send "Artist - Title" in the
   stream, ICY metadata): { artist, title }, or null when the title is only the station's name,
   an ad or nothing. */
function songOnAir(raw, stationName) {
  raw = String(raw || '').trim();
  const flat = x => String(x || '').toLowerCase().replace(/[^\p{L}\p{N}]/gu, '');
  const t = flat(raw), name = flat(stationName);
  if (!t || (name && (t.includes(name) || name.includes(t))) || /^(advert|commercial|spot(?![\p{L}\p{N}]))/iu.test(raw) || /(^|[^\p{L}\p{N}])ad[ _-]?break([^\p{L}\p{N}]|$)/iu.test(raw)) return null;
  const m = /^(.+?)\s+[-–—]\s+(.+)$/.exec(raw);
  return m ? { artist: m[1].trim(), title: m[2].trim() } : { artist: '', title: raw };
}

/* A stream's title: asked with Icy-MetaData, read up to the first title block, then let go
   (the desktop; the Android app reads it in Java: register's icyTitle) */
async function icyTitleFetch(url) {
  const ac = new AbortController(), stop = setTimeout(() => ac.abort(), 10000);
  try {
    const r = await fetch(url, { headers: { 'Icy-MetaData': '1', 'User-Agent': UA }, signal: ac.signal });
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

// onStream: called before a station plays (main.js lets the page read its sound, for the equalizer)
function register(ipcMain, app, { icyTitle = icyTitleFetch, onStream = () => {} } = {}) {
  const FILE = path.join(app.getPath('userData'), 'radio.json');
  const cache = new Map(); // stationuuid -> raw station object
  const streams = new Map(); // stationuuid -> { url, hls, name }: what stream() gave the player
  const nowAt = new Map();   // stationuuid -> { at, v }: nowPlaying's last answer (asked at most every 15 s)
  let apiBase = '';

  function loadFavs() {
    try {
      const j = JSON.parse(fs.readFileSync(FILE, 'utf8'));
      return Array.isArray(j.favorites) ? j.favorites : [];
    } catch { return []; }
  }
  function saveFavs(list) {
    try {
      fs.mkdirSync(path.dirname(FILE), { recursive: true });
      fs.writeFileSync(FILE, JSON.stringify({ favorites: list }, null, 2));
    } catch {}
  }
  const favSet = () => new Set(loadFavs().map(s => String(s.videoId || s.stationuuid)));

  async function pickServer() {
    if (apiBase) return apiBase;
    try {
      const ips = await dns.resolve4('all.api.radio-browser.info');
      if (ips.length) {
        const ip = ips[Math.floor(Math.random() * ips.length)];
        const hosts = await dns.reverse(ip).catch(() => []);
        if (hosts[0]) { apiBase = `https://${hosts[0]}`; return apiBase; }
      }
    } catch {}
    apiBase = FALLBACK_SERVERS[0];
    return apiBase;
  }

  async function api(p) {
    const first = await pickServer();
    const bases = [first, ...FALLBACK_SERVERS.filter(b => b !== first)];
    let lastErr;
    for (const base of bases) {
      try {
        const r = await fetch(`${base}${p}`, {
          headers: { Accept: 'application/json', 'User-Agent': UA },
          signal: AbortSignal.timeout(15000),
        });
        if (!r.ok) throw new Error(`Radio Browser answered ${r.status}`);
        apiBase = base;
        return await r.json();
      } catch (e) {
        lastErr = e;
      }
    }
    throw lastErr || new Error('Could not reach Radio Browser');
  }

  function station(st, favs = favSet()) {
    if (!st || !st.stationuuid) return null;
    cache.set(String(st.stationuuid), st);
    const url = st.url_resolved || st.url || '';
    if (!/^https?:\/\//i.test(url)) return null;
    const country = st.country || st.countrycode || 'Radio';
    const meta = [st.codec, st.bitrate ? `${st.bitrate} kbps` : '', (st.tags || '').split(',')[0]?.trim()].filter(Boolean).join(' • ');
    const img = st.favicon && /^https?:\/\//i.test(st.favicon) ? st.favicon : '';
    return {
      kind: 'track',
      videoId: String(st.stationuuid),
      url: '',
      type: '',
      title: String(st.name || 'Radio Station').trim(),
      artists: [country],
      album: meta || 'Live Radio',
      dur: 0,
      img,
      imgLarge: img,
      starred: favs.has(String(st.stationuuid)),
      link: st.homepage || `https://www.radio-browser.info/history/${st.stationuuid}`,
    };
  }
  const stations = list => {
    const favs = favSet();
    return (Array.isArray(list) ? list : []).map(s => station(s, favs)).filter(Boolean);
  };
  const RB_UUID_RE = /\b([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\b/i;
  const extractRbUuid = q => { const m = String(q || '').match(RB_UUID_RE); return m ? m[1].toLowerCase() : null; };
  function urlStation(rawUrl, favs = new Set()) {
    let title = 'Custom Stream';
    try {
      const u = new URL(rawUrl), tail = u.pathname.split('/').filter(Boolean).pop();
      title = tail && tail.length <= 40 ? `${u.hostname}/${tail}` : u.hostname;
    } catch {}
    const id = 'url:' + rawUrl;
    return { kind: 'track', videoId: id, url: '', type: '', title, artists: ['Stream URL'], album: rawUrl, dur: 0, img: '', imgLarge: '', starred: favs.has(id), link: rawUrl };
  }

  /* A typed country ("egypt", "south korea", "uk", "DE") as its two-letter code. Radio Browser's own
     country search wants the exact capitals and its long official names, so the list of countries is
     asked for once and matched here, also by the everyday English names. */
  const COUNTRY_SHORT = { uk: 'GB', england: 'GB', britain: 'GB', usa: 'US', america: 'US', uae: 'AE', holland: 'NL', turkey: 'TR' };
  const plain = t => String(t || '').normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase().replace(/^the /, '').replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
  let countries = null;
  async function countryCode(q) {
    const want = plain(q);
    if (!want) return '';
    if (!countries) {
      const everyday = new Intl.DisplayNames(['en'], { type: 'region' });
      const list = await api('/json/countries?order=stationcount&reverse=true');   // (most stations first)
      countries = (Array.isArray(list) ? list : []).filter(c => /^[A-Z]{2}$/.test(c.iso_3166_1 || ''))
        .map(c => { let n = ''; try { n = everyday.of(c.iso_3166_1); } catch {} return { code: c.iso_3166_1, names: [plain(n), plain(c.name)] }; });
    }
    const short = COUNTRY_SHORT[want] || (want.length === 2 ? want.toUpperCase() : '');
    const hit = countries.find(c => c.code === short)
      || countries.find(c => c.names.includes(want))
      || countries.find(c => c.names.some(n => n.startsWith(want)))
      || countries.find(c => c.names.some(n => n.includes(want)));
    return hit ? hit.code : '';
  }

  const PAGE = 40, HOME_PAGE = 60;
  const SHELVES = {
    topvote: ['Top Voted', '/json/stations/topvote?hidebroken=true'],
    topclick: ['Most Played', '/json/stations/topclick?hidebroken=true'],
    lastclick: ['Recently Played', '/json/stations/lastclick?hidebroken=true'],
    lofi: ['Lo-Fi & Chill', '/json/stations/search?tag=lofi&order=votes&reverse=true&hidebroken=true'],
    jazz: ['Jazz', '/json/stations/search?tag=jazz&order=votes&reverse=true&hidebroken=true'],
    rock: ['Rock', '/json/stations/search?tag=rock&order=votes&reverse=true&hidebroken=true'],
    pop: ['Pop', '/json/stations/search?tag=pop&order=votes&reverse=true&hidebroken=true'],
    news: ['News & Talk', '/json/stations/search?tag=news&order=votes&reverse=true&hidebroken=true'],
  };

  const RB_FN = {
    async signedIn() { return true; },
    async account() { return { name: 'Radio Browser', handle: 'radio-browser.info' }; },
    async logout() { return true; },
    async playlists() { return []; },
    async liked() { return loadFavs(); },

    async findPage(q, filter, next) {
      const off = Number(next) || 0;
      const query = String(q || '').trim();
      if (filter === 'url') {
        if (off > 0 || !query) return { items: [], next: null };
        const uuid = extractRbUuid(query);
        if (uuid) {
          const list = await api(`/json/stations/byuuid?uuids=${encodeURIComponent(uuid)}`).catch(() => []);
          return { items: stations(list), next: null };
        }
        if (/^https?:\/\//i.test(query)) {
          const list = await api(`/json/stations/byurl?url=${encodeURIComponent(query)}`).catch(() => []);
          const found = stations(list);
          if (found.length) return { items: found, next: null };
          return { items: [urlStation(query, favSet())], next: null };
        }
        return { items: [], next: null };
      }
      let param = filter === 'tag' ? 'tag' : 'name', value = query;
      if (filter === 'country') {
        param = 'countrycode'; value = await countryCode(query);
        if (!value) return { items: [], next: null };
      }
      const list = await api(`/json/stations/search?${param}=${encodeURIComponent(value)}&order=votes&reverse=true&hidebroken=true&limit=${PAGE}&offset=${off}`);
      const items = stations(list);
      return { items, next: Array.isArray(list) && list.length >= PAGE ? String(off + PAGE) : null };
    },

    async home() {
      const shelves = await Promise.all(Object.entries(SHELVES).map(async ([id, [title, pathUrl]]) => {
        try {
          const list = await api(`${pathUrl}&limit=${HOME_PAGE}&offset=0`);
          return { title, items: stations(list), more: { id, params: null } };
        } catch {
          return { title, items: [], more: null };
        }
      }));
      return shelves.filter(s => s.items.length);
    },

    async shelfMore(id, _params, next) {
      const [type, at] = next ? String(next).split(':') : [String(id), String(HOME_PAGE)];
      const off = Number(at) || 0;
      const def = SHELVES[type];
      if (!def) throw new Error('unknown section');
      const list = await api(`${def[1]}&limit=${HOME_PAGE}&offset=${off}`);
      const items = stations(list);
      return { items, next: Array.isArray(list) && list.length >= HOME_PAGE ? `${type}:${off + HOME_PAGE}` : null };
    },

    async like(ids) {
      const favs = loadFavs();
      const have = new Set(favs.map(x => String(x.videoId)));
      for (const rawId of ids || []) {
        const id = String(rawId);
        if (have.has(id)) continue;
        if (id.startsWith('url:')) {
          const track = urlStation(id.slice(4), new Set([id]));
          if (track) { favs.unshift({ ...track, starred: true }); have.add(id); }
          continue;
        }
        let st = cache.get(id);
        if (!st) {
          const res = await api(`/json/stations/byuuid?uuids=${encodeURIComponent(id)}`).catch(() => []);
          st = Array.isArray(res) ? res[0] : null;
        }
        const track = station(st, new Set([id]));
        if (track) { favs.unshift({ ...track, starred: true }); have.add(id); }
      }
      saveFavs(favs);
      return true;
    },

    async unlike(ids) {
      const drop = new Set((ids || []).map(String));
      saveFavs(loadFavs().filter(x => !drop.has(String(x.videoId))));
      return true;
    },

    async stream(id) {
      onStream();
      const uuid = String(id);
      if (uuid.startsWith('url:')) {
        const streamUrl = uuid.slice(4);
        if (!/^https?:\/\//i.test(streamUrl)) throw new Error('Could not resolve radio stream URL.');
        const track = urlStation(streamUrl);
        const isHls = /\.m3u8(\?|$)/i.test(streamUrl);
        streams.set(uuid, { url: streamUrl, hls: isHls, name: track.title });
        if (streams.size > 200) streams.delete(streams.keys().next().value);
        return { url: streamUrl, hls: isHls, track };
      }
      let click = null;
      try { click = await api(`/json/url/${encodeURIComponent(uuid)}`); } catch {}
      let st = cache.get(uuid);
      if (!st) {
        const res = await api(`/json/stations/byuuid?uuids=${encodeURIComponent(uuid)}`).catch(() => []);
        st = Array.isArray(res) ? res[0] : null;
      }
      const streamUrl = click?.url || st?.url_resolved || st?.url || '';
      if (!/^https?:\/\//i.test(streamUrl)) throw new Error('Could not resolve radio stream URL.');
      const track = station(st) || {
        kind: 'track', videoId: uuid, url: '', type: '', title: click?.name || 'Radio Station',
        artists: ['Radio'], album: 'Live Radio', dur: 0, img: '', imgLarge: '',
      };
      const isHls = /\.m3u8(\?|$)/i.test(streamUrl) || Number(st?.hls) === 1;
      streams.set(uuid, { url: streamUrl, hls: isHls, name: st?.name || click?.name || '' });
      if (streams.size > 200) streams.delete(streams.keys().next().value);
      return { url: streamUrl, hls: isHls, track };
    },

    // the song on air on a station being played: { artist, title }, or null (no title in its
    // stream, only the station's name, an ad; an HLS station: none)
    async nowPlaying(id) {
      const uuid = String(id || ''), st = streams.get(uuid);
      if (!st || st.hls) return null;
      const kept = nowAt.get(uuid);
      if (kept && Date.now() - kept.at < 15000) return kept.v;
      const v = songOnAir(await icyTitle(st.url).catch(() => ''), st.name);
      nowAt.set(uuid, { at: Date.now(), v });
      if (nowAt.size > 200) nowAt.delete(nowAt.keys().next().value);
      return v;
    },
  };

  ipcMain.handle('rbapi', async (_e, fn, args) => {
    if (!Object.hasOwn(RB_FN, fn)) throw new Error('unknown Radio Browser call');
    return RB_FN[fn](...(Array.isArray(args) ? args : []));
  });
}

module.exports = { register, songOnAir, icyTitleFetch };
