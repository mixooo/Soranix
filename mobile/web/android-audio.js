/* Soranix for Android: loaded right after app.js, so these take the place of its desktop versions. */
/* Sound for the equalizer, visualizers and MilkDrop. On the desktop Soranix captures its own
   window's sound; Android has no such thing, so they're wired to the player itself (eq-frame.js
   runs in this page: the equalizer filters the player, and its output feeds the analyser). */
(() => {
  window.desktop = window.desktop || {};
  window.desktop.setEq = s => window.__sxEq?.set(s);
  window.audioStart = async function () {
    if (!window.__sxEq) return false;
    const { ctx, tap } = __sxEq.listen();
    AUD.ctx = ctx;
    AUD.mix = ctx.createGain();
    AUD.an = ctx.createAnalyser(); AUD.an.fftSize = 2048; AUD.an.smoothingTimeConstant = 0.55;
    tap.connect(AUD.mix); AUD.mix.connect(AUD.an);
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
