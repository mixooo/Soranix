// radio-main.js (Radio, Radio Browser's stations): search, the home lists, a station's stream,
// favourites, and the song on air read from a station's own stream. Radio Browser's answers are
// stand-ins (fetch); the song on air comes from a small station on this computer (ICY metadata).
//   npm test
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');
const dns = require('dns');

const { register, songOnAir } = require('../radio-main.js');
const realFetch = globalThis.fetch;
// (no name lookups: the first fallback server is used)
dns.promises.resolve4 = async () => { throw new Error('offline'); };

// a Radio Browser stand-in: path -> answer (JSON), and what was asked
function radioBrowser(routes) {
  const asked = [];
  globalThis.fetch = async (url, opts = {}) => {
    const u = String(url);
    if (!u.includes('api.radio-browser.info')) return realFetch(url, opts);
    asked.push({ url: u, headers: opts.headers || {} });
    for (const [part, answer] of Object.entries(routes)) {
      if (u.includes(part)) {
        const v = typeof answer === 'function' ? answer(u) : answer;
        if (v instanceof Error) throw v;
        return { ok: true, status: 200, json: async () => v };
      }
    }
    return { ok: true, status: 200, json: async () => [] };
  };
  return asked;
}
test.afterEach(() => { globalThis.fetch = realFetch; });

function radio() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'soranix-radio-'));
  let handler;
  register({ handle: (name, fn) => { if (name === 'rbapi') handler = fn; } }, { getPath: () => dir });
  return { call: (fn, ...args) => handler(null, fn, args), dir };
}

const STATION = { stationuuid: 'st-1', name: 'Jazz FM', url: 'http://jazz.test/live', url_resolved: 'http://jazz.test/live.mp3', country: 'Netherlands', codec: 'MP3', bitrate: 128, tags: 'jazz,smooth', favicon: 'https://jazz.test/logo.png', homepage: 'https://jazz.test/' };

// ---------------------------------------------------------------- the song on air: the title

test('songOnAir: "Artist - Title" split, with any dash', () => {
  assert.deepEqual(songOnAir('Daft Punk - One More Time', 'Jazz FM'), { artist: 'Daft Punk', title: 'One More Time' });
  assert.deepEqual(songOnAir('Björk – Jóga', ''), { artist: 'Björk', title: 'Jóga' });
  assert.deepEqual(songOnAir('AC/DC — Back in Black', ''), { artist: 'AC/DC', title: 'Back in Black' });
});

test('songOnAir: a title without an artist is a title', () => {
  assert.deepEqual(songOnAir('Just a title', 'X'), { artist: '', title: 'Just a title' });
});

test('songOnAir: the station\'s own name or slogan, an ad, or nothing is no song', () => {
  for (const raw of ['Jazz FM', 'JAZZ FM - the best jazz', 'jazzfm', 'Advert: buy', 'Commercial break', 'STOP_AD_BREAK', 'AD BREAK', 'Ad-break 2', 'Spot 12', '', '  ', null])
    assert.equal(songOnAir(raw, 'Jazz FM'), null, JSON.stringify(raw));
});

test('songOnAir: a song that only looks like an ad is a song', () => {
  assert.deepEqual(songOnAir('Spotlight - Broken Bread', 'Jazz FM'), { artist: 'Spotlight', title: 'Broken Bread' });
  assert.deepEqual(songOnAir('Juice WRLD - Bad Breaks', 'Jazz FM'), { artist: 'Juice WRLD', title: 'Bad Breaks' });
});

test('songOnAir: titles in other alphabets aren\'t taken for empty', () => {
  assert.deepEqual(songOnAir('Кино - Группа крови', 'Радио'), { artist: 'Кино', title: 'Группа крови' });
  assert.deepEqual(songOnAir('宇多田ヒカル - First Love', 'J-Pop Radio'), { artist: '宇多田ヒカル', title: 'First Love' });
});

// ---------------------------------------------------------------- a station that sends its songs

// a station on this computer: `every` bytes of sound, then a title block, again and again
function station({ title = 'Nina Simone - Feeling Good', every = 1024, metadata = true, onlyFor = null } = {}) {
  const asked = [];
  const server = http.createServer((req, res) => {
    asked.push(req.headers);
    const wantsTitles = req.headers['icy-metadata'] === '1' && (!onlyFor || String(req.headers['user-agent']).startsWith(onlyFor));
    res.writeHead(200, { 'Content-Type': 'audio/mpeg', ...(metadata && wantsTitles ? { 'icy-metaint': String(every) } : {}) });
    const meta = Buffer.from(`StreamTitle='${title}';`);
    const blocks = Math.ceil(meta.length / 16), block = Buffer.alloc(1 + blocks * 16);
    block[0] = blocks; meta.copy(block, 1);
    let n = 0;
    const send = () => {
      if (res.destroyed || n++ > 50) return res.end();
      // (the sound, and its title block split across writes, as real streams arrive)
      res.write(Buffer.alloc(every, 0x55));
      if (metadata && wantsTitles) { res.write(block.subarray(0, 5)); setTimeout(() => { if (!res.destroyed) res.write(block.subarray(5)); setTimeout(send, 5); }, 5); }
      else setTimeout(send, 5);
    };
    send();
  });
  return new Promise(r => server.listen(0, '127.0.0.1', () => r({ url: `http://127.0.0.1:${server.address().port}/live`, asked, close: () => { server.closeAllConnections?.(); server.close(); } })));
}
async function playing(rb, s, extra = {}) {
  radioBrowser({ '/json/url/': { ok: true, url: s.url, name: 'Jazz FM' }, '/json/stations/byuuid': [{ ...STATION, url_resolved: s.url, ...extra }] });
  return rb.call('stream', 'st-1');
}

test('nowPlaying: the song read from the station\'s own stream', async () => {
  const s = await station();
  try {
    const rb = radio();
    await playing(rb, s);
    assert.deepEqual(await rb.call('nowPlaying', 'st-1'), { artist: 'Nina Simone', title: 'Feeling Good' });
    assert.equal(s.asked[0]['icy-metadata'], '1', 'asked for the titles');
    assert.match(s.asked[0]['user-agent'], /^Soranix\//, 'as Soranix (some stations send no titles to other names)');
  } finally { s.close(); }
});

test('nowPlaying: asked at most every 15 seconds', async () => {
  const s = await station();
  try {
    const rb = radio();
    await playing(rb, s);
    await rb.call('nowPlaying', 'st-1');
    await rb.call('nowPlaying', 'st-1');
    assert.equal(s.asked.length, 1);
  } finally { s.close(); }
});

test('nowPlaying: a station that sends only its name, or no titles at all, has no song', async () => {
  const named = await station({ title: 'Jazz FM' }), silent = await station({ metadata: false });
  try {
    const a = radio(); await playing(a, named);
    assert.equal(await a.call('nowPlaying', 'st-1'), null);
    const b = radio(); await playing(b, silent);
    assert.equal(await b.call('nowPlaying', 'st-1'), null);
  } finally { named.close(); silent.close(); }
});

test('nowPlaying: titles only for some players\' names: Soranix\'s gets them', async () => {
  const s = await station({ onlyFor: 'Soranix/' });
  try {
    const rb = radio(); await playing(rb, s);
    assert.equal((await rb.call('nowPlaying', 'st-1')).title, 'Feeling Good');
  } finally { s.close(); }
});

test('nowPlaying: an HLS station, one never played, or one that can\'t be reached: no song', async () => {
  const rb = radio();
  radioBrowser({ '/json/url/': { url: 'https://hls.test/live.m3u8' }, '/json/stations/byuuid': [{ ...STATION, url_resolved: 'https://hls.test/live.m3u8', hls: 1 }] });
  assert.equal((await rb.call('stream', 'st-1')).hls, true);
  assert.equal(await rb.call('nowPlaying', 'st-1'), null);
  assert.equal(await rb.call('nowPlaying', 'never-played'), null);
  const gone = radio();
  radioBrowser({ '/json/url/': { url: 'http://127.0.0.1:1/nothing' }, '/json/stations/byuuid': [{ ...STATION, url_resolved: 'http://127.0.0.1:1/nothing' }] });
  await gone.call('stream', 'st-1');
  assert.equal(await gone.call('nowPlaying', 'st-1'), null);
});

// ---------------------------------------------------------------- Radio Browser: stations

test('stream: the station\'s address (its click address first), as a track', async () => {
  const rb = radio();
  const asked = radioBrowser({ '/json/url/': { ok: true, url: 'http://click.test/a.mp3', name: 'Jazz FM' }, '/json/stations/byuuid': [STATION] });
  const s = await rb.call('stream', 'st-1');
  assert.equal(s.url, 'http://click.test/a.mp3');
  assert.equal(s.hls, false);
  assert.equal(s.track.title, 'Jazz FM');
  assert.equal(s.track.dur, 0, 'live: no length');
  assert.match(asked[0].headers['User-Agent'], /^Soranix\//);
});

test('stream: a station with no web address can\'t be played', async () => {
  const rb = radio();
  radioBrowser({ '/json/url/': new Error('no'), '/json/stations/byuuid': [{ ...STATION, url: 'rtsp://x', url_resolved: '' }] });
  await assert.rejects(rb.call('stream', 'st-1'), /Could not resolve radio stream URL/);
});

test('search: stations by name, as tracks with their country and details', async () => {
  const rb = radio();
  const asked = radioBrowser({ '/json/stations/search': [STATION, { stationuuid: 'st-2', name: 'No address', url: '' }] });
  const r = await rb.call('findPage', 'jazz', 'all');
  assert.equal(r.items.length, 1, 'a station without an address is left out');
  const t = r.items[0];
  assert.equal(t.title, 'Jazz FM');
  assert.deepEqual(t.artists, ['Netherlands']);
  assert.equal(t.album, 'MP3 • 128 kbps • jazz');
  assert.equal(t.img, 'https://jazz.test/logo.png');
  assert.equal(t.link, 'https://jazz.test/');
  assert.equal(r.next, null, 'fewer than a page: no more');
  assert.match(asked[0].url, /name=jazz&/);
});

test('search: by genre, and by country in everyday names', async () => {
  const rb = radio();
  const asked = radioBrowser({ '/json/countries': [{ iso_3166_1: 'GB', name: 'The United Kingdom Of Great Britain And Northern Ireland' }, { iso_3166_1: 'KR', name: 'Republic Of Korea' }], '/json/stations/search': [STATION] });
  await rb.call('findPage', 'smooth', 'tag');
  assert.match(asked.pop().url, /tag=smooth/);
  await rb.call('findPage', 'uk', 'country');
  assert.match(asked.pop().url, /countrycode=GB/);
  await rb.call('findPage', 'south korea', 'country');
  assert.match(asked.pop().url, /countrycode=KR/);
  assert.deepEqual(await rb.call('findPage', 'atlantis', 'country'), { items: [], next: null });
});

test('search: a full page has a next page', async () => {
  const rb = radio();
  radioBrowser({ '/json/stations/search': Array.from({ length: 40 }, (_, i) => ({ ...STATION, stationuuid: 's' + i })) });
  assert.equal((await rb.call('findPage', 'jazz', 'all')).next, '40');
});

test('home: its lists, the empty ones left out; and more of one', async () => {
  const rb = radio();
  radioBrowser({ 'topvote': [STATION], 'tag=jazz': [STATION], 'topclick': new Error('down') });
  const home = await rb.call('home');
  assert.deepEqual(home.map(s => s.title), ['Top Voted', 'Jazz']);
  const more = await rb.call('shelfMore', 'jazz', null, null);
  assert.equal(more.items.length, 1);
  await assert.rejects(rb.call('shelfMore', 'nonsense', null, null), /unknown section/);
});

test('Radio Browser down on one server: the next one', async () => {
  const rb = radio();
  let n = 0;
  globalThis.fetch = async url => { n++; if (String(url).includes('de1.')) throw new Error('down'); return { ok: true, status: 200, json: async () => [STATION] }; };
  assert.equal((await rb.call('findPage', 'jazz', 'all')).items.length, 1);
  assert.ok(n >= 2);
});

test('Radio Browser down everywhere: says so', async () => {
  const rb = radio();
  globalThis.fetch = async () => ({ ok: false, status: 503, json: async () => ({}) });
  await assert.rejects(rb.call('findPage', 'jazz', 'all'), /Radio Browser answered 503/);
});

// ---------------------------------------------------------------- favourites

test('favourites: liked, kept (radio.json), and unliked', async () => {
  const rb = radio();
  radioBrowser({ '/json/stations/search': [STATION], '/json/stations/byuuid': [{ ...STATION, stationuuid: 'st-9', name: 'Other' }] });
  await rb.call('findPage', 'jazz', 'all');
  assert.equal(await rb.call('like', ['st-1', 'st-9']), true);
  assert.deepEqual((await rb.call('liked')).map(s => s.title), ['Other', 'Jazz FM']);
  assert.equal((await rb.call('findPage', 'jazz', 'all')).items[0].starred, true, 'a liked station is starred in lists');
  assert.ok(JSON.parse(fs.readFileSync(path.join(rb.dir, 'radio.json'), 'utf8')).favorites.length === 2);
  await rb.call('like', ['st-1']);
  assert.equal((await rb.call('liked')).length, 2, 'liked twice: once');
  await rb.call('unlike', ['st-1']);
  assert.deepEqual((await rb.call('liked')).map(s => s.title), ['Other']);
});

test('findPage (url): Radio Browser UUID link and direct stream URL', async () => {
  const rb = radio();
  const uuid = '7297d926-c866-4fb3-87eb-11703ae8d108';
  const asked = radioBrowser({
    '/json/stations/byuuid': [{ ...STATION, stationuuid: uuid, name: 'Kool FM' }],
    '/json/stations/byurl': [],
  });
  const byUuid = await rb.call('findPage', `https://www.radio-browser.info/history/${uuid}`, 'url');
  assert.equal(byUuid.items.length, 1);
  assert.equal(byUuid.items[0].videoId, uuid);
  assert.equal(byUuid.items[0].title, 'Kool FM');
  assert.ok(asked[0].url.includes(`/json/stations/byuuid?uuids=${uuid}`));

  const streamUrl = 'https://stream.example.com/live.m3u8';
  const direct = await rb.call('findPage', streamUrl, 'url');
  assert.equal(direct.items.length, 1);
  assert.equal(direct.items[0].videoId, `url:${streamUrl}`);
  assert.equal(direct.items[0].title, 'stream.example.com/live.m3u8');

  const played = await rb.call('stream', `url:${streamUrl}`);
  assert.equal(played.url, streamUrl);
  assert.equal(played.hls, true);
  assert.equal(await rb.call('like', [`url:${streamUrl}`]), true);
  assert.equal((await rb.call('liked'))[0].videoId, `url:${streamUrl}`);
});

test('the account calls, and unknown ones', async () => {
  const rb = radio();
  assert.equal(await rb.call('signedIn'), true);
  assert.equal((await rb.call('account')).name, 'Radio Browser');
  assert.equal(await rb.call('logout'), true);
  assert.deepEqual(await rb.call('playlists'), []);
  await assert.rejects(rb.call('constructor'), /unknown Radio Browser call/);
});
