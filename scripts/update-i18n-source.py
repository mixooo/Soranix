#!/usr/bin/env python3
"""Refresh the checked list of renderer strings used for locale coverage checks."""
import html
import json
import re
import subprocess
from html.parser import HTMLParser
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
class Texts(HTMLParser):
    def __init__(self): super().__init__(convert_charrefs=True); self.values = set(); self.skip = 0
    def handle_starttag(self, tag, attrs):
        if tag in ('script', 'style', 'code', 'pre'): self.skip += 1
        if not self.skip:
            for k, v in attrs:
                if k in ('title','placeholder','aria-label','alt') and v: self.add(v)
    def handle_endtag(self, tag):
        if tag in ('script', 'style', 'code', 'pre') and self.skip: self.skip -= 1
    def add(self, value):
        value = ' '.join(value.split())
        if len(value) > 1 and re.search(r'[A-Za-z]', value): self.values.add(value)
    def handle_data(self, data):
        if not self.skip: self.add(data)

html_parser = Texts()
html_parser.feed((ROOT / 'index.html').read_text(encoding='utf-8'))
js = json.loads(subprocess.check_output(['node', 'scripts/extract-js-strings.cjs'], cwd=ROOT, text=True))
keys = set(html_parser.values)
for raw in js:
    if raw == 'timeout':  # Internal request status, never shown to the user.
        continue
    # The JS collector strips markup from HTML strings; decode entities to match DOM text nodes.
    raw = html.unescape(re.sub(r'<[^>]*>', ' ', raw))
    raw = ' '.join(raw.split())
    if len(raw) > 1 and re.search(r'[A-Za-z]', raw): keys.add(raw)
keys = {s for s in keys if len(s) < 320 and not s.startswith('body.') and 'background-image:url(' not in s and not re.match(r'^(?:https?://|data:|application/|image/)', s)}
out = ROOT / 'scripts' / 'i18n-source-strings.json'
out.write_text(json.dumps(sorted(keys), ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
print(f'Wrote {len(keys)} source strings to {out.relative_to(ROOT)}')
