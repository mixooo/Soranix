/* Soranix: the local API (Settings > Local API), so scripts, home automation and AI agents on this
   computer can see what plays and press the player's buttons. Off until you turn it on.

     GET  /api/v1/status                         what plays, the position, the volume
     POST /api/v1/play | pause | toggle | stop | next | prev
     POST /api/v1/volume   {"volume": 0-100}
     POST /mcp                                   the same, for AI agents (MCP): mcp-main.js

   Every request needs the token:  Authorization: Bearer <token>
   Only this computer can connect (127.0.0.1), and web pages can't use it: a request with an Origin
   (a page in a browser), or sent to another name than this computer's, is refused.
   The player lives in the page: api.js answers there, main.js only carries the question (ask). */
const fs = require('fs');
const http = require('http');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const mcp = require('./mcp-main');

const PORT = 8889;
const COMMANDS = ['play', 'pause', 'toggle', 'stop', 'next', 'prev'];
const VALUE_COMMANDS = ['volume', 'seek', 'shuffle', 'repeat'];
const MAX_BODY = 4096;
const MCP_MAX_BODY = 65536;   // (an MCP client says who it is and what it can do in every request)
// the page's refusals, as HTTP answers
const STATUS = { player_not_ready: 503, nothing_to_play: 409, player_error: 500, page_not_ready: 503, timeout: 504 };

const newToken = () => crypto.randomBytes(32).toString('hex');
const digest = s => crypto.createHash('sha256').update(String(s)).digest();
// (compared as digests: the time it takes says nothing about the token)
const sameToken = (a, b) => !!a && !!b && crypto.timingSafeEqual(digest(a), digest(b));

class ApiError extends Error {
  constructor(status, code, headers = {}) { super(code); Object.assign(this, { status, code, headers }); }
}

function readJson(req, max = MAX_BODY) {
  return new Promise((resolve, reject) => {
    let size = 0; const parts = [];
    req.on('data', d => {
      size += d.length;
      if (size <= max) parts.push(d);
    });
    req.on('error', reject);
    req.on('end', () => {
      if (size > max) return reject(new ApiError(413, 'body_too_large'));
      try { resolve(JSON.parse(Buffer.concat(parts).toString('utf8') || '{}')); }
      catch { reject(new ApiError(400, 'invalid_json')); }
    });
  });
}

// One request: what to answer ({ status, body }; no body: nothing to say), or an ApiError.
// ask(command, value) puts it to the player.
function isLanHost(host, port) {
  if (typeof host !== 'string') return false;
  const m = /^(.+):(\d+)$/.exec(host.trim());
  if (!m || Number(m[2]) !== port) return false;
  const name = m[1].toLowerCase();
  if (name === os.hostname().toLowerCase() || name.endsWith('.local')) return true;
  const ip = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(name);
  if (!ip) return false;
  const [a, b] = [Number(ip[1]), Number(ip[2])];
  return a === 10 || a === 127 || (a === 192 && b === 168) || (a === 172 && b >= 16 && b <= 31) || (a === 169 && b === 254);
}
async function route(req, { token, port, ask, version, lan = false }) {
  const localHost = [`127.0.0.1:${port}`, `localhost:${port}`, `[::1]:${port}`].includes(req.headers.host);
  if (req.headers.origin !== undefined || (!localHost && !(lan && isLanHost(req.headers.host, port)))) throw new ApiError(403, 'forbidden');
  const given = /^Bearer (\S+)$/i.exec(req.headers.authorization || '')?.[1];
  if (!sameToken(given, token)) throw new ApiError(401, 'unauthorized', { 'WWW-Authenticate': 'Bearer' });

  const url = req.url.split('?')[0];
  if (url === '/mcp') {
    if (req.method !== 'POST') throw new ApiError(405, 'method_not_allowed', { Allow: 'POST' });
    let msg;
    try { msg = await readJson(req, MCP_MAX_BODY); }
    catch (e) {
      if (e.code !== 'invalid_json') throw e;
      return { status: 400, body: { jsonrpc: '2.0', id: null, error: { code: -32700, message: 'Parse error' } } };
    }
    return mcp.answer(msg, req.headers, { ask, buttons: COMMANDS, version });
  }
  const name = /^\/api\/v1\/([a-z]+)$/.exec(url)?.[1];
  const method = name === 'status' || name === 'cover' ? 'GET' : VALUE_COMMANDS.includes(name) || COMMANDS.includes(name) ? 'POST' : null;
  if (!method) throw new ApiError(404, 'not_found');
  if (req.method !== method) throw new ApiError(405, 'method_not_allowed', { Allow: method });

  if (name === 'cover') {
    const answer = await ask('status');
    if (answer?.error) throw new ApiError(STATUS[answer.error] || 500, answer.error);
    const coverUrl = answer.status?.track?.cover;
    if (!coverUrl || !/^https?:\/\//i.test(coverUrl)) throw new ApiError(404, 'no_cover');
    let r;
    try { r = await fetch(coverUrl, { signal: AbortSignal.timeout(8000) }); }
    catch { throw new ApiError(502, 'cover_fetch_failed'); }
    if (!r.ok) throw new ApiError(404, 'no_cover');
    const contentType = r.headers.get('content-type') || 'image/jpeg';
    if (!/^image\//i.test(contentType)) throw new ApiError(404, 'no_cover');
    return { status: 200, raw: Buffer.from(await r.arrayBuffer()), contentType };
  }

  let value;
  if (name === 'volume') {
    value = (await readJson(req))?.volume;
    if (typeof value !== 'number' || !(value >= 0 && value <= 100)) throw new ApiError(400, 'volume_must_be_0_to_100');
  } else if (name === 'seek') {
    value = (await readJson(req))?.position_ms;
    if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) throw new ApiError(400, 'position_ms_must_be_non_negative');
  } else if (name === 'shuffle') {
    value = (await readJson(req))?.shuffle;
    if (typeof value !== 'boolean') throw new ApiError(400, 'shuffle_must_be_boolean');
  } else if (name === 'repeat') {
    value = (await readJson(req))?.repeat;
    if (!['off', 'all', 'one'].includes(value)) throw new ApiError(400, 'repeat_must_be_off_all_or_one');
  }
  const answer = await ask(name, value);
  if (answer?.error) throw new ApiError(STATUS[answer.error] || 500, answer.error);
  return { status: 200, body: name === 'status' ? answer.status : { ok: true } };
}

function createApi({ token, ask, port = PORT, version = '', lan = false }) {
  const srv = http.createServer(async (req, res) => {
    const send = (status, body, headers = {}) => {
      res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store', ...headers });
      res.end(body === undefined ? undefined : JSON.stringify(body));
    };
    try {
      const r = await route(req, { token: token(), port: srv.address()?.port, ask, version, lan });
      if (r.raw !== undefined) {
        res.writeHead(r.status, { 'Content-Type': r.contentType || 'application/octet-stream', 'Content-Length': r.raw.length, 'Cache-Control': 'no-store' });
        return res.end(r.raw);
      }
      send(r.status, r.body);
    }
    catch (e) {
      if (!(e instanceof ApiError)) console.error('[api]', e);
      if (!res.headersSent) send(e.status || 500, { error: e.code && e instanceof ApiError ? e.code : 'player_error' }, e.headers);
    }
  });
  return new Promise((resolve, reject) => {
    srv.once('error', reject);
    srv.listen(port, lan ? '0.0.0.0' : '127.0.0.1', () => resolve(srv));
  });
}

/* The question goes to the page and its answer comes back by its number. Nothing within 5 seconds
   (the page reloads when you switch services): { error: 'timeout' }. */
function pageAsker(ipcMain, page, wait = 5000) {
  let last = 0; const open = new Map();
  ipcMain.on('api-answer', (e, id, answer) => { if (e.sender === page()) open.get(id)?.(answer || {}); });
  return (command, value) => new Promise(resolve => {
    const to = page();
    if (!to) return resolve({ error: 'page_not_ready' });
    const id = ++last;
    const done = answer => { clearTimeout(timer); open.delete(id); resolve(answer); };
    const timer = setTimeout(() => done({ error: 'timeout' }), wait);
    open.set(id, done);
    to.send('api-ask', id, command, value);
  });
}

/* page(): the player page's webContents, or null. copy(text): puts it on the clipboard (the page
   itself never gets the token). */
function register(ipcMain, app, { page, copy, port = PORT }) {
  const FILE = path.join(app.getPath('userData'), 'api.json');
  let cfg = {}; try { cfg = JSON.parse(fs.readFileSync(FILE, 'utf8')) || {}; } catch {}
  cfg = { on: cfg.on === true, lan: cfg.lan === true, token: /^[0-9a-f]{64}$/.test(cfg.token) ? cfg.token : '' };
  const save = () => fs.writeFileSync(FILE, JSON.stringify(cfg, null, 1), { mode: 0o600 });
  const ask = pageAsker(ipcMain, page);
  let srv = null, srvLan = false, error = '', work = Promise.resolve();

  async function apply() {
    error = '';
    if (srv && (!cfg.on || srvLan !== cfg.lan)) {
      const s = srv; srv = null;
      await new Promise(r => { s.close(r); s.closeAllConnections(); });
    }
    if (cfg.on && !srv) {
      try { srv = await createApi({ token: () => cfg.token, ask, port, version: app.getVersion(), lan: cfg.lan }); srvLan = cfg.lan; }
      catch (e) { error = e.code === 'EADDRINUSE' ? 'port' : 'failed'; console.error('[api] not started:', e.message); }
    }
  }
  const lanIp = () => {
    for (const list of Object.values(os.networkInterfaces())) {
      for (const i of list || []) if (i.family === 'IPv4' && !i.internal) return i.address;
    }
    return '127.0.0.1';
  };
  const base = () => `http://127.0.0.1:${srv?.address()?.port || port}`;
  const lanBase = () => `http://${lanIp()}:${srv?.address()?.port || port}`;
  const state = () => ({ on: cfg.on, lan: cfg.lan, running: !!srv, error, url: base() + '/api/v1', lanUrl: lanBase() + '/api/v1', mcp: base() + '/mcp' });
  async function set(fn) {
    if (fn === 'on' || fn === 'off') {
      cfg.on = fn === 'on';
      if (cfg.on && !cfg.token) cfg.token = newToken();
      save(); await apply();
    } else if (fn === 'lan-on' || fn === 'lan-off') {
      cfg.lan = fn === 'lan-on';
      save(); await apply();
    } else if (fn === 'new-token') { cfg.token = newToken(); save(); }
    else if (fn === 'copy-token') { if (cfg.token) copy(cfg.token); }
    else if (/^copy-mcp:/.test(fn)) { const text = mcp.setup(fn.slice(9), base() + '/mcp', cfg.token); if (text) copy(text); }
    return state();
  }
  // (one at a time: a quick on / off / on ends as the last one asked)
  ipcMain.handle('api', (e, fn) => {
    if (e.sender !== page()) return null;
    return (work = work.catch(() => {}).then(() => set(fn)));
  });
  work = apply();
  return { state, ready: () => work };
}

module.exports = { register, createApi, pageAsker, PORT };
