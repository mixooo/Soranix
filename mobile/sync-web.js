// Copies the Soranix page (the same files the desktop app serves to its window) into www/,
// for Capacitor to pack into the Android app. Run before every Android build.
const fs = require('fs'), path = require('path');
const ROOT = path.join(__dirname, '..'), OUT = path.join(__dirname, 'www');
const FILES = ['navidrome-main.js', 'plex-main.js', 'eq-frame.js', 'pandora-core.js', 'index.html', 'app.js', 'ytm.js', 'spf.js', 'local.js', 'chat.js', 'navidrome.js', 'pandora.js',
  'import-dl.js', 'skin.js', 'versions.js', 'style.css', 'manifest.json'];
fs.rmSync(OUT, { recursive: true, force: true });
fs.mkdirSync(OUT, { recursive: true });
for (const f of FILES) fs.copyFileSync(path.join(ROOT, f), path.join(OUT, f));
for (const dir of ['icons', 'vendor']) fs.cpSync(path.join(ROOT, dir), path.join(OUT, dir), { recursive: true });
// the skins that come with Soranix, and their list (android-skins.js reads it)
fs.mkdirSync(path.join(OUT, 'skins'));
const skins = fs.readdirSync(path.join(ROOT, 'skins')).filter(f => /\.wsz$/i.test(f)).sort((a, b) => a.localeCompare(b));
for (const f of [...skins, 'CREDITS.txt']) if (fs.existsSync(path.join(ROOT, 'skins', f))) fs.copyFileSync(path.join(ROOT, 'skins', f), path.join(OUT, 'skins', f));
fs.writeFileSync(path.join(OUT, 'skins', 'list.json'), JSON.stringify(skins));
// the Android pieces (android.js: window.desktop for Android) load before the page's own scripts
for (const f of fs.readdirSync(path.join(__dirname, 'web'))) fs.copyFileSync(path.join(__dirname, 'web', f), path.join(OUT, f));
let html = fs.readFileSync(path.join(OUT, 'index.html'), 'utf8');
html = html.replace('<script src="ytm.js"></script>', ['<script src="android.js"></script>', '<link rel="stylesheet" href="android.css">',
  '<script src="android-skins.js"></script>', '<script src="android-node.js"></script>', '<script src="eq-frame.js"></script>', '<script src="pandora-core.js"></script>', '<script src="android-pandora.js"></script>', '<script src="ytm.js"></script>'].join('\n'));
html = html.replace('<script src="app.js"></script>', '<script src="app.js"></script>\n<script src="android-audio.js"></script>');
fs.writeFileSync(path.join(OUT, 'index.html'), html);
console.log('www/ ready:', fs.readdirSync(OUT).length, 'entries');
