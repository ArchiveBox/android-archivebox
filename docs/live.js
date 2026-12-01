const android = document.getElementById('android');
const server = document.getElementById('server');
const loading = document.querySelector('.loading');
const startedAt = performance.now();
let androidReady = false;
let serverReady = false;
let androidGateway = false;
let serverGateway = false;
let connected = false;
let serverProgress = {};
let androidProgress = {text: 'Preparing browser…'};
let failed = false;
const rows = Object.fromEntries(['android', 'server'].map(name => {
  const row = document.getElementById(`${name}-progress`);
  return [name, {bar: row.querySelector('progress'), status: row.querySelector('span'), detail: row.querySelector('small'), phase: '', since: performance.now()}];
}));
const mb = bytes => `${(bytes / 1e6).toFixed(1)} MB`;
function transfer(loaded, total, rate) {
  const remaining = rate > 0 && total > loaded ? ` · ~${Math.ceil((total-loaded)/rate)} s remaining` : '';
  return `${mb(loaded)}${total > 0 ? ` / ${mb(total)}` : ''} · ${mb(rate)}/s${remaining}`;
}
function renderRow(name, phase, fraction, detail) {
  const row = rows[name];
  const stage = phase.split(' · ')[0];
  if (stage !== row.phase) { row.phase = stage; row.since = performance.now(); }
  // A bar counts measured bytes or completed operations. Wall time never
  // advances it; elapsed time stays visible when the VM is doing CPU work.
  row.bar.value = Math.max(0, Math.min(1, fraction));
  const elapsed = Math.floor((performance.now() - row.since) / 1000);
  row.status.textContent = `${name === 'android' ? 'Android' : 'Server'} · ${phase}`;
  row.detail.textContent = `${detail ? `${detail} · ` : ''}${elapsed} s`;
}
function render() {
  if (failed) return;
  const vm = android.contentWindow;
  const prebuilt = vm?.vetroAndroid?.state().prebuilt;
  if (androidReady) {
    renderRow('android', 'Ready', 1, '');
  } else if (prebuilt?.state === 'downloading' && prebuilt.total > 0 && Number.isFinite(prebuilt.loaded) && Number.isFinite(prebuilt.ms)) {
    const rate = (prebuilt.loaded - (prebuilt.resumedFrom || 0)) / Math.max(prebuilt.ms, 1) * 1000;
    renderRow('android', `Downloading · ${Math.floor(prebuilt.loaded / prebuilt.total * 100)}%`, prebuilt.loaded / prebuilt.total,
      transfer(prebuilt.loaded, prebuilt.total, rate));
  } else if (prebuilt?.state === 'restoring' && prebuilt.total > 0) {
    renderRow('android', `Reading snapshot · ${Math.floor(prebuilt.loaded / prebuilt.total * 100)}%`, prebuilt.loaded / prebuilt.total,
      `${mb(prebuilt.loaded)} / ${mb(prebuilt.total)}`);
  } else {
    const restoring = prebuilt?.state === 'done';
    renderRow('android', restoring ? 'Restoring snapshot…' : androidProgress.text,
      restoring ? 2/3 : 0, restoring ? '2 / 3 steps' : '0 / 3 steps');
  }
  const {bytes = 0, loaded = 0, total = 0, speed = 0, measuredAt = 0, completed = 0, steps = 5} = serverProgress;
  // Stop reporting the last nonzero transfer rate when no new sample arrives.
  const rate = Date.now() - measuredAt < 2000 ? Math.max(0, speed) : 0;
  if (serverReady) renderRow('server', 'Ready', 1, mb(bytes));
  else if (total > 0 && loaded < total) {
    renderRow('server', `Downloading · ${Math.floor(loaded / total * 100)}%`, loaded / total, transfer(loaded, total, rate));
  } else {
    renderRow('server', serverProgress.status || 'Preparing server…', completed / steps,
      `${completed} / ${steps} steps · ${mb(bytes)} downloaded`);
  }
  document.getElementById('loading-elapsed').textContent = `${Math.floor((performance.now() - startedAt) / 1000)} s elapsed`;
}
function error(name, message) {
  failed = true;
  loading.hidden = false;
  rows[name].status.textContent = message;
  clearInterval(clock);
}
function connect() {
  if (connected || !androidGateway || !serverGateway) return;
  connected = true;
  // Transfer the two ends directly to the VM workers. No guest request or
  // credential crosses the hosted relay when talking to this local server.
  const channel = new MessageChannel();
  android.contentWindow.postMessage({type:'gateway-port'}, location.origin, [channel.port1]);
  server.contentWindow.postMessage({type:'gateway-port'}, 'https://live.archivebox.io', [channel.port2]);
}
addEventListener('message', ({source, origin, data}) => {
  if (source === android.contentWindow && origin === location.origin) {
    if (data?.type === 'vetro-gateway-ready') { androidGateway = true; connected = false; connect(); }
    if (data?.type === 'vetro-ready') androidReady = true;
    if (data?.type === 'vetro-progress') androidProgress = data;
    if (data?.kind === 'error') return error('android', data.text);
  } else if (source === server.contentWindow && origin === 'https://live.archivebox.io') {
    if (data?.type === 'archivebox-gateway-ready') { serverGateway = true; connected = false; connect(); }
    if (data?.type === 'archivebox-progress') {
      serverProgress = {...serverProgress, ...data};
      if (data.androidReady) serverReady = true;
      if (data.error) return error('server', data.error);
    }
  } else return;
  render();
  if (!failed && androidReady && serverReady) { loading.hidden = true; clearInterval(clock); }
});
const clock = setInterval(render, 250);
render();

// Read counters the emulator already collects; no profiler, extra frames or
// guest requests. A ripple or unrelated redraw can be the first frame, so
// name that milestone explicitly rather than implying navigation completed.
let frameSample = {frames: 0, at: performance.now()};
setInterval(() => {
  if (!androidReady) return;
  const vm = android.contentWindow;
  const perf = vm.vetroState?.perf;
  if (!perf) return;
  const now = performance.now();
  const fps = Math.max(0, (perf.frames - frameSample.frames) * 1000 / (now - frameSample.at));
  frameSample = {frames: perf.frames, at: now};
  const tap = perf.taps.at(-1);
  const latency = tap ? `${Math.round(tap.frameMs ?? (vm.performance.now() - tap.t))}${tap.frameMs == null ? '+' : ''} ms` : '—';
  document.getElementById('performance').textContent = `${fps.toFixed(1)} FPS · tap → first frame ${latency}`;
}, 1000);

// Unkernel's worker needs shared memory. GitHub Pages cannot set these
// response headers, so the same service-worker approach as archivebox.io/live
// adds them before either VM starts. The first-paint bar remains visible.
const registration = await navigator.serviceWorker.register('./isolation.js', {scope:'./', updateViaCache:'none'});
await registration.update();
if (registration.installing) {
  const installing = registration.installing;
  await new Promise(resolve => installing.addEventListener('statechange', () => {
    if (installing.state === 'activated' || installing.state === 'redundant') resolve();
  }));
}
await navigator.serviceWorker.ready;
if (!crossOriginIsolated) {
  if (!navigator.serviceWorker.controller) {
    await new Promise(resolve => navigator.serviceWorker.addEventListener('controllerchange', resolve, {once:true}));
  }
  location.reload();
} else {
  server.src = 'https://live.archivebox.io/runtime/?android=1';
  android.src = android.dataset.src;
}
