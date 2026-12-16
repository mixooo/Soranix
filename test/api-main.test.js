// api-main.js (the local API): who may use it, its requests, and the settings. The player is a
// stand-in; the server is a real one on this computer, on a free port.
//   npm test
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');
const { EventEmitter } = require('events');

const { register, createApi, pageAsker } = require('../api-main.js');

const TOKEN = 'a'.repeat(64);
// a request, with any headers (fetch doesn't let you set Host or Origin)
function call(srv, method, url, { headers = {}, body, token = TOKEN } = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port: srv.address().port, method, path: url, headers: { ...(token ? { Authorization: 'Bearer ' + token } : {}), ...headers } }, res => {
      let s = ''; res.on('data', d => (s += d)); res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body: JSON.parse(s) }));
    });
    req.on('error', reject); req.end(body);
  });
}
async function server(t, answer = () => ({})) {
  const asked = [];
  const srv = await createApi({ port: 0, token: () => TOKEN, ask: async (...a) => { asked.push(a); return answer(...a); } });
  t.after(() => { srv.close(); srv.closeAllConnections(); });
  return { srv, asked };
}

test('only this computer can connect', async t => {
  const { srv } = await server(t);
  assert.equal(srv.address().address, '127.0.0.1');
});

test('no token or a wrong one: refused, and the player isn\'t asked', async t => {
  const { srv, asked } = await server(t);
  for (const token of ['', 'b'.repeat(64), TOKEN + 'a', 'a']) {
    const r = await call(srv, 'POST', '/api/v1/next', { token });
    assert.equal(r.status, 401); assert.equal(r.body.error, 'unauthorized');
  }
  assert.equal((await call(srv, 'GET', '/api/v1/status?token=' + TOKEN, { token: '' })).status, 401, 'not in the address');
  assert.deepEqual(asked, []);
});

test('an empty saved token lets nobody in', async t => {
  const srv = await createApi({ port: 0, token: () => '', ask: async () => ({}) });
  t.after(() => { srv.close(); srv.closeAllConnections(); });
  assert.equal((await call(srv, 'GET', '/api/v1/status', { token: '' })).status, 401);
  assert.equal((await call(srv, 'GET', '/api/v1/status', { token: '', headers: { Authorization: 'Bearer ' } })).status, 401);
});

test('web pages are refused, even with the token', async t => {
  const { srv, asked } = await server(t);
  for (const Origin of ['https://evil.test', 'null', 'http://127.0.0.1:8888']) {
    const r = await call(srv, 'POST', '/api/v1/next', { headers: { Origin } });
    assert.equal(r.status, 403); assert.equal(r.headers['access-control-allow-origin'], undefined);
  }
  assert.equal((await call(srv, 'GET', '/api/v1/status', { headers: { Host: 'evil.test:' + srv.address().port } })).status, 403, 'another name for this computer (DNS rebinding)');
  assert.deepEqual(asked, []);
});

test('localhost works as 127.0.0.1 does', async t => {
  const { srv } = await server(t, () => ({ status: { state: 'stopped' } }));
  assert.equal((await call(srv, 'GET', '/api/v1/status', { headers: { Host: 'localhost:' + srv.address().port } })).status, 200);
});

test('status: the player\'s answer as it is', async t => {
  const status = { state: 'playing', track: { title: 'Señorita', artists: ['A'] }, volume: 70 };
  const { srv } = await server(t, () => ({ status }));
  const r = await call(srv, 'GET', '/api/v1/status');
  assert.equal(r.status, 200); assert.deepEqual(r.body, status);
  assert.equal(r.headers['cache-control'], 'no-store');
});

test('the buttons', async t => {
  const { srv, asked } = await server(t);
  const all = ['play', 'pause', 'toggle', 'stop', 'next', 'prev'];
  for (const c of all) { const r = await call(srv, 'POST', '/api/v1/' + c); assert.equal(r.status, 200); assert.deepEqual(r.body, { ok: true }); }
  assert.deepEqual(asked.map(a => a[0]), all);
});

test('a button needs POST, status needs GET, anything else isn\'t there', async t => {
  const { srv, asked } = await server(t);
  const r = await call(srv, 'GET', '/api/v1/next');
  assert.equal(r.status, 405); assert.equal(r.headers.allow, 'POST');
  assert.equal((await call(srv, 'POST', '/api/v1/status')).status, 405);
  for (const u of ['/', '/api/v1/', '/api/v1/eject', '/api/v1/constructor', '/api/v2/next']) assert.equal((await call(srv, 'POST', u)).status, 404, u);
  assert.deepEqual(asked, []);
});

test('volume: a number from 0 to 100', async t => {
  const { srv, asked } = await server(t);
  for (const v of [0, 42, 100]) assert.equal((await call(srv, 'POST', '/api/v1/volume', { body: JSON.stringify({ volume: v }) })).status, 200);
  assert.deepEqual(asked, [['volume', 0], ['volume', 42], ['volume', 100]]);
  for (const body of ['{"volume":101}', '{"volume":-1}', '{"volume":"50"}', '{"volume":null}', '{}', 'null', '']) assert.equal((await call(srv, 'POST', '/api/v1/volume', { body })).status, 400, body);
  assert.equal((await call(srv, 'POST', '/api/v1/volume', { body: '{' })).body.error, 'invalid_json');
  assert.equal((await call(srv, 'POST', '/api/v1/volume', { body: 'x'.repeat(5000) })).status, 413);
  assert.equal(asked.length, 3);
});

test('the player can\'t: the reason, with its own status', async t => {
  let error; const { srv } = await server(t, () => ({ error }));
  for (const [e, status] of [['player_not_ready', 503], ['nothing_to_play', 409], ['timeout', 504], ['player_error', 500], ['other', 500]]) {
    error = e; const r = await call(srv, 'POST', '/api/v1/play');
    assert.equal(r.status, status); assert.equal(r.body.error, e);
  }
});

// ---------------------------------------------------------------- the questions to the page

function fakePage(reply) {
  const ipc = new EventEmitter(); const handlers = {}; ipc.handle = (n, fn) => { handlers[n] = fn; };
  const page = { send: (_ch, id, command, value) => reply?.(id, command, value, (answer, sender = page) => ipc.emit('api-answer', { sender }, id, answer)) };
  return { ipc, page, set: (fn, sender = page) => handlers.api({ sender }, fn) };
}

test('each answer goes to its own question, whatever the order', async () => {
  const waiting = [];
  const { ipc, page } = fakePage((_id, command, _v, answer) => waiting.push(() => answer({ status: command })));
  const ask = pageAsker(ipc, () => page);
  const a = ask('one'), b = ask('two');
  waiting.reverse().forEach(f => f());
  assert.deepEqual(await Promise.all([a, b]), [{ status: 'one' }, { status: 'two' }]);
});

test('no page, a page that doesn\'t answer, and an answer from another window', async () => {
  assert.deepEqual(await pageAsker(new EventEmitter(), () => null)('play'), { error: 'page_not_ready' });
  const { ipc, page } = fakePage((_id, _c, _v, answer) => answer({ status: 'fake' }, {}));
  assert.deepEqual(await pageAsker(ipc, () => page, 20)('status'), { error: 'timeout' });
});

// ---------------------------------------------------------------- Settings > Local API

function settings(t, { saved, port = 0 } = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'soranix-api-')), file = path.join(dir, 'api.json'), copied = [];
  if (saved !== undefined) fs.writeFileSync(file, saved);
  const f = fakePage((_id, c, _v, answer) => answer(c === 'status' ? { status: { state: 'stopped' } } : {}));
  const api = register(f.ipc, { getPath: () => dir, getVersion: () => '1.2.3' }, { page: () => f.page, copy: s => copied.push(s), port });
  t.after(async () => { await f.set('off'); fs.rmSync(dir, { recursive: true, force: true }); });
  return { ...f, api, copied, read: () => JSON.parse(fs.readFileSync(file, 'utf8')) };
}
const get = (url, token) => fetch(url + '/status', { headers: { Authorization: 'Bearer ' + token } }).then(r => r.status);

test('off until turned on; on makes a token, and the page never sees it', async t => {
  const s = settings(t);
  assert.equal((await s.set('get')).running, false);
  const on = await s.set('on');
  assert.equal(on.running, true); assert.match(s.read().token, /^[0-9a-f]{64}$/);
  assert.ok(!JSON.stringify(on).includes(s.read().token));
  assert.equal(await get(on.url, s.read().token), 200);
  await s.set('copy-token'); assert.deepEqual(s.copied, [s.read().token]);
  assert.equal((await s.set('off')).running, false);
  await assert.rejects(get(on.url, s.read().token));
});

test('MCP: what to paste in each agent, with the token, copied by main.js', async t => {
  const s = settings(t); const on = await s.set('on'); const token = s.read().token;
  assert.match(on.mcp, /^http:\/\/127\.0\.0\.1:\d+\/mcp$/); assert.ok(!JSON.stringify(on).includes(token));
  for (const agent of ['claude', 'copilot', 'gemini', 'codex', 'json']) {
    const r = await s.set('copy-mcp:' + agent);
    assert.ok(!JSON.stringify(r).includes(token), 'the page never sees it');
    assert.ok(s.copied.at(-1).includes(on.mcp) && s.copied.at(-1).includes('Bearer ' + token), agent);
  }
  assert.equal(s.copied[0], `claude mcp add --transport http soranix ${on.mcp} --header "Authorization: Bearer ${token}"`);
  const n = s.copied.length;
  for (const agent of ['nope', 'toString', '__proto__', '']) await s.set('copy-mcp:' + agent);
  assert.equal(s.copied.length, n, 'an agent we don\'t know: nothing copied');
});

test('a new token: the old one stops working at once', async t => {
  const s = settings(t); const { url } = await s.set('on'); const old = s.read().token;
  await s.set('new-token');
  assert.notEqual(s.read().token, old);
  assert.equal(await get(url, old), 401); assert.equal(await get(url, s.read().token), 200);
});

test('on is remembered, with the same token; a damaged file is off', async t => {
  const s = settings(t, { saved: JSON.stringify({ on: true, token: TOKEN }) }); await s.api.ready();
  assert.equal(s.api.state().running, true); assert.equal(await get(s.api.state().url, TOKEN), 200);
  const bad = settings(t, { saved: '{oops' }); await bad.api.ready();
  assert.equal(bad.api.state().running, false);
});

test('the port is taken: said so, and nothing runs', async t => {
  const other = http.createServer(); await new Promise(r => other.listen(0, '127.0.0.1', r)); t.after(() => other.close());
  const r = await settings(t, { port: other.address().port }).set('on');
  assert.equal(r.running, false); assert.equal(r.error, 'port');
});

test('quick on / off / on: ends on; another window can\'t change it', async t => {
  const s = settings(t);
  s.set('on'); s.set('off'); assert.equal((await s.set('on')).running, true);
  assert.equal(await s.set('off', {}), null);
  assert.equal((await s.set('get')).running, true);
});

test('LAN mode: private IP Host allowed with token, external Host and Origin still refused', async t => {
  const srv = await createApi({ token: () => TOKEN, ask: async () => ({ status: { state: 'playing' } }), port: 0, lan: true });
  t.after(() => { srv.close(); srv.closeAllConnections(); });
  const port = srv.address().port;
  assert.equal((await call(srv, 'GET', '/api/v1/status', { headers: { Host: `192.168.0.179:${port}` } })).status, 200);
  assert.equal((await call(srv, 'GET', '/api/v1/status', { headers: { Host: `evil.com:${port}` } })).status, 403);
  assert.equal((await call(srv, 'GET', '/api/v1/status', { headers: { Host: `192.168.0.179:${port}`, Origin: 'http://192.168.0.179' } })).status, 403);
});

test('seek, shuffle and repeat: validation and forwarding', async t => {
  const { srv, asked } = await server(t);
  assert.equal((await call(srv, 'POST', '/api/v1/seek', { body: JSON.stringify({ position_ms: 12000 }) })).status, 200);
  assert.equal((await call(srv, 'POST', '/api/v1/seek', { body: JSON.stringify({ position_ms: -5 }) })).status, 400);
  assert.equal((await call(srv, 'POST', '/api/v1/shuffle', { body: JSON.stringify({ shuffle: true }) })).status, 200);
  assert.equal((await call(srv, 'POST', '/api/v1/shuffle', { body: JSON.stringify({ shuffle: 'yes' }) })).status, 400);
  assert.equal((await call(srv, 'POST', '/api/v1/repeat', { body: JSON.stringify({ repeat: 'all' }) })).status, 200);
  assert.equal((await call(srv, 'POST', '/api/v1/repeat', { body: JSON.stringify({ repeat: 'invalid' }) })).status, 400);
  assert.deepEqual(asked, [['seek', 12000], ['shuffle', true], ['repeat', 'all']]);
});

test('cover: returns 404 when no cover, proxies image bytes when available', async t => {
  const imgBytes = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
  const imgSrv = http.createServer((_req, res) => {
    res.writeHead(200, { 'Content-Type': 'image/png' });
    res.end(imgBytes);
  });
  await new Promise(r => imgSrv.listen(0, '127.0.0.1', r));
  t.after(() => imgSrv.close());

  let cover = null;
  const { srv } = await server(t, () => ({ status: { track: cover ? { cover } : null } }));
  assert.equal((await call(srv, 'GET', '/api/v1/cover')).status, 404);

  cover = `http://127.0.0.1:${imgSrv.address().port}/art.png`;
  const res = await new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port: srv.address().port, path: '/api/v1/cover', headers: { Authorization: `Bearer ${TOKEN}` } }, r => {
      const chunks = []; r.on('data', d => chunks.push(d));
      r.on('end', () => resolve({ status: r.statusCode, type: r.headers['content-type'], body: Buffer.concat(chunks) }));
    });
    req.on('error', reject); req.end();
  });
  assert.equal(res.status, 200);
  assert.equal(res.type, 'image/png');
  assert.deepEqual(res.body, imgBytes);
});
