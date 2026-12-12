/* Soranix for Android: loaded right after app.js, so these take the place of its desktop versions. */
/* Sound for the equalizer, visualizers and MilkDrop. On the desktop Soranix captures its own
   window's sound; Android has no such thing, so they're wired to the player itself (eq-frame.js
   runs in this page: the equalizer filters the player, and its output feeds the analyser). */
(() => {
  window.desktop = window.desktop || {};
  window.desktop.setEq = s => { window.__sxEq?.set(s); window.sxHiddenEq?.(s); };
  window.audioStart = async function () {
    if (!window.__sxEq) return false;
    const { ctx, tap } = __sxEq.listen();
    AUD.ctx = ctx;
    AUD.mix = ctx.createGain();
    AUD.an = ctx.createAnalyser(); AUD.an.fftSize = 2048; AUD.an.smoothingTimeConstant = 0.55;
    tap.connect(AUD.mix); AUD.mix.connect(AUD.an);
    // the music that plays in the hidden YouTube Music page (Spotify Free, YouTube Music): its
    // waveform comes over ~20 times a second (android-hidden.js) and plays here, silently, into
    // the same mix, so the visualizers, MilkDrop and the lyrics listener hear it too
    const remote = ctx.createScriptProcessor(1024, 0, 1);
    let wave = null, at = 0;
    remote.onaudioprocess = e => {
      const out = e.outputBuffer.getChannelData(0);
      if (!wave || performance.now() - at > 400) { out.fill(0); return; }
      for (let i = 0; i < out.length; i++) out[i] = (wave[i % wave.length] - 128) / 128;
    };
    remote.connect(AUD.mix);
    const keep = ctx.createGain(); keep.gain.value = 0; remote.connect(keep); keep.connect(ctx.destination);   // (runs only if it leads somewhere: silent)
    window.Capacitor?.Plugins?.SoranixNative?.addListener('hiddenAudio', ev => {
      try { const b = atob(ev.data); const a = new Uint8Array(b.length); for (let i = 0; i < b.length; i++) a[i] = b.charCodeAt(i); wave = a; at = performance.now(); } catch (e) {}
      if (ctx.state !== 'running') ctx.resume().catch(() => {});
    });
    AUD.freq = new Uint8Array(AUD.an.frequencyBinCount); AUD.time = new Uint8Array(AUD.an.fftSize);
    AUD.ok = true; AUD.src = AUD.mix;
    return true;
  };
})();

/* Skins: Android's file picker only offers the file types it knows, and it doesn't know .wsz, so
   skins in Downloads were greyed out. Here it offers every file; Soranix checks the skin itself
   (skinAdd: the name ends in .wsz or .zip, and it's a ZIP). */
window.skinPickFile = function () {
  const i = document.createElement('input'); i.type = 'file';
  i.onchange = () => i.files[0] && skinAdd(i.files[0]); i.click();
};
