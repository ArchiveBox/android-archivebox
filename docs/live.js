const server = document.getElementById('server');
const loading = document.querySelector('.loading');
const startedAt = performance.now();
const state = {android: {text: 'Preparing browser…'}, server: {status: 'Preparing server…'}};
let running;
let stopped = false;
let readyServer;
const serverReady = new Promise(resolve => { readyServer = resolve; });
const rows = Object.fromEntries(['android', 'server'].map(name => {
  const row = document.getElementById(`${name}-progress`);
  return [name, {bar: row.querySelector('progress'), status: row.querySelector('span'), detail: row.querySelector('small'), phase: '', since: startedAt}];
}));
const mb = bytes => `${(bytes / 1e6).toFixed(1)} MB`;
function render() {
  if (stopped) return;
  for (const name of ['android', 'server']) {
    const data = state[name], row = rows[name];
    const phase = data.text || data.status;
    if (phase !== row.phase) { row.phase = phase; row.since = performance.now(); }
    const {loaded = 0, total = 0, speed = 0, completed = 0, steps = 4} = data;
    const downloading = total > 0 && loaded < total;
    const rate = Date.now() - (data.measuredAt || 0) < 2000 ? speed : 0;
    row.status.textContent = `${name === 'android' ? 'Android' : 'Server'} · ${phase}`;
    // Only transferred bytes or completed operations advance a bar. CPU
    // phases show elapsed time without inventing a percent or an ETA.
    row.bar.value = data.ready ? 1 : total > 0 ? Math.min(1, loaded / total) : completed / steps;
    row.detail.textContent = (total > 0 ? `${mb(loaded)} / ${mb(total)}` : `${completed} / ${steps} steps`)
      + (downloading && (phase === 'Downloading' || rate > 0) ? ` · ${mb(rate)}/s${rate > 0 ? ` · ~${Math.ceil((total-loaded)/rate)} s remaining` : ''}` : '')
      + ` · ${Math.floor((performance.now() - row.since) / 1000)} s`;
  }
  document.getElementById('loading-elapsed').textContent = `${Math.floor((performance.now()-startedAt)/1000)} s elapsed`;
  if (state.android.ready && state.server.ready) loading.hidden = true;
}
function failed(error) {
  stopped = true;
  console.error(error);
  loading.hidden = false;
  rows.android.status.textContent = `Android · ${error.message || error}`;
  clearInterval(clock);
}
let gateway;
addEventListener('message', ({source, origin, data}) => {
  if (source !== server.contentWindow || origin !== 'https://live.archivebox.io') return;
  if (data?.type === 'archivebox-progress') {
    state.server = {...state.server, ...data};
    if (data.androidReady) { state.server.ready = true; readyServer(); }
    if (data.error) failed(data.error);
    render();
  }
  if (data?.type === 'archivebox-gateway-ready' && !gateway) {
    const channel = new MessageChannel();
    gateway = channel.port1;
    server.contentWindow.postMessage({type: 'gateway-port'}, origin, [channel.port2]);
    const moduleURL = new URL('./android.js', import.meta.url);
    moduleURL.search = new URL(import.meta.url).search;
    import(moduleURL.href).then(({startAndroid}) => startAndroid(document.getElementById('android'), gateway, data => {
      state.android = {...data, ready: data.text === 'Ready', measuredAt: Date.now()};
      render();
    }, serverReady)).then(result => { running = result; window.archiveboxAndroid = result; }).catch(failed);
  }
});
const clock = setInterval(render, 250);
render();
let sample = {frames: 0, at: performance.now()};
setInterval(() => {
  if (!running) return;
  const {perf} = running, now = performance.now();
  const fps = (perf.frames - sample.frames) * 1000 / (now - sample.at);
  sample = {frames: perf.frames, at: now};
  const latency = perf.tap === null ? '—' : perf.firstFrameMs === null ? `${Math.round(now-perf.tap)}+` : Math.round(perf.firstFrameMs);
  document.getElementById('performance').textContent = `${fps.toFixed(1)} FPS · tap → first frame ${latency} ms`;
}, 1000);

// A restored history entry cannot keep using a disk another tab may have
// imported while it was suspended. Restart it through the ownership gate.
addEventListener('pageshow', event => { if (event.persisted) location.reload(); });
const leaving = new AbortController();
const closed = new Promise(resolve => addEventListener('pagehide', () => {
  leaving.abort();
  // Destroy the server's browsing context before releasing Android ownership;
  // a history-cached iframe must not keep the server's writer lock alive.
  server.remove();
  resolve();
}, {once: true}));

// GitHub Pages cannot set isolation headers. A first visit needs its worker;
// an already isolated page must not wait for a network update check to boot.
try {
  if (!crossOriginIsolated) {
    await navigator.serviceWorker.register('./isolation.js', {scope: './', updateViaCache: 'none'});
    await navigator.serviceWorker.ready;
    // A hard reload can bypass an already activated worker. Registering it
    // again does not rerun clients.claim(), so controllerchange may never fire.
    // Once active, the worker can isolate the next ordinary navigation.
    location.reload();
  } else {
    void navigator.serviceWorker.getRegistration().then(registration => registration?.update()).catch(console.warn);
    // Claim Android before starting either VM. Otherwise another Android tab
    // becomes a server follower without a gateway, silently waiting forever.
    // Queue on the real lock so closing the owner immediately starts this tab.
    const boot = async () => {
      if (leaving.signal.aborted) return;
      state.android = {text: 'Connecting to server…'};
      state.server = {status: 'Preparing server…'};
      render();
      server.src = 'https://live.archivebox.io/runtime/?android=1';
      await closed;
    };
    const owned = await navigator.locks.request('kwdisk:android', {ifAvailable: true}, async lock => {
      if (!lock) return false;
      await boot();
      return true;
    });
    if (!owned && !leaving.signal.aborted) {
      state.android = {text: 'Waiting for the other Android tab to close…'};
      state.server = {status: 'Waiting for Android…'};
      render();
      await navigator.locks.request('kwdisk:android', {signal: leaving.signal}, boot);
    }
  }
} catch (error) { if (!leaving.signal.aborted) failed(error); }
