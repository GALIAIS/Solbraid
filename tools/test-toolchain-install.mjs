import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import {createHash} from 'node:crypto';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {downloadText, downloadEnvironment, aptDownloadArgs, readDownloadNetwork, saveDownloadNetwork} from '../runtime/download-network.mjs';
import {fetchAvailableVersions, parseAndroidRepository} from '../runtime/toolchain-versions.mjs';
import {installToolchain, useToolchainVersion, uninstallToolchain, listToolchains, cancelActiveOperations} from '../runtime/toolchain-hub.mjs';
import {runCompile} from '../runtime/project-deps-hub.mjs';

const exec = promisify(execFile);
const home = await fs.mkdtemp(path.join(os.tmpdir(), 'solbraid-installer-test-'));
const env = {HOME: home, PATH: '/usr/bin:/bin:' + path.dirname(process.execPath), LANG: 'C.UTF-8'};
const requests = [];
let archive;
let slowRequested;
let holdDownload = false;
const server = http.createServer((req, res) => {
  requests.push(req.url);
  const url = new URL(req.url, 'http://fixture');
  if (url.pathname === '/slow.tar.gz') {
    res.writeHead(200, {'content-length': archive.length});
    res.write(archive.subarray(0, 1));
    slowRequested?.();
    if (!holdDownload) res.end(archive.subarray(1));
  } else if (url.pathname.endsWith('.tar.gz')) {
    res.end(archive);
  } else if (url.pathname === '/checksum') {
    res.end(createHash('sha256').update(archive).digest('hex') + '  tool.tar.gz\n');
  } else if (url.pathname === '/pnpm') {
    res.setHeader('content-type', 'application/json');
    res.end(JSON.stringify({'dist-tags': {latest: '10.2.0'}, versions: {'9.9.0': {}, '10.1.0': {}, '10.2.0': {}, '10.10.0': {}}}));
  } else res.end('network-ok');
});
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
const local = `http://127.0.0.1:${server.address().port}`;
const cache = path.join(home, '.galiais/toolchains/version-cache');
async function fixtureVersion(version, extra = {}) {
  await fetchAvailableVersions({home, id: 'rust', refresh: true, env});
  const meta = JSON.parse(await fs.readFile(path.join(cache, 'rust.json'), 'utf8'));
  await fs.writeFile(path.join(cache, 'go.json'), JSON.stringify({...meta, versions: [{
    version, channel: 'stable', filename: 'tool.tar.gz', url: 'http://upstream.invalid/tool.tar.gz',
    checksumUrl: 'http://upstream.invalid/checksum', ...extra,
  }]}));
}
const current = () => fs.readlink(path.join(home, '.galiais/toolchains/go/current'));
try {
  await saveDownloadNetwork({proxyMode: 'manual', proxyUrl: local, preferIpv4: true}, home);
  assert.equal((await readDownloadNetwork(home)).proxyUrl, local);
  const config = await readDownloadNetwork(home);
  assert.equal(await downloadText('http://upstream.invalid/index', {config, env}), 'network-ok');
  assert.ok(requests.includes('http://upstream.invalid/index'), 'Metadata must use the configured proxy');
  const cleared = downloadEnvironment({proxyMode: 'none', proxyUrl: 'http://stale.invalid'}, {HTTP_PROXY: local, https_proxy: local});
  assert.equal(cleared.HTTP_PROXY, undefined);
  assert.equal(cleared.https_proxy, undefined);
  assert.equal(downloadEnvironment({proxyMode: 'system'}, {HTTP_PROXY: ''}).HTTP_PROXY, undefined, 'An empty inherited proxy must be unset for Java SDK tools');
  assert.deepEqual(aptDownloadArgs({proxyMode: 'none', preferIpv4: true}), ['-o', 'Acquire::ForceIPv4=true', '-o', 'Acquire::http::Proxy=DIRECT', '-o', 'Acquire::https::Proxy=DIRECT']);
  assert.ok(aptDownloadArgs({proxyMode: 'manual', proxyUrl: 'socks5://localhost:1080'}).includes('Acquire::https::Proxy=socks5h://localhost:1080'));
  await fs.writeFile(path.join(home, '.curlrc'), 'proxy = http://127.0.0.1:1\n');
  assert.equal(await downloadText(local + '/direct', {config: {proxyMode: 'none'}, env}), 'network-ok', 'Private curlrc must not override app settings');

  await saveDownloadNetwork({...config, npmRegistry: local}, home);
  const catalog = await fetchAvailableVersions({home, id: 'pnpm', env});
  assert.equal(catalog.versions[0].version, '10.2.0', 'Prefer the registry dist-tag, not insertion order');
  const previousRequests = requests.length;
  assert.equal((await fetchAvailableVersions({home, id: 'pnpm', env})).cached, true);
  assert.equal(requests.length, previousRequests);
  await saveDownloadNetwork({...config, npmRegistry: local, preferIpv4: false}, home);
  assert.equal((await fetchAvailableVersions({home, id: 'pnpm', env})).cached, false, 'Changing network settings invalidates cached URLs');

  const source = path.join(home, 'archive/go/bin');
  await fs.mkdir(source, {recursive: true});
  await fs.writeFile(path.join(source, 'go'), '#!/bin/sh\nprintf "go version go1.2.3 linux/arm64\\n"\n', {mode: 0o755});
  const tgz = path.join(home, 'fixture.tar.gz');
  await exec('tar', ['-czf', tgz, '-C', path.join(home, 'archive'), 'go']);
  archive = await fs.readFile(tgz);
  await fixtureVersion('1.2.3');
  const result = await installToolchain({home, id: 'go', version: '1.2.3', baseEnv: env});
  assert.equal(result.ok, true);
  assert.equal(result.status.toolchains.find(t => t.id === 'go').installed, true);
  assert.equal(await current(), 'versions/1.2.3');
  assert.ok(requests.includes('http://upstream.invalid/tool.tar.gz'));
  assert.ok(requests.includes('http://upstream.invalid/checksum'), 'Archive and checksum must share the metadata proxy');

  await fixtureVersion('1.2.3', {sha256: '0'.repeat(64)});
  await assert.rejects(installToolchain({home, id: 'go', version: '1.2.3', baseEnv: env}), /校验失败/);
  assert.equal(await current(), 'versions/1.2.3', 'Corrupt reinstall must preserve the previous version');
  assert.equal((await exec(path.join(home, '.galiais/toolchains/go/current/bin/go'), ['version'], {env})).stdout.trim(), 'go version go1.2.3 linux/arm64');

  const badRoot = path.join(home, '.galiais/toolchains/go/versions/9.9.9/bin');
  await fs.mkdir(badRoot, {recursive: true});
  await fs.writeFile(path.join(badRoot, 'go'), '#!/bin/sh\nexit 42\n', {mode: 0o755});
  await assert.rejects(useToolchainVersion({home, id: 'go', version: '9.9.9', baseEnv: env}));
  assert.equal(await current(), 'versions/1.2.3', 'Switch must probe before changing the active symlink');
  const empty = path.join(home, '.galiais/toolchains/zig/versions/0.99');
  await fs.mkdir(empty, {recursive: true});
  const listed = await listToolchains(home, {baseEnv: env});
  assert.deepEqual(listed.toolchains.find(t => t.id === 'zig').installedVersions, []);

  await fixtureVersion('1.2.4', {url: 'http://upstream.invalid/slow.tar.gz'});
  holdDownload = true;
  const started = new Promise(resolve => { slowRequested = resolve; });
  const installing = installToolchain({home, id: 'go', version: '1.2.4', baseEnv: env});
  const rejected = assert.rejects(installing, /终止|取消|abort/i);
  await started;
  await assert.rejects(uninstallToolchain({home, id: 'go', baseEnv: env}), /任务正在执行/);
  assert.equal(cancelActiveOperations().cancelled, 1);
  await rejected;
  assert.equal(await current(), 'versions/1.2.3');
  const leftovers = await fs.readdir(path.join(home, '.galiais/toolchains/go'));
  assert.ok(!leftovers.some(n => n.endsWith('.part') || n.startsWith('.stage-')), 'Cancelled downloads must clean staging files');

  await uninstallToolchain({home, id: 'go', version: '9.9.9', baseEnv: env});
  await uninstallToolchain({home, id: 'go', version: '1.2.3', baseEnv: env});
  await assert.rejects(current(), {code: 'ENOENT'});

  const android = parseAndroidRepository(`<repository><remotePackage path="cmdline-tools;latest"><channelRef ref="channel-0"/><archives><archive><host-os>windows</host-os><complete><url>wrong.zip</url></complete></archive><archive><host-os>linux</host-os><complete><url>tools.zip</url><checksum type="sha1">${'a'.repeat(40)}</checksum></complete></archive></archives></remotePackage><remotePackage path="cmdline-tools;preview"><channelRef ref="channel-1"/><archives><archive><complete><url>preview.zip</url></complete></archive></archives></remotePackage></repository>`);
  assert.equal(android.get('cmdline-tools;latest').filename, 'tools.zip');
  assert.equal(android.size, 1);
  const licensed = parseAndroidRepository('<repository><license id="test-license">Terms\n  of use\n\nKeep  this.</license><remotePackage path="platforms;android-36"><uses-license ref="test-license"/><archives><archive><complete><url>platform.zip</url></complete></archive></archives></remotePackage></repository>');
  assert.equal(licensed.get('platforms;android-36').licenseHash, createHash('sha1').update('Terms of use\n\nKeep this.').digest('hex'), 'SDK license hashes must match the Android XML adapter');

  const project = path.join(home, 'workspace');
  await fs.mkdir(project);
  await fs.writeFile(path.join(project, 'gradlew'), '#!/bin/sh\nprintf "wrapper-ok\\n"\n', {mode: 0o644});
  const compiled = await runCompile({home, cwd: project, command: './gradlew', args: ['help']});
  assert.equal(compiled.ok, true, compiled.stderr);
  assert.match(compiled.stdout, /wrapper-ok/);
  // A package manager/build shell may have children. Cancelling only the parent
  // would leave the background write running after the UI reports cancellation.
  await fs.writeFile(path.join(project, 'gradlew'), '#!/bin/sh\nprintf ready > started\n(sleep 2; printf orphan > orphan) &\nwait\n', {mode: 0o644});
  const building = runCompile({home, cwd: project, command: './gradlew', args: ['build']});
  for (let i = 0; i < 100; i++) {
    if (await fs.access(path.join(project, 'started')).then(() => true).catch(() => false)) break;
    await new Promise(resolve => setTimeout(resolve, 20));
  }
  assert.equal(cancelActiveOperations().cancelled, 1);
  assert.equal((await building).ok, false);
  await new Promise(resolve => setTimeout(resolve, 2100));
  await assert.rejects(fs.access(path.join(project, 'orphan')), {code: 'ENOENT'});
  console.log('Toolchain installer: isolated config, proxy, cache, download, checksum, activation, rollback, cancellation, Android metadata and Gradle wrapper checks passed.');
} finally {
  cancelActiveOperations();
  server.closeAllConnections();
  await new Promise(resolve => server.close(resolve));
  await fs.rm(home, {recursive: true, force: true});
}
