// Used by .github/workflows/build-mac-linux.yml: starts a built Soranix and checks that the player
// page really loads (a running process isn't enough: a missing file can stop it before that).
//   node scripts/smoke-test.js <name> <program> [its arguments]
const { spawn, execFileSync } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');

const [name, exe, ...args] = process.argv.slice(2);
const ORIGIN = 'http://127.0.0.1:8888/';
const sleep = ms => new Promise(r => setTimeout(r, ms));
const problems = [];
let log = '';

// Mac: started from a terminal, macOS checks the terminal's System Audio permission, so the
// visualizers' sound capture stays silent. Started with "open", Soranix asks with its own;
// its output then goes to two files, read back at the end.
const bin = path.resolve(exe);
const app = process.platform === 'darwin' && bin.match(/^(.*?\.app)\/Contents\/MacOS\//)?.[1];
const [outLog, errLog] = ['out', 'err'].map(s => path.join(os.tmpdir(), `soranix-${name}-${process.pid}.${s}.log`));
const child = app
  ? spawn('open', ['-n', '-W', '--env', 'SORANIX_DEBUG=1', '--stdout', outLog, '--stderr', errLog, app, '--args', ...args],
    { detached: true, stdio: 'ignore' })
  : spawn(exe, args, { env: { ...process.env, SORANIX_DEBUG: '1' }, detached: true, stdio: ['ignore', 'pipe', 'pipe'] });
if (!app) for (const s of [child.stdout, child.stderr]) s.on('data', d => { log += d; });
// with "open" Soranix isn't our child: find it by its path (from the start, so not this script or its helpers)
function appPid() {
  if (!app) return 0;
  try { return +execFileSync('pgrep', ['-n', '-f', '^' + bin.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')]).toString().trim() || 0; }
  catch { return 0; }
}
let exited = null;
child.on('error', e => { exited = e.message; });
child.on('exit', (c, sig) => { exited = `exit code ${c} ${sig || ''}`; });

// one connection to the page's debugger
async function page(url) {
  const ws = new WebSocket(url);
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = () => rej(new Error('debugger connection failed')); });
  let id = 0; const wait = new Map(), errors = [];
  ws.onmessage = m => {
    const d = JSON.parse(m.data);
    if (d.id) { wait.get(d.id)?.(d); wait.delete(d.id); }
    else if (d.method === 'Runtime.exceptionThrown') errors.push(d.params.exceptionDetails.exception?.description || d.params.exceptionDetails.text);
  };
  const call = (method, params = {}) => new Promise(r => { wait.set(++id, r); ws.send(JSON.stringify({ id, method, params })); });
  return { call, errors, close: () => ws.close() };
}

(async () => {
  // up to 90 s for the player page (the first start also downloads Widevine)
  let target = null;
  for (let i = 0; i < 90 && !target && exited === null; i++) {
    await sleep(1000);
    const list = await fetch('http://127.0.0.1:9229/json').then(r => r.json()).catch(() => []);
    target = list.find(t => t.type === 'page' && t.url.startsWith(ORIGIN));
  }
  if (!target) problems.push('the player page never opened' + (exited ? ` (${exited})` : ''));
  else {
    const p = await page(target.webSocketDebuggerUrl);
    await p.call('Runtime.enable');
    await sleep(10000);
    const r = await p.call('Runtime.evaluate', { returnByValue: true, awaitPromise: true, expression: `(async () => {
      const b = document.getElementById('w-main')?.getBoundingClientRect();
      return { version: await window.desktop?.appVersion(), platform: window.desktop?.platform, state: document.readyState,
        player: b && [b.x, b.y, b.width, b.height].map(Math.round), screen: [innerWidth, innerHeight], gpu: await window.desktop?.gpu() };
    })()` });
    const v = r.result?.result?.value;
    console.log('player:', JSON.stringify(v || r));
    if (!(v?.player?.[2] > 100 && v.player[3] > 50)) problems.push('the player window is not on the page');
    if (v?.version !== require('../package.json').version) problems.push('wrong version: ' + v?.version);
    if (name === 'deb' || name === 'mac') for (const [what, ok, got] of await require('./feature-test.js')(p.call)) {
      console.log(ok ? 'works:' : 'DOES NOT WORK:', what, JSON.stringify(got));
      // (the Mac test machine has no speakers and nobody to allow listening to its sound)
      if (!ok && process.platform === 'linux') problems.push(what + ': ' + JSON.stringify(got));
    }
    for (const e of p.errors) problems.push('page error: ' + e);
    p.close();
    const shot = `smoke-${name}.png`;
    try {
      if (process.platform === 'darwin') execFileSync('screencapture', ['-x', shot]);
      else if (process.platform === 'linux') execFileSync('import', ['-window', 'root', shot]);
    } catch (e) { console.log('no screenshot:', e.message); }
  }
  // every file the page asks the built-in server for
  const main = fs.readFileSync(path.join(__dirname, '..', 'main.js'), 'utf8');
  const files = [...main.match(/PUBLIC = new Set\(\[(.*?)\]/)[1].matchAll(/'([^']+)'/g)].map(m => m[1]);
  for (const f of files) {
    const s = await fetch(ORIGIN + f).then(r => r.status).catch(e => e.message);
    if (s !== 200) problems.push(`${f}: ${s}`);
  }
  if (exited !== null) problems.push('Soranix closed by itself: ' + exited);
  if (app) for (const f of [outLog, errLog]) try { log += fs.readFileSync(f, 'utf8'); fs.rmSync(f); } catch {}
  for (const l of log.split('\n')) if (/UnhandledPromiseRejection|Cannot find module|Uncaught Exception|JavaScript error occurred/i.test(l)) problems.push(l.trim());

  console.log('----- app output\n' + log);
  const pid = appPid();
  if (pid) try { process.kill(pid, 'SIGTERM'); } catch {}
  try { process.kill(-child.pid, 'SIGTERM'); } catch { child.kill(); }
  await sleep(4000);
  if (pid) try { process.kill(pid, 'SIGKILL'); } catch {}
  try { process.kill(-child.pid, 'SIGKILL'); } catch {}
  for (const x of problems) console.log(`::error::${name}: ${x.replace(/\n/g, ' ')}`);
  console.log(problems.length ? `${name}: FAILED` : `${name}: the player opened`);
  process.exit(problems.length ? 1 : 0);
})().catch(e => {
  console.log('::error::' + e.stack);
  const pid = appPid();
  if (pid) try { process.kill(pid, 'SIGKILL'); } catch {}
  try { process.kill(-child.pid, 'SIGKILL'); } catch {}
  process.exit(1);
});
