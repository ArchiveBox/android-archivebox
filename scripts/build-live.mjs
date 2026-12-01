import fs from 'node:fs/promises';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';

const runtime = 'https://github.com/ArchiveBox/Vetro/releases/download/v0.11.1-archivebox/vetro-v0.11.1.tar.gz';
const runtimeSHA256 = '286210c1c66a44194c4ae39f3b40e647b9c92a5c25f897e7b3561d501cf9d684';
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
async function get(url) {
  // Hosted runners share anonymous API quotas. Restrict the workflow token
  // to GitHub's API origin; release downloads and mirrors need no credential.
  const token = process.env.GH_TOKEN || process.env.GITHUB_TOKEN;
  const headers = token && new URL(url).origin === 'https://api.github.com'
    ? {Authorization: `Bearer ${token}`} : {};
  const response = await fetch(url, {headers});
  if (!response.ok) throw new Error(`${url}: HTTP ${response.status}`);
  return response;
}

export async function buildLive(root, output) {
  const live = path.join(output, 'live');
  const cache = path.join(root, '.cache/live');
  await fs.mkdir(cache, { recursive: true });
  await fs.mkdir(path.join(live, 'vetro/v0.11.1-archivebox'), { recursive: true });
  const archive = path.join(cache, 'vetro.tar.gz');
  let bytes = await fs.readFile(archive).catch(() => null);
  if (!bytes || sha256(bytes) !== runtimeSHA256) {
    bytes = Buffer.from(await (await get(runtime)).arrayBuffer());
    if (sha256(bytes) !== runtimeSHA256) throw new Error('Vetro release checksum mismatch');
    await fs.writeFile(archive, bytes);
  }
  execFileSync('tar', ['-xzf', archive, '-C', path.join(live, 'vetro/v0.11.1-archivebox')]);

  // Resolve the packaged browser relay imports before deploying. Source-tree
  // paths differ from this layout and otherwise leave the VM unable to start.
  await import(pathToFileURL(path.join(live, 'vetro/v0.11.1-archivebox/node/local-relay.mjs')));

  // An already-loaded server worker can still import the prior relay URL.
  // Its unchanged modules must remain available across the frontend deploy.
  await fs.cp(path.join(live, 'vetro/v0.11.1-archivebox/relay'), path.join(live, 'vetro/v0.5.0-archivebox/relay'), {recursive:true});

  // Copy the signed release onto our origin: GitHub's download redirect is
  // not a browser CORS endpoint. The catalog verifies these bytes again
  // before its existing ADB installer touches the guest.
  // Keep the catalog paired with the prepared snapshot so startup never
  // waits for an install when a newer Android release is published.
  const release = await (await get('https://api.github.com/repos/ArchiveBox/android-archivebox/releases/tags/v1.13.56')).json();
  const asset = release.assets.find(asset => asset.name === 'ArchiveBox-Android.apk');
  if (!asset?.digest?.startsWith('sha256:')) throw new Error('Release APK has no SHA-256 digest');
  const apk = Buffer.from(await (await get(asset.browser_download_url)).arrayBuffer());
  const digest = sha256(apk);
  if (`sha256:${digest}` !== asset.digest || apk.length !== asset.size) throw new Error('Release APK checksum mismatch');
  const { apkInfo } = await import(pathToFileURL(path.join(live, 'vetro/v0.11.1-archivebox/node/apk.mjs')));
  const info = await apkInfo(apk);
  if (info.package !== 'io.archivebox.app') throw new Error(`Unexpected APK package: ${info.package}`);
  await fs.writeFile(path.join(live, asset.name), apk);
  await fs.writeFile(path.join(live, 'catalog.json'), JSON.stringify({
    format: 1,
    updated: release.published_at,
    apps: [{
      id: 'archivebox', name: 'ArchiveBox', package: info.package,
      version: info.versionName, versionCode: info.versionCode,
      apk: asset.name, size: apk.length, sha256: digest, license: 'MIT',
      source: `https://github.com/ArchiveBox/android-archivebox/tree/${release.tag_name}`,
      icon: '../assets/icon.png', origin: asset.browser_download_url,
      description: 'Save, search, and browse your ArchiveBox server.',
    }],
  }, null, 2) + '\n');
}
