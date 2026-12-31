'use strict';
// Burning an audio CD (cd-burn.js, burn-ui.js, downloads.js): what may ask for it, what goes on a disc. No drive is used.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs'), os = require('node:os'), path = require('node:path');
const read = f => fs.readFileSync(path.join(__dirname, '..', f), 'utf8').replace(/\r\n/g, '\n');
const ORIGIN = 'http://127.0.0.1:8888';

function setup(t, { updateBusy = () => false } = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'soranix-cd-test-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const was = Object.getOwnPropertyDescriptor(process, 'platform');
  const handlers = {}, contents = { on() {}, send() {} }, win = { webContents: contents, isDestroyed: () => false };
  Object.defineProperty(process, 'platform', { ...was, value: 'win32' });
  let burning;
  try {
    burning = require('../downloads.js')({ app: { getPath: () => dir, on() {} }, shell: {}, getWin: () => win, origin: ORIGIN, updateBusy, ipcMain: { handle: (n, f) => { handlers[n] = f; } } });
  } finally { Object.defineProperty(process, 'platform', was); }
  const event = (url = ORIGIN + '/', parent = null) => ({ sender: contents, senderFrame: { url, parent } });
  return { burning, event, dir, cd: (action, arg, e = event()) => handlers['audio-cd'](e, action, arg) };
}

test('only the player page itself can ask for a CD', async t => {
  const { cd, event } = setup(t), ask = { items: [{ title: 'a' }] };
  await assert.rejects(cd('prepare', ask, event('https://example.com/')), /Invalid audio CD request/);
  await assert.rejects(cd('prepare', ask, event(ORIGIN + '.example.com/')), /Invalid audio CD request/);
  await assert.rejects(cd('prepare', ask, event(ORIGIN + '/', {})), /Invalid audio CD request/, 'a frame inside it');
});

test('a disc takes 1 to 99 songs, one CD at a time, and cancelling removes its files', async t => {
  const { cd, dir, burning } = setup(t);
  await assert.rejects(cd('prepare', { items: [] }), /1 to 99/);
  await assert.rejects(cd('prepare', { items: Array(100).fill({ title: 'a' }) }), /1 to 99/);
  assert.deepEqual(await cd('prepare', { items: [{ title: 'a' }] }), [null]);
  await assert.rejects(cd('prepare', { items: [{ title: 'b' }] }), /already/);
  const work = path.join(dir, 'audio-cd-work');
  assert.equal(fs.readdirSync(work).length, 1);
  await cd('cancel');
  assert.equal(fs.readdirSync(work).length, 0);
  assert.equal(burning(), false);
});

test('a SoundCloud address is never fetched for a CD', async t => {
  const { cd } = setup(t);
  await cd('prepare', { items: [{ title: 'a', artist: 'b', sc: 'https://soundcloud.com/b/a' }] });
  assert.deepEqual(await cd('fill', [{ index: 0 }]), [null]);
  assert.match(read('burn-ui.js'), /const cdDownloadable = .*canDl\(track\)/);
  for (const f of ['burn-ui.js', 'cd-burn.js']) assert.doesNotMatch(read(f), /soundcloud\.com|idlScPage/);
});

test('nothing is burned without prepared songs, or during an update', async t => {
  await assert.rejects(setup(t).cd('burn', { drive: 'x', tracks: [0] }), /No prepared CD/);
  await assert.rejects(setup(t, { updateBusy: () => true }).cd('burn', { drive: 'x', tracks: [0] }), /update/);
});

test('Soranix does not quit, restart or update while a disc is written', () => {
  const main = read('main.js');
  assert.match(main, /function quitApp\(force = false\) \{ if \(!force && discBusy\(\)\) return;/);
  assert.equal(main.match(/if \(discBusy\(\)\) return[^\n]*?;\s*startAgain\(/g)?.length, 3, 'the three restarts someone can ask for');
  assert.match(main, /if \(discBusy\(\)\) return say\(/);
});
