// Both mobile WebViews use the same worker, disk protocol and guest bootstrap.
// Keep the build reproducible without requiring a sibling Apple checkout.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdir, rename, rm, writeFile } from 'node:fs/promises';

const revision = 'b440b32f941b8e1d2c97cdd43774293b777a094c';
const directory = 'app/build/unkernel';
await mkdir(directory, { recursive: true });
process.chdir(directory);
const resources = {
  'kernel.js': '888fc457495a661468339291ae51647c09ce685986e5f749ad96308363e44ef4',
  'setup.sh': '5e8bb46ae4e16adde908bd70c16a392c371b2a196f3226a9d7ae30405f186145',
  'server.py': '56e4ac38e65b1cc7cb7b8891523905f98f268ffe58431de7936c7e37acd3f78f',
  'package.json': '07ecb24ab7cb0956a9a176ffe2adc5520f5940f1604c1454bc9b5bde07f7354b',
  'package-lock.json': '8655790a1b96d24ee4439ec4aaec540835e2c774a25294c98604c9989e5b035e',
  'core-image.json': 'd42d74561fc764670042155e406a79fdebcaf3cd6648c897391a871ce7c07bdd',
  'snapshot.mjs': '00ea08a37a61a579608a5557209d1f8dd0e0ad4440cd9dc82527b7e91af654bf',
  'prepare.mjs': '243209ffb85a8c9569bb11572269be1a57c62602b25aefe42bad47b07c3811a3',
};

// A clean build needs every input from one revision. Download one archive
// instead of racing eight independent requests to GitHub's raw file host.
const response = await fetch('https://codeload.github.com/ArchiveBox/ios-archivebox/tar.gz/' + revision);
if (!response.ok) throw Error('Unkernel source download failed: HTTP ' + response.status);
const archive = Buffer.from(await response.arrayBuffer());
for (const [file, digest] of Object.entries(resources)) {
  // Extract only the named file to stdout and verify it before writing it.
  const bytes = execFileSync('tar', ['-xzOf', '-', 'ios-archivebox-' + revision + '/iOSLocalServer/' + file], { input: archive });
  if (createHash('sha256').update(bytes).digest('hex') !== digest) throw Error('Invalid Unkernel resource: ' + file);
  // The saved CPUs and guest RAM have to match the WebAssembly instance
  // exactly. Generate one boot image per supported size, sharing the kernel,
  // system image and user's collection. Only isolated WebViews with enough
  // RAM can restore the larger guest using a shared snapshot buffer.
  let contents = bytes.toString();
  if (file === 'snapshot.mjs') {
    contents = `const cpus = Number(process.argv[2] || 1);\n` + contents
      .replace('memoryMiB:2560', 'memoryMiB:cpus === 4 ? 2560 : 1792')
      .replace('cpus:1', 'cpus').replace('smp:false', 'smp:cpus > 1')
      .replace('level:2', 'level:7');
  }
  if (file === 'kernel.js') {
    // Test inside the actual worker. A WebView advertising several cores
    // can still lack shared memory or the ability to launch nested workers.
    contents = `import {webCpuBlocker} from 'unkernel/web';
let cpus;
` + contents.replace('async function boot(options) {', `async function boot(options) {
    const available = webCpuBlocker() ? 1 : Math.min(navigator.hardwareConcurrency, options.maxCpus);
    cpus = [4, 2, 1].find(n => n <= available) || 1;`)
      .replace('cpus: 1', 'cpus').replace('smp: false', 'smp: cpus > 1')
      .replace("channel('collection')", "channel('collection', cpus)");
  }
  await writeFile(file, contents);
}
await rm('Unkernel/collection.bin', {force: true});
execFileSync(process.execPath, ['prepare.mjs'], { stdio: 'inherit' });
// AAPT strips .gz and inflates the asset. The worker expects the gzip stream.
for (const cpus of [1, 2, 4]) {
  if (cpus !== 1) execFileSync(process.execPath, ['snapshot.mjs', String(cpus)], { stdio: 'inherit' });
  await rename('Unkernel/collection.gz', `Unkernel/collection-${cpus}.bin`);
  // Each snapshot must start with its own empty ext4 disk.
  await rm('node_modules/archivebox.img');
}
