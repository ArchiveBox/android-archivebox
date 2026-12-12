import {createKernelOn} from '@wasmdroid/js/core/instance.ts';
import {decodeSnapshotStream} from '@wasmdroid/js/core/snapshot.ts';
import {webPlatform} from '@wasmdroid/js/web/platform.ts';
import {importDataDisk} from '@wasmdroid/js/web/disk.ts';
import {BTN_LEFT, domCodeToLinux} from '@wasmdroid/js/core/input.ts';
import {TouchScreen, keyEvents} from '@wasmdroid/web/src/android-input.ts';
import {wakeAfterRestore} from '@wasmdroid/web/src/android-manifest.ts';

const hex = bytes => Array.from(new Uint8Array(bytes), n => n.toString(16).padStart(2, '0')).join('');
const checked = async (bytes, expected) => {
  if (hex(await crypto.subtle.digest('SHA-256', bytes)) !== expected) throw new Error('Android download checksum mismatch');
  return bytes;
};

export async function startAndroid(canvas, port, progress, serverReady) {
  // The snapshot names a shared OPFS data disk. Hold its upstream lock for
  // this page's lifetime so a second tab cannot overwrite a running guest.
  await new Promise((resolve, reject) => {
    navigator.locks.request('kwdisk:android', {ifAvailable: true}, async lock => {
      if (!lock) throw new Error('Android is already open in another tab');
      resolve();
      await new Promise(release => addEventListener('pagehide', release, {once: true}));
    }).catch(reject);
  });
  const config = await (await fetch('./profile.json')).json();
  const base = new URL(config.base);
  Object.assign(config, await (await fetch(new URL('runtime.json', base))).json());
  const manifest = await (await fetch(new URL('manifest.json', base))).json();
  const cache = await caches.open('archivebox-wasmdroid-v1');
  const files = [config.kernel, manifest.snapshot, manifest.data, config.distro.front];
  const total = files.reduce((n, f) => n + f.size, 0);
  let loaded = 0, transferred = 0;
  const started = performance.now();
  const report = () => progress({text: 'Downloading', loaded, total, speed: transferred * 1000 / Math.max(1, performance.now() - started)});
  async function download(file, range) {
    const url = new URL(file.file, base).href;
    const key = `${url}?sha256=${file.sha256}`;
    let response = await cache.match(key);
    if (response) { loaded += file.size; report(); return response; }
    const incoming = await fetch(url, range ? {headers: {Range: `bytes=0-${file.size - 1}`}} : {});
    if (!incoming.ok || (range && incoming.status !== 206)) throw new Error(`Android download failed: ${incoming.status}`);
    const chunks = [];
    for await (const chunk of incoming.body) { chunks.push(chunk); loaded += chunk.length; transferred += chunk.length; report(); }
    const bytes = new Uint8Array(await new Blob(chunks).arrayBuffer());
    if (bytes.length !== file.size) throw new Error('Android download was incomplete');
    await checked(bytes, file.sha256);
    response = new Response(bytes);
    await cache.put(key, response.clone());
    return response;
  }
  report();
  const downloads = files.map((file, i) => download(file, i === 3));
  const frontName = `archivebox-android-${config.distro.front.sha256}`;
  // Import each verified disk as soon as its own download finishes. Waiting
  // for the much larger RAM snapshot first needlessly serializes this I/O.
  const frontReady = downloads[3].then(async response => {
    const root = await navigator.storage.getDirectory();
    const frontFile = await root.getFileHandle(frontName, {create: true});
    if ((await frontFile.getFile()).size !== config.distro.front.size) {
      await response.body.pipeTo(await frontFile.createWritable());
    }
  });
  const [snapshot, kernel] = await Promise.all([
    downloads[1].then(response => decodeSnapshotStream(response.body.pipeThrough(new DecompressionStream('gzip')), {
      onBytes: bytes => {
        if (loaded === total) progress({text: 'Reading snapshot', loaded: bytes, total: manifest.snapshot.rawSize});
      },
    })),
    downloads[0].then(response => response.arrayBuffer()),
    downloads[2].then(response => response.arrayBuffer()).then(bytes => importDataDisk(new Uint8Array(bytes), {
      name: manifest.data.name, version: manifest.data.version, size: manifest.data.diskSize,
      uid: manifest.data.uid, gen: manifest.data.gen,
    })),
    frontReady,
  ]);
  progress({text: 'Restoring Android', completed: 2, steps: 4});
  const platform = webPlatform(new URL(config.kernel.file, base), {module: new URL(config.gl, base)});
  platform.spawnWorker = () => {
    const worker = new Worker(new URL('./android-worker.js', import.meta.url), {type: 'module', name: 'wasmdroid'});
    // Send the private route before the SDK boot message. Both are ordered
    // on this worker's channel, so no first request can escape to the relay.
    worker.postMessage({type: 'gateway-port'}, [port]);
    return {
      post: (message, transfer) => worker.postMessage(message, transfer ?? []),
      listen: handlers => {
        worker.addEventListener('message', ({data}) => { if (data.type !== 'gateway-attached') handlers.message(data); });
        worker.addEventListener('error', event => handlers.error(new Error(event.message)));
      },
      terminate: () => worker.terminate(),
    };
  };
  const vm = await createKernelOn(platform, {
    worker: true, cpus: manifest.cpus, memoryMiB: manifest.memoryMiB,
    kernel: new Uint8Array(kernel), restore: snapshot, transferRestore: true,
    vsock: true, sound: true, gpu: true,
    gl: {module: new URL(config.gl, base), snapshots: true, forwarder: false},
    display: manifest.display,
    distro: {kind: 'http', url: new URL(config.distro.file, base).href, readOnly: true,
      prefetch: false, httpCache: false, sha256: config.distro.imageSha256,
      remap: config.distro.remap, front: {opfs: frontName, bytes: config.distro.front.size}},
    disks: [{kind: 'data', template: 'bundled', name: manifest.data.name, version: manifest.data.version}],
    net: {kind: 'net', backend: {kind: 'wisp', servers: [config.relay]}},
    log: message => console.debug(message),
  });
  canvas.width = manifest.display.width;
  canvas.height = manifest.display.height;
  const perf = paint(vm, canvas);
  input(vm, canvas, perf);
  progress({text: 'Waking Android', completed: 3, steps: 4});
  const wake = await wakeAfterRestore(vm, true);
  if (wake.wake || wake.network) throw new Error(wake.wake || wake.network);
  // The prepared phone contains the app and its public demo API key, but no
  // WebView cookies. This launches against this visitor's server session.
  progress({text: 'Waiting for server', completed: 3, steps: 4});
  await serverReady;
  progress({text: 'Starting ArchiveBox', completed: 3, steps: 4});
  const opened = await vm.exec('am', ['start', '-W', '-n', 'io.archivebox.app/.MainActivity'], {user: 0});
  if (opened.exitCode !== 0) throw new Error(opened.stderr || opened.stdout);
  progress({text: 'Ready', completed: 4, steps: 4});
  return {vm, perf};
}

function paint(vm, canvas) {
  const context = canvas.getContext('2d');
  const perf = {frames: 0, tap: null, firstFrameMs: null};
  let force = true;
  function draw() {
    if (vm.gl?.gpu?.drawFrame(context, force)) {
      force = false;
      perf.frames++;
      if (perf.tap !== null && perf.firstFrameMs === null) perf.firstFrameMs = performance.now() - perf.tap;
    }
    requestAnimationFrame(draw);
  }
  requestAnimationFrame(draw);
  return perf;
}

function input(vm, canvas, perf) {
  const back = () => { vm.evdev?.key(158, true); setTimeout(() => vm.evdev?.key(158, false), 60); };
  const touch = new TouchScreen({tablet: (x, y) => vm.evdev?.moveTo(x, y), finger: down => vm.evdev?.tabletButton(BTN_LEFT, down), back});
  const point = event => {
    const box = canvas.getBoundingClientRect();
    return {x: (event.clientX - box.left) / box.width, y: (event.clientY - box.top) / box.height};
  };
  let pointer = null;
  const keys = {guestCaps: false};
  canvas.addEventListener('pointerdown', event => {
    canvas.focus();
    perf.tap = performance.now(); perf.firstFrameMs = null;
    if (event.button === 2) return back();
    if (event.button !== 0) return;
    pointer = event.pointerId;
    canvas.setPointerCapture(pointer);
    touch.input({kind: 'down', ...point(event)});
  });
  canvas.addEventListener('pointermove', event => { if (event.pointerId === pointer) touch.input({kind: 'move', ...point(event)}); });
  canvas.addEventListener('pointerup', event => { if (event.pointerId === pointer) { pointer = null; touch.input({kind: 'up', ...point(event)}); } });
  const release = () => { pointer = null; touch.input({kind: 'cancel', x: 0, y: 0}); vm.evdev?.releaseAll(); };
  canvas.addEventListener('pointercancel', release);
  canvas.addEventListener('lostpointercapture', release);
  canvas.addEventListener('contextmenu', event => event.preventDefault());
  canvas.addEventListener('wheel', event => {
    if (event.ctrlKey) return;
    event.preventDefault();
    touch.input({kind: 'wheel', ...point(event), deltaY: event.deltaY});
  }, {passive: false});
  for (const [type, down] of [['keydown', true], ['keyup', false]]) canvas.addEventListener(type, event => {
    const code = domCodeToLinux(event.code);
    if (!code || event.metaKey || event.ctrlKey) return;
    event.preventDefault();
    for (const [key, pressed] of keyEvents(code, down, event.getModifierState('CapsLock'), keys)) vm.evdev?.key(key, pressed);
  });
  addEventListener('blur', release);
  document.addEventListener('visibilitychange', () => {
    release();
    // Browser suspension is not an Android sleep request. Keep the guest's
    // state and connections, then ask for one composition on return.
    if (!document.hidden) void vm.exec('service', ['call', 'SurfaceFlinger', '1004']).catch(console.error);
  });
}
