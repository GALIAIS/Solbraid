const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const {execFileSync} = require('node:child_process');

const root = path.resolve(__dirname, '..');
const {revision, version} = require('../runtime/components.json').buildComponents['arm64-v8a']['libbin_provider_core.so'];
if (!/^[a-f0-9]{40}$/.test(revision) || !/^\d+\.\d+\.\d+(?:-[\w.-]+)?$/.test(version)) throw new Error('Invalid provider core revision or version');
const build = path.join(root, 'build', 'provider-core');
fs.mkdirSync(build, {recursive: true});
const source = fs.mkdtempSync(path.join(build, 'source-'));
const archive = path.join(source, 'source.tar');
const win = process.platform === 'win32';
const git = win ? 'git.exe' : 'git';
const run = (exe, args, opts = {}) => execFileSync(exe, args, {cwd: source, stdio: 'inherit', ...opts});
const upstream = process.argv[2] ? path.resolve(process.argv[2]) : path.join(source, 'upstream');
if (!process.argv[2]) run(git, ['clone', '--depth', '1', '--branch', 'v' + version, '--no-checkout', 'https://github.com/yetone/magpie.git', upstream]);
run(git, ['-C', upstream, 'archive', '--format=tar', '-o', archive, revision]);
run(win ? 'tar.exe' : 'tar', ['-xf', archive]);
fs.unlinkSync(archive);
function replaceOnce(file, from, to) {
  const input = fs.readFileSync(path.join(source, file), 'utf8');
  if (!input.includes(from) || input.lastIndexOf(from) !== input.indexOf(from)) throw new Error('Unexpected upstream source: ' + file);
  fs.writeFileSync(path.join(source, file), input.replace(from, () => to));
}
fs.copyFileSync(path.join(__dirname, 'provider-core', 'service.go'), path.join(source, 'internal/gui/solbraid_service.go'));
replaceOnce('main.go', '_ "embed"', '_ "embed"\n "fmt"\n "os"\n "github.com/yetone/magpie/internal/gui"');
replaceOnce('main.go', 'cli.Main(version)', `if len(os.Args) == 2 && os.Args[1] == "solbraid-providers" {
        gui.Version = version
        if err := gui.RunProviderService(); err != nil { fmt.Fprintln(os.Stderr, err); os.Exit(1) }
        return
    }
    cli.Main(version)`);
replaceOnce('internal/gui/providers.go', 's.Fetching = provider.FetchingNew()',
  's.Presets = []presetJSON{}\n\ts.PluginPartners = nil\n\ts.Fetching = provider.FetchingNew()');
replaceOnce('internal/gui/assets/app.js', 'async function show(v) {', 'async function show(v) {\n  if (!["providers", "groups", "plugins"].includes(v)) v = "providers";');
replaceOnce('internal/gui/api.go', 'if linkOnly || settings.Shared().SignInLinkOnly {', 'if isWeb(w) || linkOnly || settings.Shared().SignInLinkOnly {');
const notices = path.join(source, 'THIRD_PARTY_NOTICES');
fs.appendFileSync(notices, '\nmagpie\n' + fs.readFileSync(path.join(source, 'LICENSE'), 'utf8'));
const architectures = {'arm64-v8a': 'arm64', x86_64: 'amd64'};
for (const [abi, arch] of Object.entries(architectures)) {
  const directory = path.join(root, 'downloads', 'offline', abi);
  fs.mkdirSync(directory, {recursive: true});
  const name = 'libbin_provider_core.so';
  const output = path.join(directory, name);
  const tmp = path.join(source, name);
  run(win ? 'go.exe' : 'go', ['build', '-tags', 'nogui', '-mod=readonly', '-trimpath', '-buildvcs=false', '-ldflags', '-s -w -buildid= -X main.version=' + version, '-o', tmp, '.'],
    {env: {...process.env, GOTOOLCHAIN: 'go1.26.8', GOOS: 'linux', GOARCH: arch, CGO_ENABLED: '0'}});
  const bytes = fs.readFileSync(tmp);
  const sha256 = crypto.createHash('sha256').update(bytes).digest('hex');
  const staged = path.join(directory, name + '.' + process.pid + '.tmp');
  fs.copyFileSync(tmp, staged);
  fs.renameSync(staged, output);
  console.log(JSON.stringify({abi, name, size: bytes.length, sha256, source: 'offline'}));
}
const resolved = fs.realpathSync(source);
if (path.dirname(resolved) !== fs.realpathSync(build) || !/^source-[a-z0-9]+$/i.test(path.basename(resolved))) {
  throw new Error('Unexpected provider build directory: ' + resolved);
}
fs.rmSync(resolved, {recursive: true});
