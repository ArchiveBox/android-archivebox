const android = document.getElementById('android');
const server = document.getElementById('server');
const loading = document.querySelector('.loading');
const progress = loading.querySelector('progress');
const text = loading.querySelector('span');
let androidReady = false;
let serverReady = false;
let androidGateway = false;
let serverGateway = false;
let connected = false;
let serverProgress;

function render(message, fraction) {
  text.textContent = message;
  if (typeof fraction === 'number') progress.value = fraction;
  else progress.removeAttribute('value');
}
function renderServer() {
  if (!serverProgress) return render('Starting ArchiveBox…');
  const {bytes, speed, loaded, total, status} = serverProgress;
  // Once transfer finishes, report the real server phase instead of a stale zero-speed download.
  if (bytes == null || (total > 0 && loaded >= total)) return render(status || 'Starting ArchiveBox…');
  const rate = speed > 0 ? speed : 0;
  const remaining = total > loaded && rate ? Math.ceil((total - loaded) / rate) : null;
  render(`Server · ${(bytes / 1e6).toFixed(1)} MB · ${(rate / 1e6).toFixed(1)} MB/s${remaining ? ` · ~${remaining}s` : ''}`,
    total > loaded ? loaded / total : undefined);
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
    if (data?.type === 'vetro-ready') { androidReady = true; if (!serverReady) renderServer(); }
    if (data?.type === 'vetro-progress' && !androidReady) render(data.text, data.fraction);
    if (data?.kind === 'error') { loading.hidden = false; render(data.text); return; }
  } else if (source === server.contentWindow && origin === 'https://live.archivebox.io') {
    if (data?.type === 'archivebox-gateway-ready') { serverGateway = true; connected = false; connect(); }
    if (data?.type === 'archivebox-progress') {
      // Phase updates and byte measurements arrive separately from the worker.
      serverProgress = {...serverProgress, ...data};
      if (data.androidReady) serverReady = true;
      if (data.error) { loading.hidden = false; render(data.error); return; }
      if (androidReady && !serverReady) renderServer();
    }
  } else return;
  if (androidReady && serverReady) loading.hidden = true;
});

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
