// Both mobile WebViews use the same worker, disk protocol and guest bootstrap.
// Keep the build reproducible without requiring a sibling Apple checkout.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdir, writeFile } from 'node:fs/promises';

const revision = '4d70d855c576964808d2fc2eb2e21ccfabb4841e';
const directory = 'app/build/unkernel';
await mkdir(directory, { recursive: true });
process.chdir(directory);
await Promise.all(Object.entries({
  'kernel.js': '5cf68fd31db4607addf971e092af9309ef6ff2494df824c5c0ff6aba192a4c76',
  'setup.sh': 'f817bbe435d5e40f301e6d43a0e0cfad13abb301682ee81c86b58fc1c76c09b7',
  'package.json': 'e9808857e064afe9375450bbba77542974a18dbf904ced7fa03368c56fc0706d',
  'package-lock.json': 'cace24a84996784bdd23c6349a9e5262851b42c3db361f35c49503b7f078ec40',
  'prepare.mjs': '871a10e287b668eb95e8ff998a2b86f1b4dacef96789d99937e78e36d3293d83',
}).map(async ([file, digest]) => {
  const response = await fetch('https://raw.githubusercontent.com/ArchiveBox/ios-archivebox/' + revision + '/iOSLocalServer/' + file);
  const bytes = Buffer.from(await response.arrayBuffer());
  if (!response.ok || createHash('sha256').update(bytes).digest('hex') !== digest) throw Error('Invalid Unkernel resource: ' + file);
  await writeFile(file, bytes);
}));
execFileSync(process.execPath, ['prepare.mjs'], { stdio: 'inherit' });
