/* Soranix for Android: runs the desktop app's service code (navidrome-main.js, plex-main.js) as it
   is, in the page. Those files were written for the desktop's Node side; the few Node and
   Electron pieces they use are stood in for here:
   - fs: their one settings file (navidrome.json, plex.json), kept locked with a key in Android's
     keystore (SoranixNative.keep / read / forget), loaded before the service starts;
   - crypto: MD5 (Subsonic's login token), random bytes, random UUIDs;
   - fetch: made by Android (CapacitorHttp), so any server can be asked (your own server's http
     address too, which the page itself may not ask);
   - safeStorage: nothing more to lock (the whole file is locked in the keystore);
   - shell.openExternal: the phone's browser (Plex's sign-in page).
   Links they give the player (songs, cover art) go through the app's relay when the page can't
   use them directly (plain http, or no cross-site header for the equalizer). */
(() => {
  const P = () => window.Capacitor?.Plugins || {};
  const N = () => P().SoranixNative;

  // ---- Buffer, the little of it they use
  const B64 = { enc: s => btoa(s), dec: s => atob(s) };
  class Buf {
    constructor(bytes) { this.bytes = bytes; this.length = bytes.length; }
    static from(v, enc) {
      if (v instanceof Buf) return new Buf(v.bytes.slice());
      if (v instanceof Uint8Array || Array.isArray(v)) return new Buf(new Uint8Array(v));
      const s = String(v);
      if (enc === 'base64') return new Buf(Uint8Array.from(B64.dec(s), c => c.charCodeAt(0)));
      if (enc === 'hex') return new Buf(new Uint8Array((s.match(/../g) || []).map(h => parseInt(h, 16))));
      return new Buf(new TextEncoder().encode(s));
    }
    toString(enc) {
      if (enc === 'base64') return B64.enc(String.fromCharCode(...this.bytes));
      if (enc === 'hex') return Array.from(this.bytes, b => b.toString(16).padStart(2, '0')).join('');
      return new TextDecoder().decode(this.bytes);
    }
  }

  // ---- MD5 (RFC 1321), for Subsonic's token = md5(password + salt)
  function md5(bytes) {
    const K = [], S = [7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21];
    for (let i = 0; i < 64; i++) K[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 2 ** 32) >>> 0;
    const n = bytes.length, words = new Uint32Array((((n + 8) >>> 6) + 1) * 16);
    for (let i = 0; i < n; i++) words[i >> 2] |= bytes[i] << ((i % 4) * 8);
    words[n >> 2] |= 0x80 << ((n % 4) * 8);
    words[words.length - 2] = (n * 8) >>> 0; words[words.length - 1] = Math.floor(n / 0x20000000);
    let a0 = 0x67452301, b0 = 0xefcdab89, c0 = 0x98badcfe, d0 = 0x10325476;
    for (let o = 0; o < words.length; o += 16) {
      let a = a0, b = b0, c = c0, d = d0;
      for (let i = 0; i < 64; i++) {
        let f, g;
        if (i < 16) { f = (b & c) | (~b & d); g = i; }
        else if (i < 32) { f = (d & b) | (~d & c); g = (5 * i + 1) % 16; }
        else if (i < 48) { f = b ^ c ^ d; g = (3 * i + 5) % 16; }
        else { f = c ^ (b | ~d); g = (7 * i) % 16; }
        const t = d; d = c; c = b;
        const x = (a + f + K[i] + words[o + g]) >>> 0, s = S[(i >> 4) * 4 + (i % 4)];
        b = (b + ((x << s) | (x >>> (32 - s)))) >>> 0; a = t;
      }
      a0 = (a0 + a) >>> 0; b0 = (b0 + b) >>> 0; c0 = (c0 + c) >>> 0; d0 = (d0 + d) >>> 0;
    }
    const out = new Uint8Array(16);
    [a0, b0, c0, d0].forEach((w, i) => { for (let k = 0; k < 4; k++) out[i * 4 + k] = (w >>> (8 * k)) & 255; });
    return out;
  }
  const crypto_ = {
    createHash(alg) {
      if (alg !== 'md5') throw new Error('only md5 here');
      const parts = [];
      const h = { update(v) { parts.push(...Buf.from(v).bytes); return h; }, digest(enc) { return new Buf(md5(Uint8Array.from(parts))).toString(enc); } };
      return h;
    },
    randomBytes: n => new Buf(crypto.getRandomValues(new Uint8Array(n))),
    randomUUID: () => crypto.randomUUID(),
  };

  // ---- fs: each service's one settings file, in memory, locked in the keystore
  const FILES = new Map();
  const fileKey = p => 'file:' + String(p).split('/').pop();
  const fs_ = {
    readFileSync(p) { if (!FILES.has(fileKey(p))) { const e = new Error('ENOENT: ' + p); e.code = 'ENOENT'; throw e; } return FILES.get(fileKey(p)); },
    writeFileSync(p, data) { const k = fileKey(p), v = String(data); FILES.set(k, v); N()?.keep({ name: k, value: v }).catch(() => {}); },
    rmSync(p) { const k = fileKey(p); FILES.delete(k); N()?.forget({ name: k }).catch(() => {}); },
    existsSync: p => FILES.has(fileKey(p)),
    mkdirSync() {},
  };
  const path_ = {
    join: (...a) => a.join('/').replace(/\/+/g, '/'),
    basename: p => String(p).split('/').pop(),
    extname: p => { const m = /\.[^./]*$/.exec(String(p).split('/').pop()); return m ? m[0] : ''; },
  };
  const electron_ = {
    safeStorage: { isEncryptionAvailable: () => true, encryptString: s => Buf.from(s), decryptString: b => Buf.from(b).toString() },
    shell: { openExternal: url => N()?.openUrl({ url: String(url) }) },
  };

  // ---- fetch, by Android
  async function fetch_(url, opts = {}) {
    const headers = {};
    if (opts.headers) for (const [k, v] of Object.entries(opts.headers)) headers[k] = String(v);
    // a form (Navidrome sends its requests as one): sent as the browser would
    let data = opts.body;
    if (data instanceof URLSearchParams) {
      data = data.toString();
      if (!Object.keys(headers).some(k => k.toLowerCase() === 'content-type')) headers['Content-Type'] = 'application/x-www-form-urlencoded;charset=UTF-8';
    }
    let r;
    try {
      r = await P().CapacitorHttp.request({ url: String(url), method: opts.method || 'GET', headers, data,
        responseType: 'text', connectTimeout: 20000, readTimeout: 30000 });
    } catch (e) { throw new TypeError('fetch failed: ' + (e.message || e)); }
    const text = typeof r.data === 'string' ? r.data : JSON.stringify(r.data ?? '');
    const h = Object.fromEntries(Object.entries(r.headers || {}).map(([k, v]) => [k.toLowerCase(), v]));
    return { ok: r.status >= 200 && r.status < 300, status: r.status, url: r.url || String(url),
      headers: { get: k => h[String(k).toLowerCase()] ?? null },
      text: async () => text, json: async () => JSON.parse(text) };
  }

  // ---- the player's links: through the relay where the page can't use them as they are
  let relay = null;
  const viaRelay = async (url, always) => {
    if (typeof url !== 'string' || !/^https?:\/\//.test(url)) return url;
    if (!always && url.startsWith('https://')) return url;
    relay ||= (await N().relay()).base;
    await N().relayAllow({ host: new URL(url).host });
    return relay + encodeURIComponent(url);
  };
  async function fixLinks(v, fn) {
    if (typeof v === 'string') return viaRelay(v, false);
    if (Array.isArray(v)) return Promise.all(v.map(x => fixLinks(x, fn)));
    if (v && typeof v === 'object') {
      const out = {};
      for (const [k, x] of Object.entries(v)) out[k] = fn === 'stream' && k === 'url' ? await viaRelay(x, true) : await fixLinks(x, fn);
      return out;
    }
    return v;
  }

  // ---- loading a desktop file: its source, run with the stand-ins above
  async function loadMain(file, ipcName, keys) {
    for (const k of keys) {
      const r = await N()?.read({ name: 'file:' + k }).catch(() => ({}));
      if (r?.value != null) FILES.set('file:' + k, r.value);
    }
    const src = await (await fetch(file)).text();
    const mod = { exports: {} };
    const req = name => ({ fs: fs_, path: path_, crypto: crypto_, electron: electron_, './package.json': { version: '1.0.0' } })[name]
      ?? (() => { throw new Error('not on Android: ' + name); })();
    new Function('require', 'module', 'exports', 'Buffer', 'fetch', 'process', src)(req, mod, mod.exports, Buf, fetch_, { platform: 'android', env: {} });
    let handler = null;
    mod.exports.register({ handle: (n, h) => { if (n === ipcName) handler = h; } }, { getPath: () => '/data' });
    return async (fn, args) => fixLinks(await handler(null, fn, args), fn);
  }

  // each service as soon as it's asked for (its settings file read first)
  const lazy = (file, ipc, keys) => { let p = null; return (fn, args) => (p ||= loadMain(file, ipc, keys)).then(call => call(fn, args)); };
  window.desktop = window.desktop || {};
  window.desktop.ndapi = lazy('navidrome-main.js', 'ndapi', ['navidrome.json']);
  window.desktop.pxapi = lazy('plex-main.js', 'pxapi', ['plex.json']);
  window.desktop.services = [...(window.desktop.services || []), 'nd', 'px'];
})();
