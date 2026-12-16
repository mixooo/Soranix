// The page's own scripts: every one index.html loads must be served by the desktop app's server
// (main.js's PUBLIC: it serves nothing else) and packed into the app (build.js's APP_FILES).
// (a new file missing from either loads in development but not for anyone else, or not at all)
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');

const ROOT = path.join(__dirname, '..');
const read = f => fs.readFileSync(path.join(ROOT, f), 'utf8');
const scripts = [...read('index.html').matchAll(/<script src="([^"]+)"><\/script>/g)].map(m => m[1]).filter(s => !/^(https?:|vendor\/)/.test(s));
const listIn = (file, name) => { const m = new RegExp(`const ${name} = (?:new Set\\()?\\[([^\\]]*)\\]`).exec(read(file)); assert.ok(m, `${name} in ${file}`); return [...m[1].matchAll(/'([^']+)'/g)].map(x => x[1]); };

test('the page loads its own scripts (and the new ones are among them)', () => {
  assert.ok(scripts.includes('app.js'));
  assert.ok(scripts.includes('services.js') && scripts.includes('remote.js'));
  assert.ok(scripts.indexOf('services.js') < scripts.indexOf('remote.js'), 'services.js first: remote.js uses it');
});

test('every script the page loads is served by the desktop app', () => {
  const pub = listIn('main.js', 'PUBLIC');
  assert.deepEqual(scripts.filter(s => !pub.includes(s)), []);
});

test('every script the page loads is packed into the app', () => {
  const files = listIn('build.js', 'APP_FILES');
  assert.deepEqual(scripts.filter(s => !files.includes(s)), []);
});

test('every font the stylesheet loads is served by the desktop app (path and type) and packed into it', () => {
  const urls = [...read('style.css').matchAll(/@font-face\{[^}]*url\(([^)]+)\)/g)].map(m => m[1].replace(/["']/g, ''));
  assert.ok(urls.length, 'a @font-face in style.css');
  const main = read('main.js');
  const isPublic = new Function('PUBLIC', 'return ' + /const isPublic = (rel => [^\n]+);/.exec(main)[1])(new Set(listIn('main.js', 'PUBLIC')));
  const TYPES = new Function('return ' + /const TYPES = (\{[\s\S]*?\n\});/.exec(main)[1])();
  for (const u of urls) {
    assert.ok(fs.existsSync(path.join(ROOT, u)), `${u} is in the repository`);
    assert.ok(isPublic(u), `${u} is served`);
    assert.ok(TYPES[path.extname(u)], `${u} has a content type`);
  }
  assert.ok(/'vendor'/.test(read('build.js')), 'build.js packs vendor/ (the font and its licence with it)');
});
