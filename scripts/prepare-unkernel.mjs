// Both mobile WebViews use the same worker, disk protocol and guest bootstrap.
// Keep the build reproducible without requiring a sibling Apple checkout.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdir, rename, writeFile } from 'node:fs/promises';

const revision = '4eb47f2967ee0554a16a699af604357facb47841';
const directory = 'app/build/unkernel';
await mkdir(directory, { recursive: true });
process.chdir(directory);
const resources = {
  'kernel.js': '888fc457495a661468339291ae51647c09ce685986e5f749ad96308363e44ef4',
  'setup.sh': '5e8bb46ae4e16adde908bd70c16a392c371b2a196f3226a9d7ae30405f186145',
  'server.py': '1dd97285c2ae2394bfa2d14f85ff29d43f80834fe2436e1e2e0766508d6526dc',
  'package.json': '07ecb24ab7cb0956a9a176ffe2adc5520f5940f1604c1454bc9b5bde07f7354b',
  'package-lock.json': '8655790a1b96d24ee4439ec4aaec540835e2c774a25294c98604c9989e5b035e',
  'core-image.json': 'c09944284b964aa43b11099c74b80d34e86ca639e3ab91224e2870bca3c2540f',
  'snapshot.mjs': '00ea08a37a61a579608a5557209d1f8dd0e0ad4440cd9dc82527b7e91af654bf',
  'prepare.mjs': '78ac95e29f9d470d4a4b6708e7270e0346d2dabe553f93a5bb6efa9a821bea55',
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
  // Android WebView cannot allocate the 2.5 GiB restore buffer used by WebKit.
  // Set the guest memory when saving the VM, before its disk and RAM are paired.
  await writeFile(file, file === 'snapshot.mjs' ? bytes.toString().replace('memoryMiB:2560', 'memoryMiB:1792') : bytes);
}
execFileSync(process.execPath, ['prepare.mjs'], { stdio: 'inherit' });
// AAPT strips .gz and inflates the asset. The worker expects the gzip stream.
await rename('Unkernel/collection.gz', 'Unkernel/collection.bin');
