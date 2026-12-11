#!/usr/bin/env python3
"""List user-facing text and attributes in index.html for locale review."""
from html.parser import HTMLParser
from pathlib import Path
import json

class UIStrings(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.values = set()
        self.in_code = 0
        self.in_script = 0
    def handle_starttag(self, tag, attrs):
        if tag in ('code', 'pre'): self.in_code += 1
        if tag == 'script': self.in_script += 1
        if self.in_code or self.in_script: return
        for key, value in attrs:
            if key in ('title', 'placeholder', 'aria-label', 'alt') and value:
                value = value.strip()
                if len(value) > 1 and any(c.isalpha() for c in value): self.values.add(value)
    def handle_endtag(self, tag):
        if tag in ('code', 'pre') and self.in_code: self.in_code -= 1
        if tag == 'script' and self.in_script: self.in_script -= 1
    def handle_data(self, data):
        if self.in_code or self.in_script: return
        value = data.strip()
        if len(value) > 1 and any(c.isalpha() for c in value): self.values.add(value)

p = UIStrings()
p.feed(Path('index.html').read_text(encoding='utf-8'))
print(json.dumps(sorted(p.values), ensure_ascii=False, indent=2))
