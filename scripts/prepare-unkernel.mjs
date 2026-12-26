// Both mobile WebViews use the same worker, disk protocol and guest bootstrap.
// Keep the build reproducible without requiring a sibling Apple checkout.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdir, rename, writeFile } from 'node:fs/promises';

const revision = '61c93506c7ca7f8fa688ca11c022e426ef8f00af';
const directory = 'app/build/unkernel';
await mkdir(directory, { recursive: true });
process.chdir(directory);
const resources = {
  'kernel.js': 'eeed427b324958f13ac1f3b1a5121820173b4f67e60afef72bc4307242e7e336',
  'setup.sh': '5e8bb46ae4e16adde908bd70c16a392c371b2a196f3226a9d7ae30405f186145',
  'server.py': '757db6dd15324d8459d35b0a246734a5dfaacf17be039fe6b168430d48f6dbba',
  'package.json': '07ecb24ab7cb0956a9a176ffe2adc5520f5940f1604c1454bc9b5bde07f7354b',
  'package-lock.json': '8655790a1b96d24ee4439ec4aaec540835e2c774a25294c98604c9989e5b035e',
  'core-image.json': 'c96a4596cd02d94d3ebf2952729dde732a196239614e792961930c65f1faf1f7',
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
