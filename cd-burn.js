const fs = require('fs');
const path = require('path');
const { spawn } = require('child_process');
const { createInterface } = require('readline');

const MAX_TRACKS = 99;
const powershell = path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'WindowsPowerShell', 'v1.0', 'powershell.exe');
// (plain text, given as an argument, so what runs can be read; Windows' own C# compiler makes the helper)
const command = [
  "$ErrorActionPreference = 'Stop'", "$ProgressPreference = 'SilentlyContinue'",
  'try { [Console]::InputEncoding = [System.Text.Encoding]::UTF8', '[Console]::OutputEncoding = [System.Text.Encoding]::UTF8',
  '$request = [Console]::In.ReadToEnd() | ConvertFrom-Json',
  "Add-Type -Path $env:SORANIX_CD_SOURCE -ReferencedAssemblies 'System.dll','System.Core.dll','Microsoft.CSharp.dll'",
  'exit [SoranixAudioCd]::Run($request.operation, $request.drive, [string[]]$request.files)',
  "} catch { [Console]::WriteLine('ERROR' + [char]9 + ($_.Exception.Message -replace '[\\r\\n]', ' ')); exit 1 }",
].join('; ').replace('; } catch', ' } catch');

function imapi(request, onLine) {
  return new Promise((resolve, reject) => {
    const child = spawn(powershell, ['-NoProfile', '-NonInteractive', '-STA', '-Command', command], {
      env: { ...process.env, SORANIX_CD_SOURCE: path.join(__dirname, 'helpers', 'burn-cd.cs') },
      windowsHide: true,
    });
    const lines = createInterface({ input: child.stdout, crlfDelay: Infinity });
    let reportedError = '';
    lines.on('line', line => {
      if (line.startsWith('ERROR\t')) reportedError = line.slice(6).trim();
      else onLine(line);
    });
    let error = '';
    child.stderr.setEncoding('utf8').on('data', chunk => { if (error.length < 4000) error += chunk; });
    child.on('error', reject);
    child.on('close', code => {
      if (code === 0) resolve();
      else {
        const diagnostic = error.replace(/^\s*#< CLIXML\s*/, '').split('<Objs', 1)[0].trim();
        reject(new Error(reportedError || diagnostic || 'Windows could not access the CD writer.'));
      }
    });
    child.stdin.on('error', reject);
    child.stdin.end(JSON.stringify(request));
  });
}

module.exports = function setupAudioCd({ app, ipcMain, getWin, prepareTracks, fillTracks, origin, updateBusy }) {
  const work = path.join(app.getPath('userData'), 'audio-cd-work');
  // A previous abrupt exit can leave files locked by its helper. Unique folders keep retries separate.
  for (const entry of fs.existsSync(work) ? fs.readdirSync(work, { withFileTypes: true }) : []) {
    if (entry.isDirectory() && entry.name.startsWith('disc-')) {
      const dir = path.join(work, entry.name);
      try {
        if (Date.now() - fs.statSync(dir).mtimeMs > 86400000) fs.rmSync(dir, { recursive: true, force: true });
      } catch {}
    }
  }
  let job = null;
  let scan = null;
  let drives = [];
  let writing = false;

  const send = message => {
    const win = getWin();
    if (win && !win.isDestroyed()) win.webContents.send('cd-event', message);
  };
  const dispose = current => {
    if (job === current) job = null;
    try { fs.rmSync(current.dir, { recursive: true, force: true }); }
    catch (error) { console.warn('[audio CD] temporary files could not be removed:', error.message); }
  };
  const cancel = () => {
    if (!job || writing) return;
    const current = job;
    current.cancelled = true;
    current.abort.abort();
    for (const child of current.kids) child.kill();
    if (!current.preparing) dispose(current);
  };

  ipcMain.handle('audio-cd', async (event, action, arg) => {
    const win = getWin();
    if (!win || event.sender !== win.webContents || event.senderFrame?.parent !== null
        || !event.senderFrame.url.startsWith(origin + '/')) throw new Error('Invalid audio CD request.');

    if (action === 'scan') {
      if (writing) return drives;
      if (!scan) {
        const found = [];
        scan = imapi({ operation: 'scan' }, line => {
          const [tag, id, label, sectors, blank] = line.split('\t');
          if (tag === 'DRIVE') found.push({
            id: Buffer.from(id, 'base64').toString('utf8'),
            label: Buffer.from(label, 'base64').toString('utf8'),
            sectors: Number(sectors) || 0,
            blank: blank === '1',
          });
        }).then(() => (drives = found)).finally(() => { scan = null; });
      }
      return scan;
    }
    if (action === 'cancel') return cancel();
    if (action === 'prepare') {
      if (job) throw new Error('An audio CD is already being prepared.');
      if (!Array.isArray(arg?.items) || !arg.items.length || arg.items.length > MAX_TRACKS)
        throw new Error('Select 1 to 99 tracks for this CD.');
      fs.mkdirSync(work, { recursive: true });
      const current = {
        dir: fs.mkdtempSync(path.join(work, 'disc-')), kids: new Set(), abort: new AbortController(),
        preparing: true, cancelled: false, files: [],
      };
      job = current;
      try {
        const tracks = await prepareTracks(current, arg, send);
        if (current.cancelled) throw new Error('Preparation stopped.');
        current.preparing = false;
        return tracks;
      } finally {
        if (current.preparing) dispose(current);
      }
    }
    if (action === 'fill') {
      if (!job || job.preparing || writing) throw new Error('No CD preparation job is available.');
      if (!Array.isArray(arg) || arg.length > MAX_TRACKS) throw new Error('Invalid CD track selection.');
      const current = job;
      current.preparing = true;
      try {
        const tracks = await fillTracks(current, arg, send);
        if (current.cancelled) throw new Error('Preparation stopped.');
        return tracks;
      } finally {
        current.preparing = false;
        if (current.cancelled) dispose(current);
      }
    }
    if (action === 'burn') {
      if (updateBusy()) throw new Error('Wait for the Soranix update to finish before burning a CD.');
      if (!job || job.preparing || writing) throw new Error('No prepared CD is available to burn.');
      const drive = drives.find(entry => entry.id === arg?.drive);
      if (!drive) throw new Error('Select a CD writer.');
      const indices = Array.isArray(arg?.tracks) ? [...new Set(arg.tracks)].sort((a, b) => a - b) : [];
      if (!indices.length || indices.some(index => !Number.isInteger(index) || !job.files[index]))
        throw new Error('Select prepared tracks to burn.');
      const current = job;
      writing = true;
      try {
        if (scan) await scan;
        await imapi({ operation: 'burn', drive: drive.id, files: indices.map(index => current.files[index]) }, line => {
          const [tag, index] = line.split('\t');
          if (tag === 'TRACK') send({ type: 'track', index: Number(index), total: indices.length });
          if (tag === 'FINALIZE') send({ type: 'finalizing' });
        });
        dispose(current);
      } finally {
        writing = false;
        if (current.abandoned && job === current) dispose(current);
      }
      return true;
    }
    throw new Error('Unknown audio CD request.');
  });

  const rendererClosed = () => {
    if (writing) job.abandoned = true;
    else cancel();
  };
  const contents = getWin()?.webContents;
  contents?.on('render-process-gone', rendererClosed);
  contents?.on('did-finish-load', rendererClosed);
  app.on('before-quit', () => {
    cancel();
    if (job && !writing) dispose(job);
  });
  return () => writing;
};
