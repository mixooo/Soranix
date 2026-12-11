#!/usr/bin/env node
// Check locale manifests, catalog coverage, interpolation markers and Swedish spelling rules.
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const languages = JSON.parse(fs.readFileSync(path.join(root, 'locales', 'languages.json'), 'utf8'));
const source = JSON.parse(fs.readFileSync(path.join(__dirname, 'i18n-source-strings.json'), 'utf8'));
const atoms = JSON.parse(fs.readFileSync(path.join(__dirname, 'i18n-atoms.json'), 'utf8'));
const normalize = s => s.replace(/\s+/g, ' ').trim();
const dynamicKeys = new Set(atoms.map(normalize));
const sourceKeys = new Set(source.map(normalize));
let errors = 0;
for (const key of dynamicKeys) {
  if (key.startsWith('*|')) continue;
  const match = key.match(/^(.*)#(\d+)=(.*)$/);
  if (!match || !sourceKeys.has(normalize(match[1])) || !match[1].includes(`__I18N_${match[2]}__`)) {
    console.error(`Invalid context-specific dynamic value declaration: ${key}`);
    errors++;
  }
}
for (const [code, name] of Object.entries(languages)) {
  if (code === 'en') continue;
  const file = path.join(root, 'locales', `${code}.json`);
  if (!fs.existsSync(file)) { console.error(`${code} (${name}): missing catalog`); errors++; continue; }
  const raw = JSON.parse(fs.readFileSync(file, 'utf8'));
  const catalog = Object.fromEntries(Object.entries(raw).filter(([, value]) => typeof value === 'string').map(([key, value]) => [normalize(key), value]));
  const missing = [...sourceKeys].filter(key => typeof catalog[key] !== 'string' || !catalog[key].trim());
  const capturedValues = Object.fromEntries(Object.entries(raw['@values'] || {}).map(([key, value]) => [normalize(key), value]));
  const missingDynamic = [...dynamicKeys].filter(key => typeof capturedValues[key] !== 'string' || !capturedValues[key].trim());
  const badMarkers = Object.entries(catalog).filter(([key, value]) => {
    const markers = s => (s.match(/__I18N_\d+__/g) || []).sort().join('|');
    return markers(key) !== markers(value);
  }).map(([key]) => key);
  const triples = Object.entries(catalog).filter(([, value]) => /([A-Za-zÅÄÖåäö])\1\1/i.test(value.replace(/(?:https?:\/\/)?(?:[\w-]+\.)+[A-Za-z]{2,}(?:\/\S*)?/g, ''))).map(([key]) => key);
  const dynamicTriples = Object.entries(capturedValues).filter(([, value]) => /([A-Za-zÅÄÖåäö])\1\1/i.test(value.replace(/(?:https?:\/\/)?(?:[\w-]+\.)+[A-Za-z]{2,}(?:\/\S*)?/g, ''))).map(([key]) => `@values:${key}`);
  if (missing.length || missingDynamic.length || badMarkers.length || triples.length || dynamicTriples.length) {
    console.error(`${code} (${name}): ${missing.length} source keys missing, ${missingDynamic.length} dynamic values missing, ${badMarkers.length} placeholder mismatches, ${triples.length + dynamicTriples.length} triple-letter findings`);
    for (const key of [...missing, ...missingDynamic.map(k => `@values:${k}`), ...badMarkers, ...triples, ...dynamicTriples].slice(0, 20)) console.error(`  ${key}`);
    errors++;
  } else console.log(`${code} (${name}): ${sourceKeys.size} strings + ${dynamicKeys.size} dynamic values present`);
}
if (errors) process.exitCode = 1;
