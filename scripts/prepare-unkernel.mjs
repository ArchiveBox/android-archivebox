// Both mobile WebViews use the same worker, disk protocol and guest bootstrap.
// Keep the build reproducible without requiring a sibling Apple checkout.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdir, rename, writeFile } from 'node:fs/promises';

const revision = '01ce8697216e4457eb62a3479a5c2b624cf01edd';
const directory = 'app/build/unkernel';
await mkdir(directory, { recursive: true });
process.chdir(directory);
await Promise.all(Object.entries({
  'kernel.js': 'eeed427b324958f13ac1f3b1a5121820173b4f67e60afef72bc4307242e7e336',
  'setup.sh': '5e8bb46ae4e16adde908bd70c16a392c371b2a196f3226a9d7ae30405f186145',
  'server.py': '0428602c0705c7468507142a5a548247f225ed31e9f738e2ab433d9a041e1918',
  'package.json': '07ecb24ab7cb0956a9a176ffe2adc5520f5940f1604c1454bc9b5bde07f7354b',
  'package-lock.json': '8655790a1b96d24ee4439ec4aaec540835e2c774a25294c98604c9989e5b035e',
  'core-image.json': '9e661b631c5a9a64adf7ab079d0de243c7dcd2258cf9776e636b3e4e3251a71b',
  'snapshot.mjs': '00ea08a37a61a579608a5557209d1f8dd0e0ad4440cd9dc82527b7e91af654bf',
  'prepare.mjs': '78ac95e29f9d470d4a4b6708e7270e0346d2dabe553f93a5bb6efa9a821bea55',
}).map(async ([file, digest]) => {
  const response = await fetch('https://raw.githubusercontent.com/ArchiveBox/ios-archivebox/' + revision + '/iOSLocalServer/' + file);
  const bytes = Buffer.from(await response.arrayBuffer());
  if (!response.ok || createHash('sha256').update(bytes).digest('hex') !== digest) throw Error('Invalid Unkernel resource: ' + file);
  // Android WebView cannot allocate the 2.5 GiB restore buffer used by WebKit.
  // Set the guest memory when saving the VM, before its disk and RAM are paired.
  await writeFile(file, file === 'snapshot.mjs' ? bytes.toString().replace('memoryMiB:2560', 'memoryMiB:1792') : bytes);
}));
execFileSync(process.execPath, ['prepare.mjs'], { stdio: 'inherit' });
// AAPT strips .gz and inflates the asset. The worker expects the gzip stream.
await rename('Unkernel/collection.gz', 'Unkernel/collection.bin');
