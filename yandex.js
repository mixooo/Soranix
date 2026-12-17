/* Soranix: Yandex Music provider (yandex.js) — 'Favorite artists', infinite My Wave, liked pagination, real likes & lyrics contrast fix */
const ymApi = (fn, ...args) => window.desktop.ymapi(fn, args);
const YM = {
  scrobbled: '',
  hooked: false,
  waveActive: false,
  waveIds: new Set(),
  lastWaveId: '',
  fetchingMore: false,
  likedBusy: false,
  likedHasMore: true,
  likedTotal: 0
};

// 0. Фикс видимости караоке-текста в окне «SORANIX СЕЙЧАС ИГРАЕТ»
(function injectYandexLyricsFix() {
  if (document.getElementById('ym-lyrics-contrast-fix')) return;
  const st = document.createElement('style');
  st.id = 'ym-lyrics-contrast-fix';
  st.textContent = `
    #lyr-text .lyr-line {
      color: #b8bcc4 !important;
      opacity: 1 !important;
      visibility: visible !important;
      min-height: 1.35em;
    }
    #lyr-text .lyr-line.past {
      color: #7c828d !important;
    }
    #lyr-text .lyr-line.next {
      color: #d8dce4 !important;
    }
    #lyr-text .lyr-line.on {
      color: #FFCC00 !important;
      text-shadow: 0 0 6px rgba(255, 204, 0, 0.35);
    }
    #lyr-text .lyr-line .w {
      color: inherit !important;
      -webkit-text-fill-color: currentColor !important;
      background: none !important;
    }
    #lyr-text .lyr-line.on .w {
      color: #FFCC00 !important;
      -webkit-text-fill-color: #FFCC00 !important;
    }
  `;
  document.head.appendChild(st);
})();

function ymExtractTrackId(idOrObj) {
  if (!idOrObj) return '';
  if (typeof idOrObj === 'object') {
    const raw = idOrObj.videoId || idOrObj.id || idOrObj.uri || '';
    return String(raw).replace(/^ym:/, '').split(':')[0].trim();
  }
  return String(idOrObj).replace(/^ym:/, '').split(':')[0].trim();
}

function ymCollectSelectedTrackIds(rawIds) {
  const fromArgs = (Array.isArray(rawIds) ? rawIds : [rawIds])
    .map(ymExtractTrackId)
    .filter(id => /^\d+$/.test(id));
  if (fromArgs.length) return fromArgs;

  const picked = [];
  if (typeof L !== 'undefined' && L.view && Array.isArray(L.view.rows) && L.sel && L.sel.size) {
    for (const i of L.sel) {
      const id = ymExtractTrackId(L.view.rows[i]);
      if (/^\d+$/.test(id)) picked.push(id);
    }
  }
  if (!picked.length && typeof S !== 'undefined' && Array.isArray(S.pl) && S.plSel && S.plSel.size) {
    for (const i of S.plSel) {
      const id = ymExtractTrackId(S.pl[i]);
      if (/^\d+$/.test(id)) picked.push(id);
    }
  }
  if (!picked.length && typeof S !== 'undefined' && S.track) {
    const curId = ymExtractTrackId(S.track);
    if (/^\d+$/.test(curId)) picked.push(curId);
  }
  return [...new Set(picked)];
}

async function ymFetchWaveBatch(targetCount = 15, startAfterId = '') {
  const collected = [];
  let cursor = startAfterId || '';
  const maxRequests = Math.ceil(targetCount / 5) + 1;

  for (let i = 0; i < maxRequests && collected.length < targetCount; i++) {
    const raw = await ymApi('wave', cursor || null).catch(() => []);
    if (!Array.isArray(raw) || !raw.length) break;

    let addedInStep = 0;
    for (const item of raw) {
      const tid = ymExtractTrackId(item);
      if (!tid) continue;
      cursor = tid;
      if (!YM.waveIds.has(tid)) {
        YM.waveIds.add(tid);
        collected.push(item);
        addedInStep++;
      }
    }
    if (addedInStep === 0) break;
  }

  if (cursor) YM.lastWaveId = cursor;
  return collected;
}

async function ymEnsureInfiniteWave(autoPlayNext = false) {
  if (!YM.waveActive || YM.fetchingMore) return;
  YM.fetchingMore = true;
  try {
    const fresh = await ymFetchWaveBatch(10, YM.lastWaveId);
    if (!fresh.length) return;
    const rows = fresh.map(ytItem);

    if (typeof L !== 'undefined' && L.view && L.view.node === 'ymwave' && Array.isArray(L.view.rows)) {
      const seenLibView = new Set(L.view.rows.map(r => r && r.uri));
      const newLibViewRows = rows.filter(r => r && !seenLibView.has(r.uri));
      if (newLibViewRows.length) {
        L.view.rows.push(...newLibViewRows);
        if (typeof renderView === 'function') renderView();
      }
    }

    let appendedToLib = false;
    if (typeof S !== 'undefined' && S.src === 'lib' && Array.isArray(S.lib)) {
      const seenSLib = new Set(S.lib.map(r => r && r.uri));
      const newSLibRows = rows.filter(r => r && r.type === 'track' && !seenSLib.has(r.uri)).map(r => ({ ...r }));
      if (newSLibRows.length) {
        S.lib.push(...newSLibRows);
        appendedToLib = true;
        if (typeof saveNow === 'function') saveNow();
        if (typeof renderUpNext === 'function') renderUpNext();
      }
    }

    if (autoPlayNext && appendedToLib && typeof playIndex === 'function' && typeof S.idx === 'number') {
      playIndex(S.idx + 1);
    }
  } finally {
    YM.fetchingMore = false;
  }
}

function ymOnAudioEnded() {
  if (typeof YT === 'undefined' || !YT.on || YT.svc !== 'ym') return;
  if (YM.waveActive && typeof S !== 'undefined' && S.src === 'lib' && Array.isArray(S.lib)) {
    const idx = typeof S.idx === 'number' ? S.idx : S.lib.findIndex(t => t && (t.uri === S.track?.uri || ymExtractTrackId(t) === SCP.id));
    if (idx >= 0 && idx >= S.lib.length - 1) {
      ymEnsureInfiniteWave(true).catch(() => {});
    }
  }
}

const YM_LOCAL = {
  ...SC_LOCAL,
  async hello() {
    const signedIn = await ymApi('signedIn').catch(() => false);
    return { signedIn, hasPlayer: true };
  },
  async like(rawIds) {
    const ids = ymCollectSelectedTrackIds(rawIds);
    return ymApi('like', ids);
  },
  async unlike(rawIds) {
    const ids = ymCollectSelectedTrackIds(rawIds);
    return ymApi('unlike', ids);
  },
  async load(idOrTrack, startMs) {
    const a = scAudio();
    if (!YM.hooked) {
      YM.hooked = true;
      a.addEventListener('timeupdate', ymPlayedEnough);
      a.addEventListener('ended', ymOnAudioEnded);
    }
    let cleanId = ymExtractTrackId(idOrTrack);
    if (!cleanId || cleanId === 'undefined') {
      const cur = (typeof S !== 'undefined' && S.track) || (typeof curSong === 'function' && curSong()) || null;
      cleanId = ymExtractTrackId(cur);
    }
    if (!cleanId || cleanId === 'undefined') {
      throw new Error('Bad track ID: undefined');
    }

    const s = await ymApi('stream', cleanId);
    SCP.hls?.destroy(); SCP.hls = null; SCP.cued = null;
    SCP.id = cleanId; SCP.meta = s.track; SCP.ended = false; SCP.err = ''; YM.scrobbled = '';
    a.crossOrigin = 'anonymous';
    a.src = s.url;
    if (Number(startMs) > 0) {
      a.addEventListener('loadedmetadata', () => { a.currentTime = Number(startMs) / 1000; }, { once: true });
    }
    await a.play().catch(e => { if (!/interrupted|aborted/i.test(e.message)) throw e; });

    ymApi('scrobble', cleanId, false, 0).catch(() => {});

    if (YM.waveActive) {
      ymApi('waveFeedback', 'trackStarted', cleanId, 0).catch(() => {});
      const list = (typeof S !== 'undefined' && S.src === 'lib' && Array.isArray(S.lib)) ? S.lib : (L?.view?.rows || []);
      const curIdx = list.findIndex(t => t && (ymExtractTrackId(t) === cleanId || (S?.track && t.uri === S.track.uri)));
      const remaining = curIdx >= 0 ? (list.length - 1 - curIdx) : 0;
      if (remaining <= 4 || cleanId === YM.lastWaveId) {
        ymEnsureInfiniteWave(false).catch(() => {});
      }
    }
    return true;
  },
  async cue() { return true; }
};

const ymRoute = (fn, args) => (fn in YM_LOCAL ? Promise.resolve().then(() => YM_LOCAL[fn](...args)) : window.desktop.ymapi(fn, args));

function ymPlayedEnough() {
  const a = SCP.a;
  if (!YT.on || YT.svc !== 'ym' || !a || !SCP.id || YM.scrobbled === SCP.id || !(a.duration > 20)) return;
  if (a.currentTime < Math.min(180, a.duration / 2)) return;
  YM.scrobbled = SCP.id;
  ymApi('scrobble', SCP.id, true, a.currentTime).catch(() => {});
}

async function ymPromptToken(reasonText = '') {
  const authLink = 'https://oauth.yandex.ru/authorize?response_type=token&client_id=23cabbbdc6cd418abb4b39c32c41195d';
  const msg = (reasonText ? reasonText + '\n\n' : '') +
    'Как получить OAuth-токен Yandex Music:\n' +
    '1. Откройте в обычном браузере ссылку:\n' +
    authLink + '\n' +
    '2. Войдите в свой аккаунт Яндекс ID и нажмите «Войти / Разрешить».\n' +
    '3. Браузер перенаправит на страницу — скопируйте всю адресную строку целиком (или только значение после #access_token= до знака &).\n' +
    '4. Вставьте скопированный токен (или всю ссылку) в поле ниже и нажмите Connect:';

  const r = await winDialog({
    title: 'ВХОД В ЯНДЕКС МУЗЫКУ (OAUTH ТОКЕН)',
    wide: true,
    ok: 'Connect',
    message: msg,
    fields: [{ label: 'OAuth Token (или полная ссылка с #access_token=)', type: 'password', required: true }]
  });
  if (!r || !r[0]) return;

  let raw = String(r[0]).trim();
  const m = raw.match(/access_token=([^&\s]+)/);
  if (m) raw = m[1];

  try {
    const a = await ymApi('setToken', raw);
    YT.signedIn = true;
    YT.account = a.handle || a.name;
    for (const k of await DB.keys()) if (k.startsWith('ym:')) await DB.del(k);
    libStatus('Подключено к Yandex Music как ' + YT.account + '.');
    showMsg('YANDEX MUSIC: ВХОД ВЫПОЛНЕН (' + YT.account.toUpperCase() + ')', 3000);
    ytAccount(); ytLoadPlaylists(); ytRenderTree(); ytOpenNode('ymwave');
  } catch (err) {
    libStatus('Ошибка подключения: ' + err.message);
    showMsg('YANDEX MUSIC: ' + err.message.toUpperCase(), 5000);
  }
}

async function ymConnect() {
  libStatus('Открытие окна входа Яндекс ID...');
  try {
    const a = await ymApi('login');
    YT.signedIn = true;
    YT.account = a.handle || a.name;
    for (const k of await DB.keys()) if (k.startsWith('ym:')) await DB.del(k);
    libStatus('Подключено к Yandex Music как ' + YT.account + '.');
    showMsg('YANDEX MUSIC: ВХОД ВЫПОЛНЕН (' + YT.account.toUpperCase() + ')', 3000);
    ytAccount(); ytLoadPlaylists(); ytRenderTree(); ytOpenNode('ymwave');
  } catch (e) {
    await ymPromptToken('Не удалось войти через встроенное окно Яндекс ID (возможно, оно было закрыто или заблокировано).');
  }
}

async function ymOpenWave(push = true) {
  YM.waveActive = true;
  YM.waveIds.clear();
  YM.lastWaveId = '';

  const view = {
    node: 'ymwave',
    kind: 'track',
    title: 'My Wave',
    sub: 'Yandex Music · Бесконечный персональный поток',
    rows: [],
    loading: true,
    canMore: () => !YM.fetchingMore,
    onMore: async () => {
      await ymEnsureInfiniteWave(false);
    }
  };
  setView(view, push);

  try {
    const initial = await ymFetchWaveBatch(20, '');
    view.rows = initial.map(ytItem);
    if (view.rows.length) {
      const firstId = ymExtractTrackId(view.rows[0]);
      ymApi('waveFeedback', 'radioStarted', firstId, 0).catch(() => {});
    } else {
      view.empty = 'Не удалось загрузить треки My Wave.';
    }
  } catch (e) {
    view.empty = 'Ошибка загрузки: ' + e.message;
  }
  view.loading = false;
  if (L.view === view) renderView();
}

// Раздел «Favorite artists»
async function ymOpenArtists(push = true) {
  YM.waveActive = false;
  const view = {
    node: 'ymartists',
    kind: 'artist',
    title: 'Favorite artists',
    sub: 'Yandex Music',
    rows: [],
    loading: true
  };
  setView(view, push);

  try {
    const list = await ymApi('likedArtists');
    view.rows = (list || []).map(ytItem).filter(r => r && r.type === 'artist');
    view.sub = `Yandex Music · ${view.rows.length} любимых артистов`;
    if (!view.rows.length) {
      view.empty = 'У вас пока нет любимых артистов в Yandex Music.';
    }
  } catch (e) {
    view.empty = 'Ошибка загрузки: ' + e.message;
  }
  view.loading = false;
  if (L.view === view) renderView();
  document.querySelectorAll('[data-node]').forEach(el => {
    el.classList.toggle('sel', el.dataset.node === 'ymartists');
  });
}

// Гарантируем пункт «Favorite artists» в левом дереве библиотеки
function ymSyncArtistsTreeNode() {
  if (typeof YT === 'undefined' || !YT.on || YT.svc !== 'ym' || !YT.signedIn) return;
  const waveEl = document.querySelector('[data-node="ymwave"]');
  if (!waveEl) return;

  let artEl = document.querySelector('[data-node="ymartists"]');
  if (!artEl) {
    artEl = waveEl.cloneNode(true);
    artEl.dataset.node = 'ymartists';
    waveEl.insertAdjacentElement('afterend', artEl);
  }
  const labelEl = artEl.querySelector('.tn-lb, .lb, span:last-child') || artEl;
  if (labelEl.textContent.trim() !== 'Favorite artists') {
    labelEl.textContent = 'Favorite artists';
  }
  artEl.classList.toggle('sel', typeof L !== 'undefined' && L.view?.node === 'ymartists');
}

// Перехватываем и pointerdown, и click (capture: true), чтобы гарантированно открыть «Favorite artists»
function ymHandleArtistsNav(ev) {
  const nodeEl = ev.target && ev.target.closest ? ev.target.closest('[data-node]') : null;
  if (!nodeEl) return;
  const nodeId = nodeEl.dataset.node;
  const text = (nodeEl.textContent || '').trim();
  if (nodeId === 'ymartists' || text === 'Favorite artists' || text === 'Favorite artists') {
    ev.preventDefault();
    ev.stopPropagation();
    ev.stopImmediatePropagation();
    if (ev.type === 'click') {
      ymOpenArtists(true);
    }
  }
}
document.addEventListener('pointerdown', ymHandleArtistsNav, true);
document.addEventListener('click', ymHandleArtistsNav, true);

function ymAttachLikedPagination() {
  ymSyncArtistsTreeNode();

  if (typeof L === 'undefined' || !L.view || L.view.node !== 'ytliked') return;
  if (typeof YT === 'undefined' || !YT.on || YT.svc !== 'ym') return;
  if (L.view._ymLikedHooked) return;

  L.view._ymLikedHooked = true;
  YM.likedHasMore = true;

  L.view.canMore = () => !YM.likedBusy && YM.likedHasMore && Array.isArray(L.view.rows) && L.view.rows.length > 0;
  L.view.onMore = async () => {
    if (YM.likedBusy || !YM.likedHasMore || !Array.isArray(L.view.rows)) return;
    YM.likedBusy = true;
    if (typeof renderView === 'function') renderView();
    if (typeof libStatus === 'function') libStatus('Загрузка следующих треков of «Liked songs»...');
    try {
      const offset = L.view.rows.length;
      const res = await ymApi('likedSlice', offset, 150);
      const rows = (res?.items || []).map(ytItem);
      const seen = new Set(L.view.rows.map(r => r && r.uri));
      const uniqueRows = rows.filter(r => r && !seen.has(r.uri));
      L.view.rows.push(...uniqueRows);
      YM.likedTotal = Number(res?.total) || L.view.rows.length;
      YM.likedHasMore = Boolean(res?.hasMore) && uniqueRows.length > 0;
      if (YM.likedTotal > 0) {
        L.view.sub = `Yandex Music · ${L.view.rows.length} of ${YM.likedTotal}`;
      }
      if (typeof libStatus === 'function') {
        libStatus(YM.likedHasMore
          ? `Loaded ${L.view.rows.length} of ${YM.likedTotal} liked songs.`
          : `Загружены все ${L.view.rows.length} liked songs.`);
      }
    } catch (e) {
      if (typeof libStatus === 'function') libStatus('Ошибка подгрузки: ' + e.message);
    } finally {
      YM.likedBusy = false;
      if (typeof renderView === 'function') renderView();
    }
  };
  if (typeof renderView === 'function') renderView();
}

setInterval(ymAttachLikedPagination, 250);

setTimeout(async () => {
  try {
    if (typeof DB !== 'undefined' && DB.keys) {
      for (const k of await DB.keys()) {
        if (k.startsWith('ym:')) await DB.del(k);
      }
    }
    if (typeof YT !== 'undefined' && YT.on && YT.svc === 'ym' && YT.signedIn && typeof ytLoadPlaylists === 'function') {
      ytLoadPlaylists(true);
    }
  } catch {}
}, 1500);

(function registerYandexInEngine() {
  if (typeof WEB !== 'undefined' && !WEB.ym) {
    WEB.ym = {
      name: 'Yandex Music',
      up: 'YANDEX MUSIC',
      pre: 'ym:',
      row: 'ym',
      cls: 'svc-ym',
      color: '#FFCC00',
      hue: 48,
      volFrom: 48,
      volTo: 28,
      snap: true,
      logo: 'ndLogo2',
      logoColor: '#FFCC00',
      queue: 'myQueueYM',
      liked: 'Liked songs',
      edit: false,
      likeOn: 'Like on Yandex Music',
      likeOff: 'Remove from Likes'
    };
  }
  if (typeof ROW_SVC !== 'undefined') ROW_SVC.ym = 'ym';
  if (typeof SVC_NAME !== 'undefined') SVC_NAME.ym = 'Yandex Music';
  if (typeof SVC_CLS !== 'undefined') SVC_CLS.ym = 'svc-ym';
  if (typeof SVC_SWITCH !== 'undefined' && !SVC_SWITCH.some(x => x[0] === 'ym')) {
    SVC_SWITCH.splice(2, 0, ['ym', 'YANDEX MUSIC', 'Yandex Music', 'Слушать Yandex Music и My Wave']);
  }
})();


// Фикс подсветки светодиодных индикаторов (LED) на активных кнопках ВКЛ., АВТО, СЛУЧ., ЭКВЛ, ПЛ
(function injectYandexLedFix() {
  if (document.getElementById('ym-led-indicator-fix')) return;
  const st = document.createElement('style');
  st.id = 'ym-led-indicator-fix';
  st.textContent = `
    .led-btn.on i,
    .on > i,
    #eq-on.on i,
    #eq-auto.on i,
    #tog-shuf.on i,
    #tog-rep.on i,
    #tog-eq.on i,
    #tog-pl.on i {
      background: #FFCC00 !important;
      background-color: #FFCC00 !important;
      box-shadow: 0 0 5px #FFCC00, inset 0 0 2px #fff !important;
      border-color: #ffe066 !important;
    }
  `;
  document.head.appendChild(st);
})();

// Индикатор-кнопка лайка ♥ в главном окне плеера (выровнен по линейке без наезда на логотип)
(function initYandexMainHeart() {
  if (document.getElementById('ym-main-heart-style')) return;
  const st = document.createElement('style');
  st.id = 'ym-main-heart-style';
  st.textContent = `
    body.ym-heart-row #tog-shuf {
      padding-left: 2px !important;
      padding-right: 2px !important;
      width: 39px !important;
      min-width: 39px !important;
      letter-spacing: -0.5px !important;
    }
    body.ym-heart-row #tog-rep {
      width: 21px !important;
      min-width: 21px !important;
      padding-left: 1px !important;
      padding-right: 1px !important;
    }
    #ym-main-heart {
      position: absolute !important;
      display: none;
      align-items: center;
      justify-content: center;
      width: 18px !important;
      min-width: 18px !important;
      padding: 0 !important;
      cursor: pointer;
      user-select: none;
      background: linear-gradient(180deg, #e6e8ec 0%, #c8ccd4 100%);
      border: 1px solid #2b2e36;
      box-shadow: inset 1px 1px 0 #ffffff, inset -1px -1px 0 #8a909c;
      border-radius: 1px;
      box-sizing: border-box;
      z-index: 5;
      transition: filter 0.12s ease, transform 0.08s ease;
    }
    #ym-main-heart.visible {
      display: flex !important;
    }
    #ym-main-heart svg {
      width: 10px;
      height: 10px;
      display: block;
      fill: #6c727f;
      stroke: #2b2e36;
      stroke-width: 1.4;
      transition: fill 0.12s ease, filter 0.12s ease;
    }
    #ym-main-heart:hover svg {
      fill: #d4a000;
    }
    #ym-main-heart:active {
      box-shadow: inset 1px 1px 0 #8a909c, inset -1px -1px 0 #ffffff;
    }
    #ym-main-heart.liked svg {
      fill: #FFCC00 !important;
      stroke: #4d3800 !important;
      filter: drop-shadow(0 0 2px rgba(255, 204, 0, 0.9));
    }
    #ym-main-heart.busy {
      opacity: 0.5;
      pointer-events: none;
    }
  `;
  document.head.appendChild(st);

  let lastCheckedId = '';
  let currentLiked = false;
  let origShufLeft = null;

  function layoutHeartRow(btn) {
    const shuf = document.getElementById('tog-shuf');
    const rep = document.getElementById('tog-rep');
    if (!shuf || !rep || !btn) return;

    if (origShufLeft === null) {
      origShufLeft = shuf.offsetLeft;
    }

    const sLeft = Math.max(150, origShufLeft - 3);
    const sTop = shuf.offsetTop;
    const sHeight = shuf.offsetHeight || 15;

    shuf.style.setProperty('left', sLeft + 'px', 'important');

    const repLeft = sLeft + 39 + 1;
    rep.style.setProperty('left', repLeft + 'px', 'important');
    rep.style.setProperty('top', sTop + 'px', 'important');

    const heartLeft = repLeft + 21 + 1;
    btn.style.setProperty('left', heartLeft + 'px', 'important');
    btn.style.setProperty('top', sTop + 'px', 'important');
    btn.style.setProperty('height', sHeight + 'px', 'important');
  }

  function resetHeartRow() {
    const shuf = document.getElementById('tog-shuf');
    const rep = document.getElementById('tog-rep');
    if (shuf && origShufLeft !== null) {
      shuf.style.removeProperty('left');
    }
    if (rep) {
      rep.style.removeProperty('left');
      rep.style.removeProperty('top');
    }
  }

  function ensureHeartButton() {
    let btn = document.getElementById('ym-main-heart');
    if (!btn) {
      const anchor = document.getElementById('tog-rep') || document.getElementById('tog-shuf');
      if (!anchor || !anchor.parentNode) return null;
      btn = document.createElement('span');
      btn.id = 'ym-main-heart';
      btn.innerHTML = '<svg viewBox="0 0 16 16"><path d="M8 14.2S1.5 9.8 1.5 5.2C1.5 3.1 3.1 1.5 5.1 1.5c1.2 0 2.3.6 2.9 1.6.6-1 1.7-1.6 2.9-1.6 2 0 3.6 1.6 3.6 3.7 0 4.6-6.5 9-6.5 9z"/></svg>';
      btn.title = 'Проверить / поставить лайк в Yandex Music';
      btn.addEventListener('click', async (e) => {
        e.preventDefault();
        e.stopPropagation();
        const cur = (typeof S !== 'undefined' && S.track) || null;
        const tid = ymExtractTrackId(cur) || SCP.id;
        if (!/^\d+$/.test(tid) || btn.classList.contains('busy')) return;

        btn.classList.add('busy');
        const nextState = !currentLiked;
        try {
          await ymApi(nextState ? 'like' : 'unlike', [tid]);
          currentLiked = nextState;
          btn.classList.toggle('liked', currentLiked);
          btn.title = currentLiked
            ? 'В «Liked songs» Yandex Music (нажмите, чтобы убрать)'
            : 'Add to Liked songs Yandex Music';
          if (typeof DB !== 'undefined' && DB.del) await DB.del('ym:liked').catch(() => {});
          if (typeof showMsg === 'function') {
            showMsg(currentLiked ? 'ДОБАВЛЕНО В «МНЕ НРАВИТСЯ» ЯНДЕКС МУЗЫКИ' : 'УБРАНО ИЗ «МНЕ НРАВИТСЯ» ЯНДЕКС МУЗЫКИ', 2200);
          }
        } catch (err) {
          if (typeof showMsg === 'function') showMsg('ОШИБКА ЛАЙКА: ' + String(err.message || err).toUpperCase(), 3500);
        } finally {
          btn.classList.remove('busy');
        }
      });
      anchor.insertAdjacentElement('afterend', btn);
    }
    return btn;
  }

  async function refreshHeartState() {
    const btn = ensureHeartButton();
    if (!btn) return;

    const isYmMode = typeof YT !== 'undefined' && YT.on && YT.svc === 'ym';
    if (!isYmMode) {
      btn.classList.remove('visible');
      document.body.classList.remove('ym-heart-row');
      resetHeartRow();
      lastCheckedId = '';
      return;
    }

    document.body.classList.add('ym-heart-row');
    btn.classList.add('visible');
    layoutHeartRow(btn);

    const cur = (typeof S !== 'undefined' && S.track) || null;
    const tid = ymExtractTrackId(cur) || SCP.id || '';

    if (!/^\d+$/.test(tid)) {
      currentLiked = false;
      btn.classList.remove('liked');
      btn.title = 'Select a track to like on Yandex Music';
      lastCheckedId = '';
      return;
    }

    if (tid === lastCheckedId) return;
    lastCheckedId = tid;

    try {
      const res = await ymApi('isLiked', tid);
      if (lastCheckedId !== tid) return;
      currentLiked = Boolean(res && res.liked);
      btn.classList.toggle('liked', currentLiked);
      btn.title = currentLiked
        ? 'В «Liked songs» Yandex Music (нажмите, чтобы убрать)'
        : 'Add to Liked songs Yandex Music';
    } catch {}
  }

  setInterval(refreshHeartState, 400);
})();

// 1. Открытие раздела «Favorite albums» в библиотеке
async function ymOpenAlbums(push = true) {
  const view = {
    node: 'ymalbums',
    kind: 'album',
    cards: true,
    title: 'Favorite albums',
    sub: 'Yandex Music',
    rows: [],
    loading: true
  };
  setView(view, push);
  try {
    const items = await ytCached('ym:likedAlbumsV2', 120000, () => ymApi('likedAlbums'));
    view.rows = (items || []).map(ytItem).filter(Boolean);
    if (!view.rows.length) view.empty = 'В Yandex Music пока нет сохранённых альбомов.';
  } catch (e) {
    view.empty = 'Не удалось загрузить альбомы: ' + e.message;
  }
  view.loading = false;
  if (L.view === view) renderView();
}

// 2. Fallback для получения построчного LRC-текста с серверов Яндекса, если в общей базе текста нет
async function ymFallbackLyrics(t) {
  if (!t) return null;
  const isYmTrack = svcOfRow(t) === 'ym' || (typeof YT !== 'undefined' && YT.on && YT.svc === 'ym');
  if (!isYmTrack) return null;
  const tid = ymExtractTrackId(t) || (typeof SCP !== 'undefined' ? SCP.id : '');
  if (!/^\d+$/.test(tid)) return null;
  try {
    const res = await ytCached('lyrym:' + tid, 86400000, () => ymApi('lyrics', tid));
    return res && (res.syncedLyrics || res.plainLyrics) ? res : null;
  } catch {
    return null;
  }
}

// 3. Нативное перемещаемое и прилипающее окно настройки «My Wave» в теме Soranix (.win.classic)
(function initNativeWaveWindowStyles() {
  if (document.getElementById('ym-wave-native-win-style')) return;
  const st = document.createElement('style');
  st.id = 'ym-wave-native-win-style';
  st.textContent = `
    #w-ymwave {
      position: fixed !important;
      width: 395px;
      min-width: 395px;
      max-width: none !important;
      height: auto;
      z-index: 9500 !important;
      display: block;
    }
    #w-ymwave.hidden {
      display: none !important;
    }
    #w-ymwave .title {
      cursor: move;
    }
    #w-ymwave .ym-w-body {
      padding: 8px 10px 10px;
      font-size: 11px;
    }
    #w-ymwave .ym-w-group {
      margin-bottom: 7px;
      padding: 5px 7px;
      border: 1px solid rgba(255, 255, 255, 0.12);
      background: rgba(0, 0, 0, 0.25);
    }
    #w-ymwave .ym-w-label {
      font-size: 10px;
      text-transform: uppercase;
      letter-spacing: 0.4px;
      margin-bottom: 5px;
      opacity: 0.85;
    }
    #w-ymwave .ym-w-btns {
      display: flex;
      flex-wrap: wrap;
      gap: 4px;
    }
    /* Используем родные стили .led-btn как у эквалайзера */
    #w-ymwave .led-btn {
      position: static !important;
      display: inline-flex !important;
      align-items: center;
      gap: 4px;
      height: 17px !important;
      padding: 0 6px 0 4px !important;
      cursor: pointer;
      user-select: none;
    }
    #w-ymwave .led-btn.on i {
      background: #FFCC00 !important;
      box-shadow: 0 0 4px #FFCC00 !important;
    }
    #w-ymwave .ym-w-foot {
      display: flex;
      justify-content: flex-end;
      gap: 5px;
      margin-top: 8px;
      padding-top: 6px;
      border-top: 1px solid rgba(255, 255, 255, 0.12);
    }
    #w-ymwave .ym-w-foot .btn {
      position: static !important;
      height: 19px;
      padding: 0 8px;
      cursor: pointer;
    }
  `;
  document.head.appendChild(st);
})();

function wireDockableDrag(winEl) {
  const titleEl = winEl.querySelector('.title');
  if (!titleEl || winEl.dataset.ymDragWired) return;
  winEl.dataset.ymDragWired = '1';

  const SNAP = 12; // порог магнитного прилипания к окнам и краям экрана (как в Soranix)
  let dragging = false;
  let startX = 0, startY = 0, origLeft = 0, origTop = 0;

  titleEl.addEventListener('pointerdown', (e) => {
    if (e.target.closest('.tbtn')) return;
    e.preventDefault();
    dragging = true;
    const rect = winEl.getBoundingClientRect();
    startX = e.clientX;
    startY = e.clientY;
    origLeft = rect.left;
    origTop = rect.top;
    titleEl.setPointerCapture(e.pointerId);
  });

  titleEl.addEventListener('pointermove', (e) => {
    if (!dragging) return;
    let nextL = origLeft + (e.clientX - startX);
    let nextT = origTop + (e.clientY - startY);
    const w = winEl.offsetWidth;
    const h = winEl.offsetHeight;
    const vw = window.innerWidth;
    const vh = window.innerHeight;

    // Прилипание к краям экрана
    if (Math.abs(nextL) <= SNAP) nextL = 0;
    if (Math.abs(nextT) <= SNAP) nextT = 0;
    if (Math.abs(nextL + w - vw) <= SNAP) nextL = vw - w;
    if (Math.abs(nextT + h - vh) <= SNAP) nextT = vh - h;

    // Магнитное прилипание ко всем остальным видимым окнам Soranix (#w-main, #w-pl, #w-lib, #w-eq, #w-lyr)
    document.querySelectorAll('.win').forEach((other) => {
      if (other === winEl || other.offsetParent === null) return;
      const r = other.getBoundingClientRect();
      if (r.width === 0 || r.height === 0) return;

      const overlapY = nextT < r.bottom + SNAP && nextT + h > r.top - SNAP;
      const overlapX = nextL < r.right + SNAP && nextL + w > r.left - SNAP;

      if (overlapY) {
        if (Math.abs(nextL - r.right) <= SNAP) nextL = r.right;
        if (Math.abs((nextL + w) - r.left) <= SNAP) nextL = r.left - w;
        if (Math.abs(nextL - r.left) <= SNAP) nextL = r.left;
        if (Math.abs((nextL + w) - r.right) <= SNAP) nextL = r.right - w;
      }
      if (overlapX) {
        if (Math.abs(nextT - r.bottom) <= SNAP) nextT = r.bottom;
        if (Math.abs((nextT + h) - r.top) <= SNAP) nextT = r.top - h;
        if (Math.abs(nextT - r.top) <= SNAP) nextT = r.top;
        if (Math.abs((nextT + h) - r.bottom) <= SNAP) nextT = r.bottom - h;
      }
    });

    winEl.style.left = Math.max(0, Math.min(vw - w, Math.round(nextL))) + 'px';
    winEl.style.top = Math.max(0, Math.min(vh - h, Math.round(nextT))) + 'px';
    if (typeof reportShape === 'function') reportShape();
  });

  const endDrag = (e) => {
    if (!dragging) return;
    dragging = false;
    try { titleEl.releasePointerCapture(e.pointerId); } catch {}
    localStorage.setItem('ym_wave_win_pos', JSON.stringify({
      left: parseInt(winEl.style.left, 10) || 120,
      top: parseInt(winEl.style.top, 10) || 120
    }));
    if (typeof reportShape === 'function') reportShape();
  };

  titleEl.addEventListener('pointerup', endDrag);
  titleEl.addEventListener('pointercancel', endDrag);
}

window.ymOpenWaveSettings = async function ymOpenWaveSettings() {
  let win = document.getElementById('w-ymwave');
  const cur = await ymApi('getWaveSettings').catch(() => ({ moodEnergy: '', diversity: '', language: '' }));

  const state = {
    moodEnergy: cur.moodEnergy || '',
    diversity: cur.diversity || '',
    language: cur.language || ''
  };

  const GROUPS = [
    {
      key: 'moodEnergy',
      title: 'Mood',
      options: [
        { val: '', label: 'Any' },
        { val: 'active', label: 'Energetic' },
        { val: 'fun', label: 'Joyful' },
        { val: 'calm', label: 'Calm' },
        { val: 'sad', label: 'Sad' }
      ]
    },
    {
      key: 'diversity',
      title: 'Character',
      options: [
        { val: '', label: 'Any' },
        { val: 'favorite', label: 'Favorite' },
        { val: 'discover', label: 'Unfamiliar' },
        { val: 'popular', label: 'Popular' }
      ]
    },
    {
      key: 'language',
      title: 'Language',
      options: [
        { val: '', label: 'Any' },
        { val: 'russian', label: 'Russian' },
        { val: 'not-russian', label: 'Foreign' },
        { val: 'without-words', label: 'Instrumental' }
      ]
    }
  ];

  if (!win) {
    win = document.createElement('div');
    win.className = 'win classic hidden';
    win.id = 'w-ymwave';
    win.dataset.win = 'ymwave';

    const host = document.getElementById('desktop') || document.body;
    host.appendChild(win);
  }

  const groupsHtml = GROUPS.map(g => {
    const btnsHtml = g.options.map(opt => {
      const isOn = state[g.key] === opt.val;
      return `<span class="led-btn ym-led-opt${isOn ? ' on' : ''}" data-group="${g.key}" data-val="${opt.val}"><i></i><span>${opt.label}</span></span>`;
    }).join('');
    return `<div class="ym-w-group"><div class="ym-w-label">${g.title}</div><div class="ym-w-btns">${btnsHtml}</div></div>`;
  }).join('');

  // Точная HTML-структура окон Soranix (как у Плейлиста и Эквалайзера) для автоматического применения темы и скина
  win.innerHTML = `
    <div class="zoom">
      <div class="title">
        <span class="ridge"></span><span class="tname" data-px="MY WAVE">MY WAVE</span><span class="ridge"></span>
        <span class="tbtn" id="ym-wave-close" title="Закрыть">&times;</span>
      </div>
      <div class="body ym-w-body">
        ${groupsHtml}
        <div class="ym-w-foot">
          <button type="button" class="btn" id="ym-wave-reset">Reset</button>
          <button type="button" class="btn" id="ym-wave-apply">Apply</button>
        </div>
      </div>
    </div>
  `;

  // Восстанавливаем сохранённую позицию или ставим рядом с библиотекой
  let savedPos = null;
  try { savedPos = JSON.parse(localStorage.getItem('ym_wave_win_pos') || 'null'); } catch {}
  if (savedPos && typeof savedPos.left === 'number') {
    win.style.left = savedPos.left + 'px';
    win.style.top = savedPos.top + 'px';
  } else {
    const lib = document.getElementById('w-lib');
    const lr = lib ? lib.getBoundingClientRect() : { left: 100, top: 100 };
    win.style.left = Math.max(20, Math.round(lr.left + 40)) + 'px';
    win.style.top = Math.max(20, Math.round(lr.top + 40)) + 'px';
  }

  win.classList.remove('hidden');
  wireDockableDrag(win);
  if (typeof reportShape === 'function') reportShape();

  const closeWin = () => {
    win.classList.add('hidden');
    if (typeof reportShape === 'function') reportShape();
  };

  win.querySelector('#ym-wave-close').addEventListener('click', closeWin);

  win.querySelectorAll('.ym-led-opt').forEach(btn => {
    btn.addEventListener('click', () => {
      const gKey = btn.dataset.group;
      const val = btn.dataset.val;
      state[gKey] = val;
      win.querySelectorAll(`.ym-led-opt[data-group="${gKey}"]`).forEach(b => {
        b.classList.toggle('on', b.dataset.val === val);
      });
    });
  });

  win.querySelector('#ym-wave-reset').addEventListener('click', () => {
    state.moodEnergy = '';
    state.diversity = '';
    state.language = '';
    win.querySelectorAll('.ym-led-opt').forEach(b => {
      b.classList.toggle('on', b.dataset.val === '');
    });
  });

  win.querySelector('#ym-wave-apply').addEventListener('click', async () => {
    await ymApi('setWaveSettings', state);
    if (typeof DB !== 'undefined' && DB.del) await DB.del('ym:wave').catch(() => {});
    if (typeof showMsg === 'function') showMsg('НАСТРОЙКИ «МОЕЙ ВОЛНЫ» ПРИМЕНЕНЫ', 2200);
    if (typeof ymOpenWave === 'function') ymOpenWave(false);
  });
};

// Кнопка «Wave settings» в нижней панели окна библиотеки при открытой «My Wave»
(function injectWaveSettingsButton() {
  setInterval(() => {
    const isYmWave = typeof YT !== 'undefined' && YT.on && YT.svc === 'ym' && typeof L !== 'undefined' && L.view?.node === 'ymwave';
    let btn = document.getElementById('ym-wave-settings-btn');
    if (!isYmWave) {
      if (btn) btn.style.display = 'none';
      const w = document.getElementById('w-ymwave');
      if (w && !w.classList.contains('hidden')) w.classList.add('hidden');
      return;
    }
    const bar = document.getElementById('lib-more')?.parentNode || document.querySelector('#w-lib .lib-foot');
    if (!bar) return;
    if (!btn) {
      btn = document.createElement('button');
      btn.id = 'ym-wave-settings-btn';
      btn.className = 'btn';
      btn.textContent = 'Wave settings';
      btn.style.marginLeft = '6px';
      btn.onclick = () => window.ymOpenWaveSettings();
      bar.appendChild(btn);
    }
    btn.style.display = '';
  }, 500);
})();

// Фикс маски прозрачности Windows (reportShape):
// В app.js строка 1962 включает в маску клиппинга все элементы с классом `.dlg-back.dlg-float`.
// Добавляя `#w-ymwave` (когда он открыт) как невидимый или целевой блок `.dlg-back.dlg-float`,
// мы гарантируем, что `popupRects()` в `reportShape()` ВСЕГДА передаёт полный прямоугольник `395px` в `layerShape`!
(function initYmDlgFloatHook() {
  if (window.__ymDlgFloatHooked) return;
  window.__ymDlgFloatHooked = true;

  const ensureFloatClass = () => {
    const w = document.getElementById('w-ymwave');
    if (!w) return;
    const isVisible = !w.classList.contains('hidden') && w.style.display !== 'none' && w.offsetWidth > 0;
    w.classList.toggle('dlg-back', isVisible);
    w.classList.toggle('dlg-float', isVisible);
    if (isVisible) {
      w.style.setProperty('min-width', '395px', 'important');
      w.style.setProperty('max-width', 'none', 'important');
      w.style.setProperty('position', 'fixed', 'important');
      w.style.setProperty('z-index', '9500', 'important');
    }
  };

  setInterval(ensureFloatClass, 100);
})();

// Фикс белой вертикальной полосы и маски клиппинга:
// 1. Встраиваем внутреннюю подложку #ym-wave-overlay-bg с непрозрачным фоном темы (#232433) и обводкой,
//    а также вешаем на #w-ymwave класс `dlg` (штатный диалог Soranix), чтобы Windows shape-маска
//    и сам движок отрисовки гарантированно заливали весь прямоугольник 395px без прозрачных швов.
(function fixYmWaveOpaqueAndShape() {
  const applyFix = () => {
    const w = document.getElementById('w-ymwave');
    if (!w) return;
    const isVisible = !w.classList.contains('hidden') && w.style.display !== 'none';
    if (isVisible) {
      w.classList.add('dlg');
      w.style.setProperty('background', '#232433', 'important');
      w.style.setProperty('opacity', '1', 'important');
      w.style.setProperty('box-shadow', '0 4px 18px rgba(0,0,0,0.85)', 'important');
      const zoom = w.querySelector('.zoom');
      if (zoom) {
        zoom.style.setProperty('background', '#232433', 'important');
        zoom.style.setProperty('width', '100%', 'important');
      }
      const body = w.querySelector('.body');
      if (body) {
        body.style.setProperty('background', '#232433', 'important');
        body.style.setProperty('width', '100%', 'important');
      }
    } else {
      w.classList.remove('dlg');
    }
  };
  setInterval(applyFix, 100);
})();
(function(){if(window.__ymRes4)return;window.__ymRes4=1;const s=document.createElement('style');s.textContent='#w-ymwave{min-width:275px!important;min-height:210px!important;box-sizing:border-box!important}#w-ymwave .zoom{display:flex!important;flex-direction:column!important;height:100%!important;width:100%!important;box-sizing:border-box!important}#w-ymwave .ym-w-body{flex:1 1 auto!important;overflow-y:auto!important;overflow-x:hidden!important;box-sizing:border-box!important}#w-ymwave .ym-rs-r{position:absolute;top:14px;right:0;width:6px;bottom:14px;cursor:ew-resize;z-index:20}#w-ymwave .ym-rs-b{position:absolute;left:14px;right:14px;bottom:0;height:6px;cursor:ns-resize;z-index:20}#w-ymwave .ym-rs-se{position:absolute;right:1px;bottom:1px;width:14px;height:14px;cursor:nwse-resize;z-index:25;background:linear-gradient(135deg,transparent 45%,rgba(255,255,255,.45) 45%,rgba(255,255,255,.45) 55%,transparent 55%,transparent 70%,rgba(255,255,255,.45) 70%,rgba(255,255,255,.45) 80%,transparent 80%)}';document.head.appendChild(s);setInterval(()=>{const w=document.getElementById('w-ymwave');if(!w||w.dataset.rs4)return;w.dataset.rs4='1';try{const z=JSON.parse(localStorage.getItem('ym_wave_sz')||'null');if(z?.w>=275)w.style.width=z.w+'px';if(z?.h>=210)w.style.height=z.h+'px'}catch{}const mk=(c,m)=>{const d=document.createElement('div');d.className=c;d.onpointerdown=ev=>{ev.preventDefault();ev.stopPropagation();const r=w.getBoundingClientRect(),sx=ev.clientX,sy=ev.clientY,sw=r.width,sh=r.height;const mv=e=>{if(m==='r'||m==='se'){let nw=Math.max(275,Math.round(sw+e.clientX-sx));document.querySelectorAll('.win:not(.hidden)').forEach(o=>{if(o!==w){const b=o.getBoundingClientRect();if(Math.abs(r.left+nw-b.left)<10)nw=Math.round(b.left-r.left);if(Math.abs(r.left+nw-b.right)<10)nw=Math.round(b.right-r.left)}});w.style.setProperty('width',nw+'px','important')}if(m==='b'||m==='se'){let nh=Math.max(210,Math.round(sh+e.clientY-sy));document.querySelectorAll('.win:not(.hidden)').forEach(o=>{if(o!==w){const b=o.getBoundingClientRect();if(Math.abs(r.top+nh-b.top)<10)nh=Math.round(b.top-r.top);if(Math.abs(r.top+nh-b.bottom)<10)nh=Math.round(b.bottom-r.top)}});w.style.setProperty('height',nh+'px','important')}if(typeof reportShape==='function')reportShape()};const up=()=>{window.removeEventListener('pointermove',mv);window.removeEventListener('pointerup',up);const f=w.getBoundingClientRect();localStorage.setItem('ym_wave_sz',JSON.stringify({w:Math.round(f.width),h:Math.round(f.height)}));if(typeof reportShape==='function')reportShape()};window.addEventListener('pointermove',mv);window.addEventListener('pointerup',up)};return d};w.append(mk('ym-rs-r','r'),mk('ym-rs-b','b'),mk('ym-rs-se','se'))},250)})();
(function(){if(window.__ymAutoCloseWave)return;window.__ymAutoCloseWave=1;document.addEventListener('click',e=>{const b=e.target.closest('#w-ymwave button, #w-ymwave .btn');if(!b)return;const t=(b.textContent||'').trim();if(t==='Apply'||t==='Apply'){setTimeout(()=>{const w=document.getElementById('w-ymwave');if(!w)return;w.classList.add('hidden');w.classList.remove('open','dlg','dlg-back','dlg-float');w.style.removeProperty('display');if(typeof reportShape==='function')reportShape()},350)}},true)})();
(function(){if(window.__ymReopenWaveFix)return;window.__ymReopenWaveFix=1;document.addEventListener('click',e=>{const b=e.target.closest('button,.btn');if(!b)return;const t=(b.textContent||'').trim();if(t.includes('Wave settings')||t.includes('Wave settings')){setTimeout(()=>{const w=document.getElementById('w-ymwave');if(!w)return;w.classList.remove('hidden');w.style.removeProperty('display');w.classList.add('open','dlg','dlg-back','dlg-float');if(typeof reportShape==='function')reportShape()},50)}},true)})();
(function(){if(window.__ymI18nPatch)return;window.__ymI18nPatch=1;const t=s=>window.I18n?.t(s)||s;setInterval(()=>{document.querySelectorAll('#w-ymwave .ym-w-label,#w-ymwave .led-btn span,#w-ymwave .btn,#ym-wave-cfg-btn').forEach(el=>{const raw=el.dataset.ymRaw||(el.dataset.ymRaw=el.textContent.trim());const tr=t(raw);if(el.textContent!==tr)el.textContent=tr});const wt=document.querySelector('#w-ymwave .tname');if(wt){const tr=t('My Wave').toUpperCase();if(wt.textContent!==tr)wt.textContent=tr}},400)})();
(function(){if(window.__ymTreeI18n)return;window.__ymTreeI18n=1;const t=s=>window.I18n?.t(s)||s;setInterval(()=>{document.querySelectorAll('.tnode,[data-node]').forEach(el=>{const k=el.dataset.node;if(['ymwave','ymartists','ymalbums','ytliked'].includes(k)){const map={ymwave:'My Wave',ymartists:'Favorite artists',ymalbums:'Favorite albums',ytliked:'Liked songs'};const tr=t(map[k]);if(el.textContent.trim()!==tr)el.textContent=tr}});const hb=document.getElementById('ym-heart-btn');if(hb&&hb.title){const raw=hb.dataset.rawTitle||(hb.dataset.rawTitle=hb.title);const tr=t(raw);if(hb.title!==tr)hb.title=tr}},400)})();