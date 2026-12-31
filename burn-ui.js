// The review is a floating Soranix window so library browsing and playback can continue.
let cdDialog = null;
const cdAvailable = () => !!window.desktop?.audioCd;
// (canDl: never SoundCloud, whose rules don't allow downloading its songs, nor stations)
const cdDownloadable = track => !!track && track.type !== 'episode' && !track.episode && canDl(track);
const cdError = error => String(error?.message || error).replace(/^Error invoking remote method '[^']+': (Error: )?/, '');

function burnPlaylist(tracks, name = '') {
  if (!cdAvailable()) return;
  if (cdDialog) {
    if (cdDialog.back.isConnected) cdDialog.back.dispatchEvent(new Event('pointerdown'));
    return showMsg('AN AUDIO CD JOB IS ALREADY OPEN', 2500);
  }

  const rows = tracks.map((track, index) => {
    const source = track && svcOfRow(track);
    const request = {
      title: (track?.name || 'Untitled').replace(/ \(Go\+\)$/, ''),
      artist: track ? idlArtist(track) : '',
      album: track ? idlAlbum(track) : '',
      dur: track?.dur || track?.duration_ms || 0,
      id: track?.idlId || (source === 'yt' ? track.id : ''),
      nd: source === 'nd' ? track.id : '',
      px: source === 'px' ? track.id : '',
      jf: source === 'jf' ? track.id : '',
    };
    const supported = cdDownloadable(track);
    return { index, request, source, on: supported, supported, status: supported ? 'Waiting' : 'Skipped · no downloadable song' };
  });
  const downloadable = rows.filter(row => row.supported).length;
  if (!downloadable) return showMsg('NO DOWNLOADABLE SONGS IN THIS LIST', 2500);

  const w = idlWindow('idl-cd', 'Burn Audio CD',
    `<div class="idl-tools"><b>${esc(name || 'Soranix playlist')}</b><span class="idl-count"></span></div>
    <div class="idl-tools"><label for="cd-drive">CD writer</label>
      <select class="idl-pick" id="cd-drive"><option value="">Checking for writers…</option></select>
      <button class="btn sm" data-scan>Refresh</button><span data-media></span></div>
    <div class="idl-list" aria-label="Playlist tracks and download matches"></div>
    <div class="dlg-note idl-msg" role="status"></div>
    <div class="dlg-btns"><button class="btn sm" data-first hidden>Select first 99</button><button class="btn yellow" data-go></button><button class="btn" data-close>Close</button></div>`);
  cdDialog = w;
  const { back } = w;
  const call = window.desktop.audioCd;
  const list = $('.idl-list', back);
  const count = $('.idl-count', back);
  const message = $('.idl-msg', back);
  const driveSelect = $('#cd-drive', back);
  const media = $('[data-media]', back);
  const refresh = $('[data-scan]', back);
  const action = $('[data-go]', back);
  const first = $('[data-first]', back);
  const close = $('[data-close]', back);
  let phase = 'select';
  let closed = false;
  let drives = [];
  let scanning = false;
  let sending = [];
  let jobReady = false;

  const say = (text, error = false) => {
    message.textContent = text;
    message.classList.toggle('bad', error);
  };
  const selected = () => rows.filter(row => row.on);
  const disc = () => drives.find(drive => drive.id === driveSelect.value);
  const review = () => phase === 'review';
  const length = sectors => fmt(Math.ceil(sectors / 75) * 1000);
  const rowHtml = row => {
    const match = row.result;
    const requested = [row.request.artist, row.request.title].filter(Boolean).join(' — ');
    const source = match?.saved ? 'Saved download' : row.request.nd ? 'Navidrome' : row.request.px ? 'Plex' : row.request.jf ? 'Jellyfin' : 'YouTube Music';
    const found = [match?.artist || row.match?.artists?.join(', '), match?.title || row.match?.title].filter(Boolean).join(' — ');
    const check = match?.sectors && ((row.score != null && row.score < 0.8)
      || (row.request.dur && Math.abs(row.request.dur - match.duration) > 15000));
    const detail = match?.sectors ? `${found || requested} · ${source} · ${fmt(match.duration)}${check ? ' · Check match' : ''}` : row.status;
    const state = match?.sectors ? check ? 'maybe' : 'ok' : row.failed ? 'bad' : row.on ? 'wait' : 'skip';
    const canTick = phase === 'select' ? row.supported : review() && match?.sectors;
    const retry = jobReady && review() && row.failed && sending.includes(row);
    return `<div class="idl-row ${state}" data-index="${row.index}">
      <input type="checkbox" class="idl-ck" aria-label="Include ${esc(requested)}" ${row.on ? 'checked' : ''} ${canTick ? '' : 'disabled'}>
      <span class="n">${row.index + 1}.</span><span class="a" title="${esc(requested)}">${esc(requested)}</span>
      <span class="b" title="${esc(detail)}">${esc(detail)}</span>
      ${retry ? `<button class="btn sm" data-retry aria-label="Retry ${esc(requested)}">Retry</button>` : '<span></span>'}</div>`;
  };
  const renderRow = row => {
    const element = $(`[data-index="${row.index}"]`, list);
    if (element) element.outerHTML = rowHtml(row);
  };
  const updateControls = () => {
    const chosen = selected();
    const sectors = chosen.length ? chosen.reduce((sum, row) => sum + (row.result?.sectors || 0), 0) + (chosen.length - 1) * 150 : 0;
    const current = disc();
    const tooLong = !!current?.sectors && sectors > current.sectors;
    const skipped = rows.length - chosen.length;
    count.textContent = `${chosen.length} selected${skipped ? `, ${skipped} excluded` : ''}${sectors ? ` · ${length(sectors)} with track gaps` : ''}`;
    media.textContent = scanning ? 'Checking drive…' : !current ? 'No writer found' : !current.blank ? 'Insert a blank CD-R or CD-RW' :
      current.sectors ? `${length(current.sectors)} available${tooLong ? ' · Remove tracks to fit' : ''}` : 'Blank CD detected';
    first.hidden = phase !== 'select' || downloadable <= 99;
    action.hidden = phase === 'done';
    action.textContent = phase === 'select' ? 'Prepare tracks' : phase === 'prepare' || phase === 'retry' ? 'Preparing…' : phase === 'burn' ? 'Burning…' : 'Burn CD';
    action.disabled = phase === 'select' ? !chosen.length || chosen.length > 99
      : !review() || !chosen.length || !current?.blank || tooLong || scanning;
    refresh.disabled = scanning || phase === 'burn';
    driveSelect.disabled = scanning || phase === 'burn' || !drives.length;
    close.disabled = phase === 'burn';
    close.textContent = phase === 'prepare' || phase === 'retry' ? 'Cancel' : 'Close';
  };
  const render = () => { list.innerHTML = rows.map(rowHtml).join(''); updateControls(); };

  async function scanWriters() {
    scanning = true;
    updateControls();
    const previous = driveSelect.value;
    try {
      drives = await call('scan');
      driveSelect.replaceChildren(...drives.map(drive => new Option(drive.label || 'CD writer', drive.id)));
      if (!drives.length) driveSelect.add(new Option('No CD writer', ''));
      if (drives.some(drive => drive.id === previous)) driveSelect.value = previous;
      else if (drives.some(drive => drive.blank)) driveSelect.value = drives.find(drive => drive.blank).id;
    } catch (error) {
      drives = [];
      driveSelect.replaceChildren(new Option('Writer unavailable', ''));
      if (!closed) say(cdError(error), true);
    } finally { scanning = false; updateControls(); }
  }

  function applyResult(row, result) {
    row.result = result;
    row.failed = !result?.sectors;
    row.on = !row.failed;
    if (row.failed) row.status = result?.error || 'Could not prepare this track';
  }

  async function findSource(row, retry = false) {
    const { request } = row;
    if (request.id || request.nd || request.px || request.jf) return true;
    row.status = 'Looking up on YouTube Music…';
    renderRow(row);
    try {
      const match = await idlFind(request, retry);
      row.match = match.best;
      row.score = match.score;
      if (row.match) request.id = row.match.videoId;
      else row.status = 'No suitable YouTube Music match';
    } catch (error) { row.status = cdError(error); }
    row.failed = !request.id;
    row.on = !row.failed;
    if (!closed) renderRow(row);
    return !!request.id;
  }

  async function prepare() {
    phase = 'prepare';
    sending = selected();
    render();
    say('Checking your existing downloads…');
    try {
      const saved = await call('prepare', { name, items: sending.map(row => row.request) });
      if (closed) return;
      jobReady = true;
      const missing = [];
      sending.forEach((row, index) => {
        if (saved[index]?.sectors) applyResult(row, saved[index]);
        else missing.push(index);
      });
      render();

      if (missing.length) {
        say('Finding and downloading the remaining tracks…');
        let next = 0;
        const wanted = [];
        const find = async () => {
          while (!closed && next < missing.length) {
            const index = missing[next++];
            const row = sending[index];
            if (await findSource(row)) wanted.push({ index, id: row.request.id });
          }
        };
        await Promise.all([find(), find()]);
        if (closed) return;
        try {
          const results = await call('fill', wanted);
          if (closed) return;
          for (const { index } of wanted) applyResult(sending[index], results[index]);
        } catch (error) {
          if (closed) return;
          for (const { index } of wanted) applyResult(sending[index], { error: cdError(error) });
        }
      }

      const ready = selected().length;
      const reused = saved.filter(track => track?.saved).length;
      phase = 'review';
      say(ready ? `${reused ? `Reused ${songs(reused)} from your downloads. ` : ''}Review the recordings and lengths before burning.`
        : 'No songs could be prepared. Retry individual tracks below.', !ready);
      if (ready && !w.active()) showMsg('AUDIO CD TRACKS READY TO REVIEW', 3500);
    } catch (error) {
      if (!closed) {
        phase = 'review';
        for (const row of sending) if (!row.result?.sectors) applyResult(row, { error: cdError(error) });
        say(cdError(error), true);
      }
    } finally {
      if (closed && cdDialog === w) cdDialog = null;
      if (!closed) render();
    }
  }

  async function retryTrack(row) {
    if (!jobReady || !review() || !row.failed) return;
    phase = 'retry';
    row.failed = false;
    row.status = 'Retrying…';
    render();
    say(`Retrying ${row.request.title}…`);
    try {
      if (await findSource(row, true) && !closed) {
        const index = sending.indexOf(row);
        const results = await call('fill', [{ index, id: row.request.id }]);
        if (!closed) applyResult(row, results[index]);
      }
      if (!closed) say(row.failed ? row.status : 'Track ready. Review the recording before burning.', row.failed);
    } catch (error) {
      if (!closed) {
        applyResult(row, { error: cdError(error) });
        say(cdError(error), true);
      }
    } finally {
      if (closed && cdDialog === w) cdDialog = null;
      if (!closed) { phase = 'review'; render(); }
    }
  }

  async function burn() {
    const tracks = selected().map(row => sending.indexOf(row));
    phase = 'burn';
    render();
    say('Checking the disc before writing…');
    try {
      await call('burn', { drive: driveSelect.value, tracks });
      phase = 'done';
      say(`Audio CD finished. ${songs(tracks.length)} written.`);
      if (!w.active()) showMsg('AUDIO CD FINISHED', 3500);
    } catch (error) {
      phase = 'review';
      await scanWriters();
      say(cdError(error), true);
    } finally { render(); }
  }

  const onProgress = event => {
    if (event.type === 'tools') say('Getting the audio download tools for the first time…');
    if (event.type === 'prepare') {
      const row = sending[event.index];
      if (!row) return;
      row.status = event.error || ({
        downloading: `Downloading · ${event.pct || 0}%`, waiting: event.note,
        reusing: 'Preparing saved download…', converting: 'Converting for audio CD…', ready: 'Prepared',
      })[event.state] || event.state;
      row.failed = event.state === 'error';
      renderRow(row);
    }
    if (event.type === 'track') say(`Writing track ${event.index} of ${event.total}…`);
    if (event.type === 'busy') showMsg('A CD IS BEING BURNED: WAIT UNTIL IT IS DONE', 3500);
    if (event.type === 'finalizing') say('Finalizing the audio CD…');
  };
  const unsubscribe = window.desktop.onAudioCd(onProgress);
  w.canClose = () => phase !== 'burn';
  w.onClose = () => {
    closed = true;
    unsubscribe();
    call('cancel').catch(() => {});
    if (phase !== 'prepare' && phase !== 'retry') cdDialog = null;
  };
  list.addEventListener('click', event => {
    const button = event.target.closest('[data-retry]');
    if (!button) return;
    retryTrack(rows[Number(button.closest('.idl-row').dataset.index)]);
  });
  list.addEventListener('change', event => {
    if (!event.target.matches('.idl-ck')) return;
    const row = rows[Number(event.target.closest('.idl-row').dataset.index)];
    row.on = event.target.checked;
    updateControls();
  });
  driveSelect.onchange = updateControls;
  refresh.onclick = scanWriters;
  first.onclick = () => {
    let remaining = 99;
    for (const row of rows) row.on = row.supported && remaining-- > 0;
    render();
  };
  action.onclick = () => phase === 'select' ? prepare() : burn();
  close.onclick = () => w.close();
  render();
  scanWriters();
  if (downloadable <= 99) prepare();
  else say('An audio CD holds at most 99 tracks. Uncheck tracks you want to leave out, then prepare the selection.');
}

const cdButton = $('#mx-burn');
if (!cdAvailable()) cdButton?.remove();
else if (cdButton) cdButton.onclick = () => {
  const list = mixById(MXV.sel);
  if (list) burnPlaylist(list.songs, list.name);
};
