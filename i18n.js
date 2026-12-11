/* Soranix internationalization. English is the source language and fallback. */
(() => {
  const STORAGE_KEY = 'spotamp.language';
  let languageNames = { en: 'English' };
  let supported = new Set(['en']);
  const normalizeLanguageCode = code => String(code || 'en').trim().replace(/_/g, '-').toLowerCase();
  const resolveLanguageCode = code => {
    const full = normalizeLanguageCode(code);
    if (supported.has(full)) return full;
    const base = full.split('-')[0];
    return supported.has(base) ? base : '';
  };
  const cache = new WeakMap();
  let dict = {};
  let capturedValues = {};
  let templates = [];
  const missing = new Set();
  let language = (() => {
    try {
      const saved = localStorage.getItem(STORAGE_KEY);
      return normalizeLanguageCode(saved || navigator.language || 'en');
    } catch { return 'en'; }
  })();
  let applying = false;
  let ready = Promise.resolve();

  const normalizeCatalog = raw => Object.fromEntries(Object.entries(raw || {}).filter(([, value]) => typeof value === 'string').map(([key, value]) => [String(key).replace(/\s+/g, ' ').trim(), value]));
  const normalizeCapturedValues = raw => Object.fromEntries(Object.entries(raw?.['@values'] || {}).filter(([, value]) => typeof value === 'string').map(([key, value]) => [String(key).replace(/\s+/g, ' ').trim(), value]));
  const escapeRegExp = s => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const lookup = (source) => {
    if (language === 'en') return source;
    const key = String(source).replace(/\s+/g, ' ').trim();
    if (dict[key]) return dict[key];
    for (const item of templates) {
      const match = item.pattern.exec(key);
      if (match) return item.translation.replace(/__I18N_(\d+)__/g, (_m, i) => {
        const captured = match[+i + 1] ?? '';
        const capturedKey = captured.replace(/\s+/g, ' ').trim();
        const contextualKey = `${item.sourceKey}#${i}=${capturedKey}`;
        const valueKey = Object.prototype.hasOwnProperty.call(capturedValues, contextualKey) ? contextualKey : `*|${capturedKey}`;
        return Object.prototype.hasOwnProperty.call(capturedValues, valueKey) ? capturedValues[valueKey] : captured;
      });
    }
    if (key.length > 10 && /\s/.test(key)) missing.add(key);
    return source;
  };
  const compileTemplates = () => {
    templates = Object.entries(dict).filter(([key, value]) => /__I18N_\d+__/.test(key) && /__I18N_\d+__/.test(value)).map(([key, translation]) => {
      const parts = key.split(/(__I18N_\d+__)/g);
      const pattern = new RegExp('^' + parts.map(part => /^__I18N_\d+__$/.test(part) ? '([\\s\\S]*?)' : escapeRegExp(part)).join('') + '$');
      return { pattern, translation, sourceKey: key };
    });
  };
  function t(source) { return typeof source === 'string' ? lookup(source) : source; }
  function isUserContent(parent) {
    if (parent.closest('[data-no-translate], #grid tr[data-i], .mx-list, .art-rel, .plrow, .upn-row, .mx-song, .mx-list .n, #mx-head, #np-title, #np-artist, #marqtext, #mini-text, #md-name, .lyr-line, .lyr-plain, .chat-line:not(.chat-sys), #chat-topic, .art-hname, .art-rel .t, .art-links a')) return true;
    if (parent.closest('.art-about') && !parent.closest('.art-about a')) return true;
    if (parent.matches('li') && parent.closest('#art-facts') && !parent.classList.contains('dim')) return true;
    return false;
  }
  function translateText(node) {
    if (!node.isConnected || !node.nodeValue || !/[\p{L}]/u.test(node.nodeValue)) return;
    const parent = node.parentElement;
    if (!parent || parent.closest('script,style,code,pre,textarea') || isUserContent(parent)) return;
    let state = cache.get(node);
    if (!state) state = { source: node.nodeValue, rendered: null };
    else if (node.nodeValue !== state.rendered) state.source = node.nodeValue;
    const lead = state.source.match(/^\s*/)?.[0] || '';
    const trail = state.source.match(/\s*$/)?.[0] || '';
    const core = state.source.slice(lead.length, state.source.length - trail.length);
    const translated = lookup(core);
    state.rendered = lead + translated + trail;
    cache.set(node, state);
    if (node.nodeValue !== state.rendered) { applying = true; node.nodeValue = state.rendered; applying = false; }
  }
  function translateAttribute(el, name) {
    if (isUserContent(el) || !el.hasAttribute(name)) return;
    const value = el.getAttribute(name);
    const stateKey = `@${name}`;
    let state = cache.get(el) || {};
    if (!state[stateKey]) state[stateKey] = { source: value, rendered: null };
    else if (value !== state[stateKey].rendered) state[stateKey].source = value;
    state[stateKey].rendered = lookup(state[stateKey].source);
    cache.set(el, state);
    if (value !== state[stateKey].rendered) { applying = true; el.setAttribute(name, state[stateKey].rendered); applying = false; }
  }
  function visit(root) {
    if (!root) return;
    if (root.nodeType === Node.TEXT_NODE) return translateText(root);
    if (root.nodeType !== Node.ELEMENT_NODE && root.nodeType !== Node.DOCUMENT_NODE) return;
    if (root.nodeType === Node.ELEMENT_NODE) for (const a of ['title', 'placeholder', 'aria-label', 'alt']) translateAttribute(root, a);
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    let n; while ((n = walker.nextNode())) translateText(n);
    if (root.querySelectorAll) root.querySelectorAll('[title],[placeholder],[aria-label],[alt]').forEach(el => {
      for (const a of ['title', 'placeholder', 'aria-label', 'alt']) translateAttribute(el, a);
    });
  }
  async function setLanguage(next) {
    await ready;
    next = resolveLanguageCode(next);
    if (!next) return false;
    let nextDict = {};
    if (next !== 'en') {
      try {
        const response = await fetch(`locales/${encodeURIComponent(next)}.json`);
        if (!response.ok) throw new Error('missing locale');
        const catalog = await response.json();
        nextDict = normalizeCatalog(catalog);
        capturedValues = normalizeCapturedValues(catalog);
      } catch { next = 'en'; nextDict = {}; capturedValues = {}; }
    }
    language = next;
    dict = nextDict;
    compileTemplates();
    try { localStorage.setItem(STORAGE_KEY, next); } catch {}
    try { await window.desktop?.setLanguage?.(next); } catch {}
    document.documentElement.lang = next;
    visit(document.body);
    document.dispatchEvent(new CustomEvent('soranix-language-change', { detail: { language: next } }));
    return true;
  }
  const api = {
    t,
    get language() { return language; },
    get languages() { return [...supported].map(code => ({ code, name: languageNames[code] || code })); },
    get ready() { return ready; },
    setLanguage,
    missingStrings: () => [...missing].sort(),
  };
  Object.defineProperty(window, 'I18n', { value: api, writable: false, configurable: false });
  ready = fetch('locales/languages.json').then(r => { if (!r.ok) throw new Error('language list'); return r.json(); })
    .then(async names => {
      languageNames = Object.fromEntries(Object.entries({ en: 'English', ...names }).map(([code, name]) => [normalizeLanguageCode(code), name]));
      supported = new Set(Object.keys(languageNames));
      language = resolveLanguageCode(language) || resolveLanguageCode(navigator.language) || 'en';
      const selected = language;
      if (selected === 'en') { dict = {}; capturedValues = {}; }
      else {
        try {
          const r = await fetch(`locales/${encodeURIComponent(selected)}.json`);
          if (!r.ok) throw new Error('locale');
          const catalog = await r.json();
          dict = normalizeCatalog(catalog);
          capturedValues = normalizeCapturedValues(catalog);
        } catch { language = 'en'; dict = {}; capturedValues = {}; }
      }
      compileTemplates();
      try { localStorage.setItem(STORAGE_KEY, language); } catch {}
      document.documentElement.lang = language;
      try { await window.desktop?.setLanguage?.(language); } catch {}
      visit(document.body);
    })
    .catch(() => { language = 'en'; dict = {}; document.documentElement.lang = 'en'; });
  new MutationObserver(records => {
    if (applying) return;
    for (const r of records) {
      if (r.type === 'characterData') translateText(r.target);
      else if (r.type === 'attributes') translateAttribute(r.target, r.attributeName);
      else for (const n of r.addedNodes) visit(n);
    }
  }).observe(document.documentElement, { subtree: true, childList: true, characterData: true, attributes: true, attributeFilter: ['title', 'placeholder', 'aria-label', 'alt'] });
  document.addEventListener('DOMContentLoaded', () => {
    document.documentElement.lang = language;
    visit(document.body);
  });
})();
