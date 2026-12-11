import { BrowserWindow, ipcMain, app } from 'electron';
import path from 'path';
import type { PhoneManager, ScreenSession } from './phone';

type InputEvent =
  | { type: 'tap'; x: number; y: number }
  | { type: 'swipe'; x1: number; y1: number; x2: number; y2: number; durationMs: number }
  | { type: 'key'; key: string }
  | { type: 'text'; text: string };

const BRIDGE_INPUT = 'aem:bridge:input';
const BRIDGE_CLOSE = 'aem:bridge:close';
const BRIDGE_INFO = 'aem:bridge:info';

function sleep(ms: number) { return new Promise<void>(r => setTimeout(r, ms)); }

function bridgeHtml(serial: string, model: string): string {
  const safeSerial = serial.replace(/[<>&"]/g, '');
  const safeModel = model.replace(/[<>&"]/g, '');
  return `<!doctype html>
<html>
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data: blob:; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'none';"/>
<title>AEM Screen Bridge</title>
<style>
  :root{color-scheme:dark;--bg:#0b0c10;--panel:#14161d;--line:#2a2f3a;--text:#f3f4f6;--muted:#9aa3b2;--accent:#f04444;}
  *{box-sizing:border-box} html,body{height:100%;margin:0;background:var(--bg);color:var(--text);font:13px/1.4 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;}
  body{display:grid;grid-template-rows:auto 1fr auto;min-height:100%;}
  header,footer{padding:10px 14px;background:var(--panel);border-bottom:1px solid var(--line);display:flex;gap:10px;align-items:center;flex-wrap:wrap;}
  footer{border-top:1px solid var(--line);border-bottom:0;justify-content:space-between;color:var(--muted);font-size:12px;}
  .brand{font-weight:700;letter-spacing:.04em}.muted{color:var(--muted)}
  .pill{padding:4px 8px;border:1px solid var(--line);border-radius:999px;color:var(--muted);font-size:12px}
  .actions{display:flex;gap:8px;flex-wrap:wrap;margin-left:auto}
  button{background:#1b1f29;color:var(--text);border:1px solid var(--line);border-radius:8px;padding:8px 12px;cursor:pointer;font:inherit}
  button:hover{border-color:#4a5263} button:active{transform:translateY(1px)}
  button.primary{background:#2a1719;border-color:#6a2a2f}
  main{min-height:0;display:grid;place-items:center;padding:14px;overflow:auto;}
  .phone-shell{position:relative;max-width:100%;max-height:100%;display:grid;place-items:center;}
  #screen{display:block;max-width:min(100%, 56vw);max-height:calc(100vh - 170px);width:auto;height:auto;border-radius:18px;border:1px solid #333;background:#050607;box-shadow:0 10px 40px rgba(0,0,0,.45);object-fit:contain;touch-action:none;cursor:pointer;image-rendering:auto;}
  #empty{padding:40px 24px;border:1px dashed #3a3f4a;border-radius:18px;color:var(--muted);max-width:420px;text-align:center}
  .bar{display:flex;gap:8px;align-items:center;flex-wrap:wrap}
  input[type=text]{background:#101218;color:var(--text);border:1px solid var(--line);border-radius:8px;padding:8px 10px;min-width:220px;font:inherit}
  #status{white-space:pre-wrap}
</style>
</head>
<body>
  <header>
    <div>
      <div class="brand">AEM Screen Bridge</div>
      <div class="muted">${safeModel} · <span id="serial">${safeSerial}</span></div>
    </div>
    <span class="pill" id="fps">waiting for frame…</span>
    <span class="pill">ADB-owned bridge · no external mirroring tool</span>
    <div class="actions">
      <button id="backBtn" title="Back">Back</button>
      <button id="homeBtn" title="Home">Home</button>
      <button id="recentsBtn" title="Recents">Recents</button>
    </div>
  </header>
  <main>
    <div class="phone-shell">
      <div id="empty">Waiting for the first frame from the phone…<br/><br/>The phone must stay unlocked and authorized for USB debugging. Protected/DRM content may appear black.</div>
      <img id="screen" alt="Phone screen" style="display:none" draggable="false"/>
    </div>
  </main>
  <footer>
    <div class="bar">
      <input id="textInput" type="text" maxlength="200" placeholder="Type text (basic ASCII)"/>
      <button id="sendText">Send text</button>
      <button id="enterBtn">Enter</button>
      <span id="status" class="muted">Starting…</span>
    </div>
    <div class="muted">Click/tap = tap · drag = swipe · keyboard = key events</div>
  </footer>
<script>
(() => {
  const screen = document.getElementById('screen');
  const empty = document.getElementById('empty');
  const status = document.getElementById('status');
  const fps = document.getElementById('fps');
  const textInput = document.getElementById('textInput');
  let frames = 0, lastFpsAt = Date.now(), lastFrameAt = 0;
  let down = null;

  function setStatus(msg, isError) {
    status.textContent = msg || '';
    status.style.color = isError ? '#f88' : '';
  }
  function pos(ev) {
    const r = screen.getBoundingClientRect();
    const nw = screen.naturalWidth || r.width;
    const nh = screen.naturalHeight || r.height;
    const x = Math.max(0, Math.min(nw - 1, (ev.clientX - r.left) * (nw / r.width)));
    const y = Math.max(0, Math.min(nh - 1, (ev.clientY - r.top) * (nh / r.height)));
    return { x: Math.round(x), y: Math.round(y) };
  }

  window.aemBridge.onFrame((frame) => {
    screen.src = frame.dataUrl;
    if (screen.style.display === 'none') { screen.style.display = 'block'; empty.style.display = 'none'; }
    frames++;
    const now = Date.now();
    lastFrameAt = now;
    if (now - lastFpsAt >= 1000) {
      fps.textContent = frames + ' fps · ' + screen.naturalWidth + '×' + screen.naturalHeight;
      frames = 0; lastFpsAt = now;
    }
    if (!down) setStatus('Live');
  });
  window.aemBridge.onState((s) => setStatus(s.message || s.error || '', !!s.error));

  screen.addEventListener('pointerdown', (ev) => {
    if (ev.button !== 0) return;
    ev.preventDefault();
    screen.setPointerCapture(ev.pointerId);
    down = { id: ev.pointerId, start: pos(ev), last: pos(ev), at: Date.now() };
  });
  screen.addEventListener('pointermove', (ev) => {
    if (!down || ev.pointerId !== down.id) return;
    down.last = pos(ev);
  });
  screen.addEventListener('pointerup', async (ev) => {
    if (!down || ev.pointerId !== down.id) return;
    const p = pos(ev);
    const start = down.start;
    const duration = Math.max(50, Math.min(2000, Date.now() - down.at));
    down = null;
    const dx = p.x - start.x;
    const dy = p.y - start.y;
    const dist = Math.sqrt(dx*dx + dy*dy);
    try {
      if (dist < 12) {
        await window.aemBridge.input({ type: 'tap', x: start.x, y: start.y });
      } else {
        await window.aemBridge.input({ type: 'swipe', x1: start.x, y1: start.y, x2: p.x, y2: p.y, durationMs: duration });
      }
    } catch (e) { setStatus(String(e && e.message || e), true); }
  });
  screen.addEventListener('pointercancel', () => { down = null; });

  screen.addEventListener('wheel', async (ev) => {
    ev.preventDefault();
    const p = pos(ev);
    const dy = Math.round(Math.max(-400, Math.min(400, ev.deltaY)));
    if (!dy) return;
    const y2 = Math.max(0, p.y - dy);
    try { await window.aemBridge.input({ type: 'swipe', x1: p.x, y1: p.y, x2: p.x, y2, durationMs: 120 }); }
    catch (e) { setStatus(String(e && e.message || e), true); }
  }, { passive: false });

  async function sendKey(key) {
    try { await window.aemBridge.input({ type: 'key', key }); }
    catch (e) { setStatus(String(e && e.message || e), true); }
  }
  document.getElementById('backBtn').addEventListener('click', () => sendKey('KEYCODE_BACK'));
  document.getElementById('homeBtn').addEventListener('click', () => sendKey('KEYCODE_HOME'));
  document.getElementById('recentsBtn').addEventListener('click', () => sendKey('KEYCODE_APP_SWITCH'));
  document.getElementById('enterBtn').addEventListener('click', () => sendKey('KEYCODE_ENTER'));

  document.getElementById('sendText').addEventListener('click', async () => {
    const text = textInput.value;
    if (!text) return;
    try { await window.aemBridge.input({ type: 'text', text }); textInput.value = ''; setStatus('Text sent'); }
    catch (e) { setStatus(String(e && e.message || e), true); }
  });
  textInput.addEventListener('keydown', async (ev) => {
    if (ev.key === 'Enter') { ev.preventDefault(); document.getElementById('sendText').click(); }
  });

  window.addEventListener('keydown', async (ev) => {
    if (document.activeElement === textInput) return;
    const map = {
      Escape:'KEYCODE_ESCAPE', Backspace:'KEYCODE_DEL', Delete:'KEYCODE_FORWARD_DEL',
      ArrowUp:'KEYCODE_DPAD_UP', ArrowDown:'KEYCODE_DPAD_DOWN', ArrowLeft:'KEYCODE_DPAD_LEFT', ArrowRight:'KEYCODE_DPAD_RIGHT',
      Enter:'KEYCODE_ENTER', Tab:'KEYCODE_TAB', Home:'KEYCODE_MOVE_HOME', End:'KEYCODE_MOVE_END', PageUp:'KEYCODE_PAGE_UP', PageDown:'KEYCODE_PAGE_DOWN'
    };
    const key = map[ev.key];
    if (key) { ev.preventDefault(); await sendKey(key); return; }
    // For simple printable chars, send as text for convenience (safe subset handled by main).
    if (ev.key.length === 1 && !ev.ctrlKey && !ev.metaKey && !ev.altKey) {
      ev.preventDefault();
      try { await window.aemBridge.input({ type: 'text', text: ev.key }); }
      catch { /* ignore unsupported chars */ }
    }
  });

  window.aemBridge.info().then((info) => {
    if (info && info.model) document.querySelector('.muted').textContent = info.model + ' · ' + info.serial;
  }).catch(() => {});
})();
</script>
</body>
</html>`;
}

export async function openPhoneBridge(serial: string, adb: string, manager: PhoneManager): Promise<ScreenSession> {
  // Gather a friendly model name for the window title.
  let model = serial;
  try {
    const devices = await manager.devices();
    model = devices.find(d => d.serial === serial)?.model || serial;
  } catch { /* keep serial */ }

  // Validate we can read the screen size up front (also confirms the device is responsive).
  try { await manager.screenSize(serial); }
  catch (e: any) {
    // Non-fatal: the capture loop will still try; some devices report size oddly.
    console.warn('[AEM phone bridge] screen size probe failed:', e?.message || e);
  }

  const win = new BrowserWindow({
    width: 540,
    height: 960,
    minWidth: 360,
    minHeight: 640,
    backgroundColor: '#0b0c10',
    title: `AEM Store — Phone bridge (${model})`,
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, 'phone-bridge-preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      webSecurity: true,
      allowRunningInsecureContent: false,
    },
  });

  win.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
  let initialNavigation = true;
  win.webContents.on('will-navigate', (event) => {
    if (initialNavigation) { initialNavigation = false; return; }
    event.preventDefault();
  });
  win.webContents.on('will-attach-webview', (event) => event.preventDefault());
  win.webContents.session.setPermissionRequestHandler((_contents, _permission, callback) => callback(false));

  let stopped = false;
  let error: string | null = null;
  let stopping = false;
  let resolveStopped!: () => void;
  const stoppedPromise = new Promise<void>(resolve => { resolveStopped = resolve; });

  const cleanupHandlers = () => {
    try { ipcMain.removeHandler(BRIDGE_INPUT); } catch {}
    try { ipcMain.removeHandler(BRIDGE_CLOSE); } catch {}
    try { ipcMain.removeHandler(BRIDGE_INFO); } catch {}
  };

  const stop = () => {
    if (stopping) return;
    stopping = true;
    stopped = true;
    cleanupHandlers();
    try { if (!win.isDestroyed()) win.close(); } catch {}
  };

  // IPC handlers for this bridge window only.
  cleanupHandlers();
  ipcMain.handle(BRIDGE_INFO, (event) => {
    if (win.isDestroyed() || event.sender !== win.webContents) throw new Error('Untrusted bridge sender');
    return { serial, model, adb };
  });
  ipcMain.handle(BRIDGE_CLOSE, (event) => {
    if (win.isDestroyed() || event.sender !== win.webContents) throw new Error('Untrusted bridge sender');
    stop();
    return true;
  });
  ipcMain.handle(BRIDGE_INPUT, async (event, payload: InputEvent) => {
    if (win.isDestroyed() || event.sender !== win.webContents) throw new Error('Untrusted bridge sender');
    if (stopped) throw new Error('Bridge session is stopped');
    if (!payload || typeof payload !== 'object') throw new Error('Invalid input event');
    switch (payload.type) {
      case 'tap':
        await manager.inputTap(serial, Number(payload.x), Number(payload.y));
        return true;
      case 'swipe':
        await manager.inputSwipe(serial, Number(payload.x1), Number(payload.y1), Number(payload.x2), Number(payload.y2), Number(payload.durationMs));
        return true;
      case 'key':
        await manager.inputKey(serial, String(payload.key));
        return true;
      case 'text':
        await manager.inputText(serial, String(payload.text));
        return true;
      default:
        throw new Error('Unsupported input event type');
    }
  });

  win.on('closed', () => {
    stopped = true;
    cleanupHandlers();
    resolveStopped();
  });

  win.webContents.on('render-process-gone', (_e, details) => {
    error = `Bridge window crashed: ${details.reason}`;
    stop();
  });

  // Load the AEM-owned bridge UI (no remote content).
  const html = bridgeHtml(serial, model);
  await win.loadURL('data:text/html;charset=utf-8,' + encodeURIComponent(html));

  // Frame capture loop: ADB screencap polling. No external mirroring binary.
  const loop = async () => {
    let failures = 0;
    while (!stopped) {
      if (win.isDestroyed()) break;
      try {
        const buf = await manager.screencap(serial);
        if (stopped || win.isDestroyed()) break;
        failures = 0;
        const dataUrl = 'data:image/png;base64,' + buf.toString('base64');
        try { win.webContents.send('bridge:frame', { dataUrl, ts: Date.now() }); } catch { break; }
      } catch (e: any) {
        if (stopped || win.isDestroyed()) break;
        failures++;
        error = e?.message || String(e);
        try { win.webContents.send('bridge:state', { message: `Frame capture failed; retrying… (${failures})`, error: error ?? undefined }); } catch {}
        if (/device( |'|\")?(not found|offline)|unauthorized|no devices/i.test(error ?? '') || failures >= 30) {
          try { win.webContents.send('bridge:state', { message: 'Phone bridge stopped: device unavailable or capture failed repeatedly.', error: error ?? undefined }); } catch {}
          await sleep(800);
          stop();
          break;
        }
        await sleep(Math.min(2000, 250 * failures));
        continue;
      }
      // Yield to the event loop; next capture starts immediately after the previous completes.
      await sleep(16);
    }
  };
  void loop().catch((e) => { error = e?.message || String(e); stop(); });

  return {
    stop,
    stopped: stoppedPromise,
    getError: () => error,
  };
}
