// Solbraid 统一多版本编译器与工具链管理引擎（兼容 Root chroot 与免 Root PRoot，零第三方依赖）。
// 架构特性：versions/<ver> 多版本并存 + current 原子软链切换 + 安装前预检与 SHA-256 校验 + 切换前冒烟验证 + 并发锁与可取消执行。
import fs from "node:fs/promises";
import fss from "node:fs";
import path from "node:path";
import {execFile, spawn} from "node:child_process";
import {promisify} from "node:util";
import {createHash, randomUUID} from "node:crypto";
import {downloadEnvironment, downloadCurlArgs, downloadText, aptDownloadArgs, githubDownloadUrl, readDownloadNetwork, saveDownloadNetwork, redactNetworkText} from "./download-network.mjs";
import {assertSafeVersion, fetchAvailableVersions, resolveVersionDownload, resolveAndroidPackages} from "./toolchain-versions.mjs";

const execFileAsync = promisify(execFile);
const BUNDLED_NODE_DIR = "/opt/galiais-codex/usr/lib/chatgpt/resources";

export const TOOLCHAIN_CATALOG = [
  {
    id: "go", name: "Go", category: "compiler", rootless: true, multiVersion: true,
    summary: "官方 Go 编译器，支持多版本并存与 6 平台交叉编译（Windows / macOS / Linux）",
    binaries: ["go", "gofmt"], approxSizeMB: 72,
    probe: {cmd: "go", args: ["version"]}, binSubdir: "bin",
  },
  {
    id: "zig", name: "Zig (含 C/C++ 交叉编译器)", category: "compiler", rootless: true, multiVersion: true,
    summary: "免 Root 单包自带 zig cc / zig c++，支持 C / C++ / Zig 多版本与多平台交叉编译",
    binaries: ["zig"], approxSizeMB: 48,
    probe: {cmd: "zig", args: ["version"]}, binSubdir: "",
  },
  {
    id: "rust", name: "Rust & Cargo", category: "compiler", rootless: true, multiVersion: true,
    summary: "基于 rustup 管理多版本工具链与交叉编译目标（含 WASM / Linux-musl）",
    binaries: ["rustc", "cargo", "rustup"], approxSizeMB: 260,
    probe: {cmd: "rustc", args: ["--version"]}, binSubdir: "cargo/bin",
  },
  {
    id: "cpp-apt", name: "C/C++ 原生构建套件", category: "compiler", rootless: false, multiVersion: false,
    summary: "Ubuntu APT 软件包：GCC / G++ / Clang / CMake / Ninja / pkg-config / GDB",
    binaries: ["gcc", "g++", "clang", "cmake", "make", "ninja"], approxSizeMB: 320,
    probe: {cmd: "gcc", args: ["--version"]}, binSubdir: "",
  },
  {
    id: "python", name: "Python & uv", category: "runtime", rootless: true, multiVersion: true,
    summary: "免 Root 托管多版本便携 CPython（3.8–3.14）与 uv 虚拟环境/依赖管理",
    binaries: ["uv", "python3"], approxSizeMB: 45,
    probe: {cmd: "python3", args: ["--version"]}, binSubdir: "bin",
  },
  {
    id: "node", name: "Node.js & npm", category: "runtime", rootless: true, multiVersion: true,
    summary: "默认内置 Node.js，亦支持多版本 LTS/历史版本并存与切换",
    binaries: ["node", "npm"], approxSizeMB: 42,
    probe: {cmd: "node", args: ["-v"]}, binSubdir: "bin",
  },
  {
    id: "pnpm", name: "pnpm", category: "package-manager", rootless: true, multiVersion: true,
    summary: "内容寻址硬链接 Node.js 依赖管理器，支持多版本并存切换",
    binaries: ["pnpm"], approxSizeMB: 14,
    probe: {cmd: "pnpm", args: ["--version"]}, binSubdir: "bin",
  },
  {
    id: "bun", name: "Bun", category: "runtime", rootless: true, multiVersion: true,
    summary: "高性能 JavaScript / TypeScript 运行时、打包与测试工具，支持多版本切换",
    binaries: ["bun", "bunx"], approxSizeMB: 36,
    probe: {cmd: "bun", args: ["--version"]}, binSubdir: "bin",
  },
  {
    id: "java", name: "OpenJDK (Temurin)", category: "compiler", rootless: true, multiVersion: true,
    summary: "Java 编译器与 JVM 运行时，支持 JDK 8 / 11 / 17 / 21 / 25 多版本切换",
    binaries: ["java", "javac"], approxSizeMB: 190,
    probe: {cmd: "javac", args: ["-version"]}, binSubdir: "bin",
  },
  {
    id: "android-sdk", name: "Android SDK", category: "sdk", rootless: true, multiVersion: true, requiresJdk: true,
    summary: "自动接管 ~/android-sdk，管理 cmdline-tools、多版本 API Platforms、Build-Tools 与 ARM64 原生 aapt2",
    binaries: process.arch === "arm64" ? ["sdkmanager", "aapt2"] : ["sdkmanager", "adb", "aapt2"], approxSizeMB: 185,
    probe: {cmd: "sdkmanager", args: ["--version"]}, binSubdir: "cmdline-tools/latest/bin",
  },
  {
    id: "gradle", name: "Gradle", category: "sdk", rootless: true, multiVersion: true, requiresJdk: true,
    summary: "JVM / Android 构建系统，支持 7.x / 8.x / 9.x 官方历史版本并存与 SHA-256 校验",
    binaries: ["gradle"], approxSizeMB: 135,
    probe: {cmd: "gradle", args: ["--version"]}, binSubdir: "bin",
  },
  {
    id: "kotlin", name: "Kotlin SDK (kotlinc)", category: "sdk", rootless: true, multiVersion: true, requiresJdk: true,
    summary: "JetBrains 官方独立 Kotlin 编译器，支持历史版本并存与免 Gradle 直接编译 .kt",
    binaries: ["kotlinc", "kotlin"], approxSizeMB: 86,
    probe: {cmd: "kotlinc", args: ["-version"]}, binSubdir: "bin",
  },
  {
    id: "maven", name: "Apache Maven", category: "sdk", rootless: true, multiVersion: true, requiresJdk: true,
    summary: "Java 生态标准构建与依赖管理 SDK，支持 3.8 / 3.9 / 3.10 历史版本与 SHA-512 校验",
    binaries: ["mvn"], approxSizeMB: 9,
    probe: {cmd: "mvn", args: ["-v"]}, binSubdir: "bin",
  },
  {
    id: "dotnet", name: ".NET SDK", category: "sdk", rootless: true, multiVersion: true,
    summary: "微软官方原生 Linux ARM64/x64 .NET SDK，支持 .NET 8 / 9 / 10 / 11 多版本并存与 SHA-512 校验",
    binaries: ["dotnet"], approxSizeMB: 215,
    probe: {cmd: "dotnet", args: ["--version"]}, binSubdir: "",
  },
  {
    id: "dart", name: "Dart SDK", category: "sdk", rootless: true, multiVersion: true,
    summary: "Google 官方原生 ARM64 Dart SDK，支持历史版本与 SHA-256 校验（注：Flutter Linux 上游暂仅提供 x64）",
    binaries: ["dart"], approxSizeMB: 250,
    probe: {cmd: "dart", args: ["--version"]}, binSubdir: "bin",
  },
  {
    id: "wasi-sdk", name: "WASI / WebAssembly SDK", category: "sdk", rootless: true, multiVersion: true,
    summary: "原生 ARM64 Clang/LLVM + WASI sysroot，可将 C/C++ 编译为跨平台 .wasm 模块",
    binaries: ["clang", "wasm-ld"], approxSizeMB: 184,
    probe: {cmd: "clang", args: ["--version"]}, binSubdir: "bin",
  },
];

export const MIRROR_PRESETS = {
  cn: {
    id: "cn", label: "中国大陆镜像源",
    npmRegistry: "https://registry.npmmirror.com",
    pypiIndexUrl: "https://pypi.tuna.tsinghua.edu.cn/simple",
    goProxy: "https://goproxy.cn,direct",
    rustupDistServer: "https://rsproxy.cn",
    rustupUpdateRoot: "https://rsproxy.cn/rustup",
  },
  official: {
    id: "official", label: "全球官方直连源",
    npmRegistry: "", pypiIndexUrl: "",
    goProxy: "https://proxy.golang.org,direct",
    rustupDistServer: "", rustupUpdateRoot: "",
  },
};

// 并发锁与活跃任务取消控制表（防止并发损坏 dpkg / 托管目录）
const activeOps = new Map(); // opKey -> { token, abortController, child, startedAt, id }

function killProcessTree(child, signal) {
  if (!child?.pid) return;
  try { process.kill(-child.pid, signal); } catch { try { child.kill(signal); } catch {} }
}

export function cancelActiveOperations() {
  let cancelled = 0;
  for (const [, op] of activeOps) {
    cancelled++;
    try { op.abortController?.abort(); } catch {}
    if (op.child && op.child.exitCode === null) {
      const child = op.child;
      killProcessTree(child, "SIGTERM");
      setTimeout(() => killProcessTree(child, "SIGKILL"), 1500).unref?.();
    }
  }
  return {ok: true, cancelled};
}

function VALID_VERSION(version) { try { assertSafeVersion(version); return true; } catch { return false; } }

function toolchainsRoot(home) { return path.join(home, ".galiais", "toolchains"); }
function toolchainProfilePath(home) { return path.join(home, ".galiais", "env", "toolchain-profile.sh"); }
function mirrorMetaPath(home) { return path.join(toolchainsRoot(home), "mirrors.json"); }
function statePath(home) { return path.join(toolchainsRoot(home), "state.json"); }

async function readJsonSafe(file, fallback) {
  try { return JSON.parse(await fs.readFile(file, "utf8")); } catch { return fallback; }
}

async function writeJsonAtomic(file, obj) {
  await fs.mkdir(path.dirname(file), {recursive: true, mode: 0o700});
  const tmp = `${file}.${randomUUID()}.tmp`;
  await fs.writeFile(tmp, JSON.stringify(obj, null, 2) + "\n", {mode: 0o600});
  await fs.rename(tmp, file);
}

function shaFile(file, algo = "sha256") {
  return new Promise((resolve, reject) => {
    const hash = createHash(algo);
    const s = fss.createReadStream(file, {highWaterMark: 128 * 1024});
    s.on("data", chunk => hash.update(chunk));
    s.once("error", reject);
    s.once("end", () => resolve(hash.digest("hex")));
  });
}

export function detectAndroidSdkHome(home, baseEnv = process.env) {
  for (const cand of [baseEnv.ANDROID_HOME, baseEnv.ANDROID_SDK_ROOT, path.join(home, "android-sdk"), "/opt/android-sdk"]) {
    if (cand && fss.existsSync(cand)) return cand;
  }
  return path.join(home, "android-sdk");
}

async function inspectAndroidSdk(home, env) {
  const sdkHome = detectAndroidSdkHome(home, env);
  if (!fss.existsSync(sdkHome)) {
    return {installed: false, sdkHome, platforms: [], buildTools: [], hasSdkManager: false, aapt2Path: "", activeVersion: "", version: ""};
  }
  const platformsDir = path.join(sdkHome, "platforms");
  const platforms = fss.existsSync(platformsDir)
    ? (await fs.readdir(platformsDir, {withFileTypes: true}).catch(() => []))
      .filter(d => d.isDirectory() && /^android-\d+$/.test(d.name) && fss.existsSync(path.join(platformsDir, d.name, "android.jar")))
      .map(d => d.name)
      .sort((a, b) => b.localeCompare(a, undefined, {numeric: true}))
    : [];
  const btDir = path.join(sdkHome, "build-tools");
  const buildTools = fss.existsSync(btDir)
    ? (await fs.readdir(btDir, {withFileTypes: true}).catch(() => []))
      .filter(d => d.isDirectory())
      .map(d => d.name)
      .sort((a, b) => b.localeCompare(a, undefined, {numeric: true}))
    : [];
  const sdkMgr = path.join(sdkHome, "cmdline-tools", "latest", "bin", "sdkmanager");
  const hasSdkManager = await execFileAsync(sdkMgr, ["--version"], {env, timeout: 15_000}).then(r => /^\d/.test(r.stdout.trim())).catch(() => false);
  let aapt2Path = "";
  const aapt2Cands = [
    ...buildTools.map(v => path.join(btDir, v, "aapt2")),
    path.join(sdkHome, "arm64-tools", "aapt2"),
    "/usr/bin/aapt2",
  ];
  for (const c of aapt2Cands) {
    if (!fss.existsSync(c)) continue;
    const ok = await execFileAsync(c, ["version"], {env, timeout: 4000}).then(() => true).catch(() => false);
    if (ok) { aapt2Path = c; break; }
  }
  const st = await readJsonSafe(statePath(home), {});
  const savedActive = st.active?.["android-sdk"] || "";
  const activeVersion = (savedActive && platforms.includes(savedActive)) ? savedActive : (platforms[0] || (hasSdkManager ? "cmdline-tools" : ""));
  const installed = hasSdkManager && platforms.length > 0 && (process.arch !== "arm64" || Boolean(aapt2Path));
  const parts = [];
  if (platforms.length) parts.push(platforms.slice(0, 3).join(", "));
  if (buildTools.length) parts.push(`build-tools ${buildTools[0]}`);
  if (aapt2Path) parts.push("aapt2 OK");
  else if (process.arch === "arm64" && installed) parts.push("缺 ARM64 aapt2");
  return {installed, sdkHome, platforms, buildTools, hasSdkManager, aapt2Path, activeVersion, version: parts.join(" · ")};
}

async function dirSizeBytes(dir, maxDepth = 5) {
  if (!dir || !fss.existsSync(dir)) return 0;
  let total = 0;
  async function walk(p, d) {
    if (d > maxDepth) return;
    let list;
    try { list = await fs.readdir(p, {withFileTypes: true}); } catch { return; }
    for (const e of list) {
      const full = path.join(p, e.name);
      try {
        if (e.isSymbolicLink()) continue;
        if (e.isDirectory()) await walk(full, d + 1);
        else total += (await fs.stat(full)).size;
      } catch {}
    }
  }
  await walk(dir, 0);
  return total;
}

/** 构造包含所有激活版本 bin/、内置 Node 路径及镜像变量的统一环境（兼容新多版本 current 与旧扁平目录）。 */
export function buildManagedToolchainEnv(home, baseEnv = process.env, mirrorCfg = {}) {
  const root = toolchainsRoot(home);
  const extraBins = [];
  const env = {HOME: home};
  const resolveActiveRoot = id => {
    const cur = path.join(root, id, "current");
    if (fss.existsSync(cur)) return cur;
    const legacy = path.join(root, id);
    if (fss.existsSync(path.join(legacy, "bin")) || (id === "zig" && fss.existsSync(path.join(legacy, "zig")))) return legacy;
    return "";
  };

  const goRoot = resolveActiveRoot("go");
  if (goRoot) {
    extraBins.push(path.join(goRoot, "bin"), path.join(root, "go-work", "bin"));
    env.GOROOT = goRoot;
    env.GOPATH = path.join(root, "go-work");
  }
  const zigRoot = resolveActiveRoot("zig");
  if (zigRoot) extraBins.push(zigRoot);

  const rustRoot = path.join(root, "rust");
  if (fss.existsSync(path.join(rustRoot, "cargo", "bin"))) {
    extraBins.push(path.join(rustRoot, "cargo", "bin"));
    env.CARGO_HOME = path.join(rustRoot, "cargo");
    env.RUSTUP_HOME = path.join(rustRoot, "rustup");
  }
  const pyRoot = path.join(root, "python");
  if (fss.existsSync(path.join(pyRoot, "bin"))) {
    extraBins.push(path.join(pyRoot, "bin"));
    env.UV_PYTHON_INSTALL_DIR = path.join(pyRoot, "pythons");
    env.UV_TOOL_BIN_DIR = path.join(pyRoot, "bin");
    env.UV_PYTHON_BIN_DIR = path.join(pyRoot, "bin");
    env.UV_LINK_MODE = "copy";
  }
  const nodeCur = path.join(root, "node", "current", "bin");
  if (fss.existsSync(nodeCur)) {
    const shims = path.join(root, "node", "current", "shims");
    if (fss.existsSync(shims)) extraBins.push(shims);
    extraBins.push(nodeCur);
  }
  const pnpmRoot = resolveActiveRoot("pnpm");
  if (pnpmRoot && fss.existsSync(path.join(pnpmRoot, "bin"))) {
    extraBins.push(path.join(pnpmRoot, "bin"));
    env.PNPM_HOME = path.join(pnpmRoot, "bin");
  }
  const bunRoot = resolveActiveRoot("bun");
  if (bunRoot && fss.existsSync(path.join(bunRoot, "bin"))) {
    extraBins.push(path.join(bunRoot, "bin"));
    env.BUN_INSTALL = bunRoot;
  }
  const javaCur = path.join(root, "java", "current");
  const javaLegacy = path.join(root, "jdk");
  const javaRoot = fss.existsSync(path.join(javaCur, "bin")) ? javaCur : (fss.existsSync(path.join(javaLegacy, "bin")) ? javaLegacy : "");
  if (javaRoot) {
    extraBins.push(path.join(javaRoot, "bin"));
    env.JAVA_HOME = javaRoot;
  }

  // SDK 环境注入（Android SDK / Gradle / Kotlin / Maven / .NET / Dart / WASI SDK）
  const androidSdk = detectAndroidSdkHome(home, baseEnv);
  if (fss.existsSync(androidSdk)) {
    env.ANDROID_HOME = androidSdk;
    env.ANDROID_SDK_ROOT = androidSdk;
    for (const sub of ["arm64-tools", path.join("cmdline-tools", "latest", "bin"), ...(process.arch === "arm64" ? [] : ["platform-tools"])]) {
      const p = path.join(androidSdk, sub);
      if (fss.existsSync(p)) extraBins.push(p);
    }
  }
  const gradleRoot = resolveActiveRoot("gradle");
  if (gradleRoot && fss.existsSync(path.join(gradleRoot, "bin"))) {
    extraBins.push(path.join(gradleRoot, "bin"));
    env.GRADLE_HOME = gradleRoot;
  }
  const kotlinRoot = resolveActiveRoot("kotlin");
  if (kotlinRoot && fss.existsSync(path.join(kotlinRoot, "bin"))) {
    extraBins.push(path.join(kotlinRoot, "bin"));
    env.KOTLIN_HOME = kotlinRoot;
  }
  const mavenRoot = resolveActiveRoot("maven");
  if (mavenRoot && fss.existsSync(path.join(mavenRoot, "bin"))) {
    extraBins.push(path.join(mavenRoot, "bin"));
    env.MAVEN_HOME = mavenRoot;
  }
  const dotnetRoot = resolveActiveRoot("dotnet");
  if (dotnetRoot && fss.existsSync(path.join(dotnetRoot, "dotnet"))) {
    extraBins.push(fss.existsSync(path.join(dotnetRoot, "bin", "dotnet")) ? path.join(dotnetRoot, "bin") : dotnetRoot);
    env.DOTNET_ROOT = dotnetRoot;
    env.DOTNET_CLI_TELEMETRY_OPTOUT = "1";
  }
  const dartRoot = resolveActiveRoot("dart");
  if (dartRoot && fss.existsSync(path.join(dartRoot, "bin"))) {
    extraBins.push(path.join(dartRoot, "bin"));
    env.DART_SDK = dartRoot;
  }
  const wasiRoot = resolveActiveRoot("wasi-sdk");
  if (wasiRoot && fss.existsSync(path.join(wasiRoot, "bin"))) {
    env.WASI_SDK_PATH = wasiRoot;
  }

  if (mirrorCfg.goProxy) env.GOPROXY = mirrorCfg.goProxy;
  if (mirrorCfg.preset || mirrorCfg.rustupDistServer) env.RUSTUP_DIST_SERVER = mirrorCfg.rustupDistServer || "https://static.rust-lang.org";
  if (mirrorCfg.preset || mirrorCfg.rustupUpdateRoot) env.RUSTUP_UPDATE_ROOT = mirrorCfg.rustupUpdateRoot || "https://static.rust-lang.org/rustup";

  // 兜底把 Solbraid 内置 node/npm 放在受管版本之后，确保系统缺 /usr/bin/node 时所有工具依然可用
  const tailBins = fss.existsSync(BUNDLED_NODE_DIR) ? [BUNDLED_NODE_DIR] : [];
  const sep = process.platform === "win32" ? ";" : ":";
  const merged = [...extraBins, ...(baseEnv.PATH || "").split(sep), ...tailBins].filter(Boolean);
  env.PATH = [...new Set(merged)].join(sep);
  return {env, extraBins};
}

export async function writeToolchainProfile(home, baseEnv = process.env) {
  const mirrorCfg = await readJsonSafe(mirrorMetaPath(home), {});
  const {env, extraBins} = buildManagedToolchainEnv(home, {...baseEnv, PATH: ""}, mirrorCfg);
  const lines = ["# Auto-generated by Solbraid Toolchain & Dependency Studio"];
  for (const [k, v] of Object.entries(env)) {
    if (k === "PATH" || !v) continue;
    lines.push(`export ${k}='${String(v).replace(/'/g, "'\\''")}'`);
  }
  for (let i = extraBins.length - 1; i >= 0; i--) {
    const q = `'${extraBins[i].replace(/'/g, "'\\''")}'`;
    lines.push(`case ":$PATH:" in *:${q}:*) ;; *) export PATH=${q}:"$PATH" ;; esac`);
  }
  if (fss.existsSync(BUNDLED_NODE_DIR)) {
    lines.push(`case ":$PATH:" in *:${BUNDLED_NODE_DIR}:*) ;; *) export PATH="$PATH:${BUNDLED_NODE_DIR}" ;; esac`);
  }
  const target = toolchainProfilePath(home);
  await fs.mkdir(path.dirname(target), {recursive: true, mode: 0o700});
  const tmp = `${target}.${randomUUID()}.tmp`;
  await fs.writeFile(tmp, lines.join("\n") + "\n", {mode: 0o600});
  await fs.rename(tmp, target);
  return {profilePath: target, binCount: extraBins.length};
}

const TOOLCHAIN_LIST_CACHE_TTL_MS = 30_000;
const toolchainListCache = new Map(); // `${home}|${hasHostAptBridge}` -> {ts, sig, value}

function computeToolchainCacheSignature(home, mergedEnv, hasHostAptBridge) {
  const root = toolchainsRoot(home);
  const parts = [String(Boolean(hasHostAptBridge)), String(mergedEnv.PATH || "")];
  const statSig = p => {
    try {
      const st = fss.lstatSync(p);
      return st.isSymbolicLink() ? `L:${fss.readlinkSync(p)}:${st.mtimeMs}` : `M:${st.mtimeMs}`;
    } catch {
      return "-";
    }
  };
  parts.push(statSig(root), statSig(mirrorMetaPath(home)), statSig(statePath(home)));
  for (const spec of TOOLCHAIN_CATALOG) {
    parts.push(statSig(path.join(root, spec.id)), statSig(path.join(root, spec.id, "current")));
  }
  return parts.join("|");
}

export function invalidateToolchainCache(home = "") {
  if (!home) {
    toolchainListCache.clear();
    return;
  }
  const prefix = `${home}|`;
  for (const key of [...toolchainListCache.keys()]) {
    if (key.startsWith(prefix)) toolchainListCache.delete(key);
  }
}

/** 纯 Node 零子进程 `$PATH` 可执行文件解析（彻底替代 `which`/`where` 短命子进程，耗时 <1ms）。 */
export function resolveExecutableInPath(cmd, env = process.env) {
  const raw = String(cmd || "").trim();
  if (!raw) return "";
  const isWin = process.platform === "win32";
  const canExec = candidate => {
    try {
      const st = fss.statSync(candidate);
      if (!st.isFile()) return false;
      if (!isWin) fss.accessSync(candidate, fss.constants.X_OK);
      return true;
    } catch {
      return false;
    }
  };
  if (raw.includes("/") || (isWin && raw.includes("\\"))) {
    return canExec(raw) ? raw : "";
  }
  const pathVal = String(env?.PATH || env?.Path || process.env.PATH || "");
  const dirs = pathVal.split(path.delimiter).filter(Boolean);
  const exts = isWin
    ? String(env?.PATHEXT || ".EXE;.CMD;.BAT;.COM").split(";").filter(Boolean)
    : [""];
  for (const dir of dirs) {
    for (const ext of exts) {
      const candidate = path.join(dir, ext && !raw.toLowerCase().endsWith(ext.toLowerCase()) ? raw + ext : raw);
      if (canExec(candidate)) return candidate;
    }
  }
  return "";
}

async function probeBinary(cmd, args, env) {
  // 先做零子进程 PATH 预检：未安装的工具链不再盲目 fork 子进程触发 ENOENT，已安装时直接拿到绝对路径省去 `which` fork
  const resolved = resolveExecutableInPath(cmd, env);
  if (!resolved) return {installed: false, version: "", path: ""};
  try {
    const {stdout, stderr} = await execFileAsync(resolved, args, {env, timeout: 6000});
    const first = (String(stdout || "") + "\n" + String(stderr || "")).trim().split(/\r?\n/).map(s => s.trim()).find(Boolean) || "";
    return {installed: true, version: first.slice(0, 80), path: resolved};
  } catch {
    return {installed: false, version: "", path: ""};
  }
}

async function listInstalledVersionsFor(home, id, env) {
  const root = toolchainsRoot(home);
  if (id === "rust") {
    const rustupBin = path.join(root, "rust", "cargo", "bin", "rustup");
    if (!fss.existsSync(rustupBin)) return {versions: [], activeVersion: ""};
    try {
      const {stdout} = await execFileAsync(rustupBin, ["toolchain", "list"], {env, timeout: 8000});
      const versions = [];
      let activeVersion = "";
      for (const line of stdout.trim().split(/\r?\n/).filter(Boolean)) {
        const isDef = line.includes("(default)") || line.includes("(active");
        const name = line.split(/\s+/)[0].replace(/-(aarch64|x86_64)-.*$/, "");
        if (name) {
          versions.push(name);
          if (isDef) activeVersion = name;
        }
      }
      return {versions, activeVersion};
    } catch { return {versions: [], activeVersion: ""}; }
  }
  if (id === "python") {
    const pyDir = path.join(root, "python", "pythons");
    const versions = [];
    if (fss.existsSync(pyDir)) {
      for (const e of await fs.readdir(pyDir).catch(() => [])) {
        const m = /cpython-(\d+\.\d+\.\d+)/.exec(e);
        if (m) versions.push(m[1]);
      }
    }
    const state = await readJsonSafe(statePath(home), {});
    const sorted = [...new Set(versions)].sort((a, b) => b.localeCompare(a, undefined, {numeric: true}));
    return {versions: sorted, activeVersion: state.active?.python || sorted[0] || ""};
  }
  const vDir = path.join(root, id, "versions");
  const versions = fss.existsSync(vDir)
    ? (await fs.readdir(vDir, {withFileTypes: true}).catch(() => [])).filter(d => {
      const spec = TOOLCHAIN_CATALOG.find(t => t.id === id);
      return d.isDirectory() && VALID_VERSION(d.name) && fss.existsSync(path.join(vDir, d.name, spec.binSubdir || "", spec.probe.cmd));
    }).map(d => d.name).sort((a, b) => b.localeCompare(a, undefined, {numeric: true}))
    : [];
  let activeVersion = "";
  const curLink = path.join(root, id, "current");
  if (fss.existsSync(curLink)) {
    try { activeVersion = path.basename(await fs.readlink(curLink)); } catch {}
  }
  return {versions, activeVersion};
}

export async function isAptDirectlyWritable() {
  if (process.platform !== "linux") return false;
  if (typeof process.getuid === "function" && process.getuid() === 0) return true;
  try { await fs.access("/var/lib/dpkg/lock-frontend", fss.constants.W_OK); return true; } catch { return false; }
}

/** 扫描全部 9 套编译器/运行时、已装多版本清单、当前激活版本、APT 写权限与镜像配置（带目录指纹+30s 短时缓存，外部变更秒级失效）。 */
export async function listToolchains(home, {hasHostAptBridge = false, baseEnv = process.env, refresh = false} = {}) {
  const mirrorCfg = await readJsonSafe(mirrorMetaPath(home), {});
  const dlNet = await readDownloadNetwork(home);
  const {env: tcEnv} = buildManagedToolchainEnv(home, baseEnv, mirrorCfg);
  const mergedEnv = {...baseEnv, ...downloadEnvironment(dlNet, baseEnv), ...tcEnv};
  const cacheKey = `${home}|${Boolean(hasHostAptBridge)}`;
  const cacheSig = computeToolchainCacheSignature(home, mergedEnv, hasHostAptBridge);
  if (!refresh) {
    const cached = toolchainListCache.get(cacheKey);
    if (cached && cached.sig === cacheSig && Date.now() - cached.ts < TOOLCHAIN_LIST_CACHE_TTL_MS) {
      return cached.value;
    }
  }
  const root = toolchainsRoot(home);
  const directApt = await isAptDirectlyWritable();

  const items = await Promise.all(TOOLCHAIN_CATALOG.map(async spec => {
    if (spec.id === "android-sdk") {
      const info = await inspectAndroidSdk(home, mergedEnv);
      const diskBytes = info.installed ? await dirSizeBytes(info.sdkHome, 3) : 0;
      return {
        ...spec,
        installed: info.installed,
        version: info.version,
        activeVersion: info.activeVersion,
        installedVersions: info.platforms,
        binPath: info.hasSdkManager ? path.join(info.sdkHome, "cmdline-tools", "latest", "bin", "sdkmanager") : info.sdkHome,
        managed: info.installed,
        diskBytes,
        canUninstall: info.platforms.length > 0,
      };
    }
    let probe;
    if (spec.id === "wasi-sdk") {
      const wasiClang = path.join(root, "wasi-sdk", "current", "bin", "clang");
      probe = fss.existsSync(wasiClang) ? await probeBinary(wasiClang, spec.probe.args, mergedEnv) : {installed: false, version: "", path: ""};
    } else {
      probe = await probeBinary(spec.probe.cmd, spec.probe.args, mergedEnv);

    }
    const {versions: installedVersions, activeVersion} = await listInstalledVersionsFor(home, spec.id, mergedEnv);
    const managedRoot = path.join(root, spec.id);
    const managed = installedVersions.length > 0 || Boolean(probe.path && path.resolve(probe.path).startsWith(path.resolve(root)));
    const diskBytes = managed ? await dirSizeBytes(managedRoot, 4) : 0;
    return {
      ...spec,
      installed: probe.installed,
      version: probe.version,
      activeVersion,
      installedVersions,
      binPath: probe.path,
      managed,
      diskBytes,
      canUninstall: managed && spec.id !== "cpp-apt",
    };
  }));

  const isCnMirror = Boolean(
    (dlNet.npmRegistry || "").includes("npmmirror") ||
    (dlNet.pypiIndexUrl || "").includes("tuna.tsinghua") ||
    (mirrorCfg.goProxy || "").includes("goproxy.cn"),
  );
  const result = {
    ok: true,
    platform: process.platform,
    arch: process.arch,
    isRoot: typeof process.getuid === "function" ? process.getuid() === 0 : false,
    aptWritable: directApt || hasHostAptBridge,
    aptViaHostRoot: !directApt && hasHostAptBridge,
    toolchainsRoot: root,
    mirrorPreset: isCnMirror ? "cn" : "official",
    mirrors: {...mirrorCfg, npmRegistry: dlNet.npmRegistry || "", pypiIndexUrl: dlNet.pypiIndexUrl || "", githubMirrorPrefix: dlNet.githubMirrorPrefix || ""},
    toolchains: items,
  };
  toolchainListCache.set(cacheKey, {ts: Date.now(), sig: cacheSig, value: result});
  return result;
}

function runCommandStream(cmd, args, {env, cwd, opKey = "", stdinText = "", onLine = () => {}, onStdout = () => {}, onStderr = () => {}, timeoutMs = 600_000} = {}) {
  return new Promise((resolve, reject) => {
    const op = opKey ? activeOps.get(opKey) : null;
    if (op?.abortController?.signal?.aborted) { reject(new Error("操作已取消")); return; }
    const child = spawn(cmd, args, {env, cwd, detached: process.platform !== "win32", stdio: [stdinText ? "pipe" : "ignore", "pipe", "pipe"]});
    child.stdin?.on("error", () => {});
    if (stdinText && child.stdin) {
      try { child.stdin.write(stdinText); child.stdin.end(); } catch {}
    }
    if (op) op.child = child;
    let output = "";
    const push = chunk => {
      const text = chunk.toString("utf8");
      output = (output + text).slice(-32_768);
      for (const line of text.split(/\r?\n/)) { const t = line.trim(); if (t) onLine(redactNetworkText(t)); }
    };
    const timer = setTimeout(() => {
      killProcessTree(child, "SIGKILL");
      reject(new Error(`命令超时 (${Math.round(timeoutMs / 1000)}s): ${cmd}`));
    }, timeoutMs);
    child.stdout?.on("data", chunk => { onStdout(chunk.toString("utf8")); push(chunk); });
    child.stderr?.on("data", chunk => { onStderr(chunk.toString("utf8")); push(chunk); });
    child.on("error", err => { clearTimeout(timer); reject(err); });
    child.on("close", (code, sig) => {
      clearTimeout(timer);
      if (op?.abortController?.signal?.aborted || sig === "SIGTERM") reject(new Error("操作已由用户终止"));
      else if (code === 0) resolve(output);
      else reject(new Error(redactNetworkText(output.trim().slice(-4096) || `${cmd} exit ${code}`)));
    });
  });
}

async function fetchChecksumFromUrl(checksumUrl, network, filename = "") {
  const text = (await downloadText(checksumUrl, network)).trim();
  for (const line of text.split(/\r?\n/)) {
    const m = /^([a-f0-9]{128}|[a-f0-9]{64})(?:\s+\*?(.+))?$/i.exec(line.trim());
    if (m && (!filename || !m[2] || path.basename(m[2].trim()) === filename))
      return {algo: m[1].length === 128 ? "sha512" : "sha256", hash: m[1].toLowerCase()};
  }
  throw new Error("上游校验清单不包含所选安装包");
}

async function verifyArchive(file, dl, network) {
  let algo = dl.sha512 ? "sha512" : dl.sha256 ? "sha256" : dl.sha1 ? "sha1" : "";
  let expected = dl[algo] || "";
  if (!expected && (dl.shasumsUrl || dl.checksumUrl)) {
    const result = await fetchChecksumFromUrl(dl.shasumsUrl || dl.checksumUrl, network, dl.shasumsUrl ? dl.filename : "");
    algo = result.algo; expected = result.hash;
  }
  if (!expected) return; // Older upstream releases may only offer HTTPS plus an execution check.
  if (!/^[a-f0-9]+$/i.test(expected) || (await shaFile(file, algo)).toLowerCase() !== expected.toLowerCase())
    throw new Error(`${algo.toUpperCase()} 校验失败，已丢弃安装包`);
}

async function replaceDirectory(staged, destination) {
  await fs.mkdir(path.dirname(destination), {recursive: true});
  const backup = `${destination}.backup-${randomUUID()}`;
  const exists = fss.existsSync(destination);
  if (exists) await fs.rename(destination, backup);
  try { await fs.rename(staged, destination); }
  catch (error) { if (exists) await fs.rename(backup, destination); throw error; }
  if (exists) await fs.rm(backup, {recursive: true, force: true});
}

async function validateToolchainRoot(spec, toolRoot, env) {
  const bin = spec.binSubdir ? path.join(toolRoot, spec.binSubdir) : toolRoot;
  const variables = {go: "GOROOT", java: "JAVA_HOME", gradle: "GRADLE_HOME", kotlin: "KOTLIN_HOME", maven: "MAVEN_HOME", dotnet: "DOTNET_ROOT", dart: "DART_SDK", "wasi-sdk": "WASI_SDK_PATH", bun: "BUN_INSTALL"};
  const probeEnv = {...env, PATH: bin + ":" + (env.PATH || ""), ...(variables[spec.id] ? {[variables[spec.id]]: toolRoot} : {})};
  const probe = spec.id === "node" && fss.existsSync(path.join(toolRoot, "shims", "node")) ? path.join(toolRoot, "shims", "node")
    : spec.id === "dotnet" && fss.existsSync(path.join(toolRoot, "bin", "dotnet")) ? path.join(toolRoot, "bin", "dotnet") : path.join(bin, spec.probe.cmd);
  await execFileAsync(probe, spec.probe.args, {env: probeEnv, timeout: 30_000});
}

async function extractTarXz(archivePath, destDir, env, opKey) {
  // 优先系统 xz/tar；缺少 xz 时自动降级使用 python3 内置 lzma + tarfile 解包（零 which 子进程检测）
  if (resolveExecutableInPath("xz", env)) {
    await runCommandStream("tar", ["-xJf", archivePath, "-C", destDir], {env, opKey});
    return;
  }
  if (resolveExecutableInPath("python3", env)) {
    await runCommandStream("python3", ["-c", `import tarfile,sys; tarfile.open(sys.argv[1],'r:xz').extractall(sys.argv[2])`, archivePath, destDir], {env, opKey});
    return;
  }
  throw new Error("当前系统缺少 xz 解压工具（亦未安装 Python 3）。请先在「系统包」安装 xz-utils，或先安装 Python 工具链后再安装 Zig。");
}

async function setActiveSymlink(home, id, version, env = {...process.env, ...buildManagedToolchainEnv(home).env}) {
  const base = path.join(toolchainsRoot(home), id);
  const targetRel = path.join("versions", version);
  const absTarget = path.join(base, targetRel);
  if (!fss.existsSync(absTarget)) throw new Error(`未找到已安装的 ${id} 版本：${version}`);
  await validateToolchainRoot(TOOLCHAIN_CATALOG.find(t => t.id === id), absTarget, env);
  activeOps.get(id)?.abortController.signal.throwIfAborted();
  const linkPath = path.join(base, "current");
  const tmpLink = `${linkPath}.${randomUUID()}.tmp`;
  await fs.symlink(targetRel, tmpLink);
  await fs.rename(tmpLink, linkPath);
}

/** 严谨安装指定编译器与指定版本（支持历史版本、SHA-256 校验、切换前冒烟自检、并发锁与中止清理）。 */
export async function installToolchain({
  home, id, version = "", setDefault = true, extraTargets = [], aptComponents = [],
  onProgress = () => {}, onAptExec = null, baseEnv = process.env,
} = {}) {
  const spec = TOOLCHAIN_CATALOG.find(t => t.id === id);
  if (!spec) throw new Error(`未知工具链：${id}`);
  if (activeOps.size) throw new Error("工具链中心已有任务正在执行，请等待完成或先终止当前任务");

  const opKey = id;
  const opToken = randomUUID();
  const abortController = new AbortController();
  const assertNotAborted = () => { if (abortController.signal.aborted) throw new Error("操作已由用户终止"); };
  activeOps.set(opKey, {token: opToken, abortController, child: null, startedAt: Date.now(), id});
  const emit = (percent, message, logLine = "") => onProgress({id, stage: "install", percent, message, logLine});

  try {
    const root = toolchainsRoot(home);
    await fs.mkdir(root, {recursive: true, mode: 0o700});
    const dlNet = await readDownloadNetwork(home);
    const mirrorCfg = await readJsonSafe(mirrorMetaPath(home), {});
    const {env: tcEnv} = buildManagedToolchainEnv(home, baseEnv, mirrorCfg);
    const env = {...baseEnv, ...downloadEnvironment(dlNet, baseEnv), ...tcEnv};
    const network = {config: dlNet, env, signal: abortController.signal};
    const download = (url, file, onLine = () => {}) => runCommandStream("curl", [...downloadCurlArgs(dlNet), "--output", file, "--url", githubDownloadUrl(url, dlNet)], {env, opKey, onLine});
    const gnuArch = process.arch === "arm64" ? "aarch64" : "x86_64";

    if (id === "cpp-apt") {
      const pkgs = (Array.isArray(aptComponents) && aptComponents.length > 0 ? aptComponents : ["build-essential", "clang", "cmake", "ninja-build", "pkg-config"])
        .filter(p => /^[a-z0-9][a-z0-9.+-]{0,80}$/i.test(p));
      const direct = await isAptDirectlyWritable();
      if (!direct && typeof onAptExec === "function") {
        emit(20, `正在通过 Root 宿主通道更新索引并安装：${pkgs.join(" ")}…`);
        assertNotAborted();
        const updated = await onAptExec({action: "update"});
        assertNotAborted();
        if (!updated?.ok) throw new Error(updated?.stderr || updated?.error || "APT 索引更新失败");
        const res = await onAptExec({action: "install", packages: pkgs});
        assertNotAborted();
        if (!res?.ok) throw new Error(res?.stderr || res?.error || "APT 安装失败");
      } else if (direct) {
        const aptEnv = {...env, DEBIAN_FRONTEND: "noninteractive"};
        emit(20, "正在刷新 Ubuntu APT 索引…");
        await runCommandStream("apt-get", [...aptDownloadArgs(dlNet), "update", "-qq"], {env: aptEnv, opKey, onLine: l => emit(35, "apt-get update…", l)});
        emit(45, `正在安装 ${pkgs.join(" ")}…`);
        await runCommandStream("apt-get", [...aptDownloadArgs(dlNet), "install", "-y", "--no-install-recommends", ...pkgs], {env: aptEnv, opKey, onLine: l => emit(80, "安装系统构建套件…", l)});
      } else {
        throw new Error("当前免 Root 运行模式无法写入系统 APT 目录；如需免 Root 编译 C/C++，请安装 Zig（自带 zig cc / zig c++）。");
      }
      emit(100, "C/C++ 构建套件安装完成");
      invalidateToolchainCache(home);
      return {ok: true, id, version: "apt", status: await listToolchains(home, {hasHostAptBridge: typeof onAptExec === "function", baseEnv, refresh: true})};
    }

    emit(5, `正在解析 ${spec.name} 版本信息…`);
    const dl = await resolveVersionDownload({home, id, version, dlNet, env, signal: abortController.signal});
    const resolvedVer = assertSafeVersion(dl.version);
    const verDir = path.join(root, id, "versions", resolvedVer);
    const stageDir = path.join(root, id, `.stage-${resolvedVer}-${randomUUID().slice(0, 6)}`);

    // 需要 JVM 的 SDK 先前置检测 Java，避免白下载上百 MB 后无法执行
    if (spec.requiresJdk) {
      const java = await execFileAsync(env.JAVA_HOME ? path.join(env.JAVA_HOME, "bin", "java") : "java", ["-version"], {env, timeout: 6000}).catch(() => null);
      const major = Number(/version "(?:1\.)?(\d+)/.exec(java?.stderr || java?.stdout || "")?.[1] || 0);
      const required = id === "android-sdk" || (id === "gradle" && Number(resolvedVer.split(".")[0]) >= 9) ? 17 : 8;
      if (major < required) {
        throw new Error(`${spec.name} 需要 Java ${required}+，请先在工具链中心安装并启用兼容的 OpenJDK。`);
      }
    }

    // Zig 安装前先预检 xz / python3，避免白下 48MB（零 which 子进程）
    if (id === "zig") {
      const hasXz = Boolean(resolveExecutableInPath("xz", env));
      const hasPy = Boolean(resolveExecutableInPath("python3", env));
      if (!hasXz && !hasPy) {
        throw new Error("解压 Zig (.tar.xz) 需要 xz 或 python3。请先在「系统包」安装 xz-utils，或先安装 Python。");
      }
    }
    if ((dl.filename && dl.filename.endsWith(".zip")) || id === "android-sdk") {
      if (!resolveExecutableInPath("unzip", env)) {
        throw new Error("解压该安装包 (.zip) 需要 unzip 工具，请先在「系统包」安装 unzip。");
      }
    }
    assertNotAborted();

    if (id === "android-sdk") {
      const sdkHome = detectAndroidSdkHome(home, env);
      const extras = Array.isArray(extraTargets) ? extraTargets : [];
      const packageIds = ["cmdline-tools;latest", `platforms;${resolvedVer}`,
        ...extras.filter(c => c !== "arm64-aapt2").map(c => c === "build-tools" ? `build-tools;${dl.buildToolsVersion}` : c)];
      const packages = await resolveAndroidPackages({home, ids: packageIds, dlNet, env, signal: abortController.signal});
      await fs.mkdir(sdkHome, {recursive: true});
      for (const [i, pkg] of packages.entries()) {
        const target = path.join(sdkHome, ...pkg.id.split(";"));
        const stage = path.join(sdkHome, `.stage-${randomUUID()}`), archive = stage + ".zip";
        emit(15 + i * 18, `正在下载并校验 Android ${pkg.id}…`);
        try {
          await download(pkg.url, archive);
          await verifyArchive(archive, pkg, network);
          await fs.mkdir(stage, {recursive: true});
          await runCommandStream("unzip", ["-oq", archive, "-d", stage], {env, opKey});
          const entries = await fs.readdir(stage);
          const source = entries.length === 1 && (await fs.stat(path.join(stage, entries[0]))).isDirectory() ? path.join(stage, entries[0]) : stage;
          if (pkg.id.startsWith("platforms;") && !fss.existsSync(path.join(source, "android.jar"))) throw new Error("Android Platform 缺少 android.jar");
          if (pkg.id === "cmdline-tools;latest") {
            const managerVersion = await runCommandStream(path.join(source, "bin", "sdkmanager"), [`--sdk_root=${sdkHome}`, "--version"], {env, opKey, timeoutMs: 30_000});
            if (!/^\d+(?:\.\d+)*/m.test(managerVersion)) throw new Error("SDK Manager 无法在当前架构运行");
          }
          assertNotAborted();
          await replaceDirectory(source, target);
          if (pkg.licenseId && pkg.licenseHash) {
            await fs.mkdir(path.join(sdkHome, "licenses"), {recursive: true});
            const licenseFile = path.join(sdkHome, "licenses", pkg.licenseId);
            const previous = await fs.readFile(licenseFile, "utf8").catch(() => "");
            if (!previous.split(/\s+/).includes(pkg.licenseHash)) await fs.appendFile(licenseFile, "\n" + pkg.licenseHash + "\n");
          }
        } finally {
          await fs.rm(archive, {force: true});
          await fs.rm(stage, {recursive: true, force: true});
        }
      }
      if (process.arch === "arm64") {
        emit(82, "正在安装并验证 ARM64 原生 Android 构建工具…");
        const nativeDir = path.join(sdkHome, "arm64-tools");
        await fs.mkdir(nativeDir, {recursive: true});
        const hashes = {
          aapt2: "4c26df03aaffd2878b5e57390b6a7b889583e804cfa62b35c3ed179ba6d5954a",
          aidl: "ce85d4284d8169010c62ff0abf5dddcd15eccdbdf3e3600e9faf92d4f212d440",
          zipalign: "3a3a5417db4c0d0851dedfa051ff725988f9e282972d02a8adb40b6f253e4b93",
        };
        for (const [name, hash] of Object.entries(hashes)) {
          const temp = path.join(nativeDir, `.${name}-${randomUUID()}`);
          try {
            await download(`https://github.com/Commit451/android-arm-build-tools/releases/download/platform-tools-36.1.0/${name}`, temp);
            await verifyArchive(temp, {sha256: hash}, network);
            await fs.chmod(temp, 0o755);
            if (name === "aapt2") await runCommandStream(temp, ["version"], {env, opKey, timeoutMs: 10_000});
            else {
              const probe = await execFileAsync(temp, ["--help"], {env, timeout: 10_000}).catch(e => e);
              if (!probe.stdout && !probe.stderr || /error while loading shared libraries|Exec format error/.test(probe.stderr || "")) throw new Error(`ARM64 ${name} 无法在本机执行`);
            }
            await fs.rename(temp, path.join(nativeDir, name));
            for (const pkg of packages.filter(p => p.id.startsWith("build-tools;"))) {
              const target = path.join(sdkHome, ...pkg.id.split(";"), name);
              await fs.copyFile(path.join(nativeDir, name), target);
              await fs.chmod(target, 0o755);
            }
          } finally { await fs.rm(temp, {force: true}); }
        }
        // AGP otherwise downloads an x86_64 Maven aapt2, even with a repaired SDK.
        const gradleDir = env.GRADLE_USER_HOME || path.join(home, ".gradle");
        await fs.mkdir(gradleDir, {recursive: true});
        const props = path.join(gradleDir, "gradle.properties");
        const old = await fs.readFile(props, "utf8").catch(() => "");
        const override = `android.aapt2FromMavenOverride=${path.join(nativeDir, "aapt2").replace(/\\/g, "\\\\")}`;
        await fs.writeFile(props, old.replace(/^android\.aapt2FromMavenOverride=.*(?:\n|$)/gm, "").trimEnd() + "\n" + override + "\n");
      }
      if (setDefault) {
        const st = await readJsonSafe(statePath(home), {active: {}});
        st.active = {...(st.active || {}), "android-sdk": resolvedVer};
        await writeJsonAtomic(statePath(home), st);
      }
    } else if (id === "rust") {
      const rustDir = path.join(root, "rust");
      const cargoHome = path.join(rustDir, "cargo");
      const rustupHome = path.join(rustDir, "rustup");
      await fs.mkdir(rustDir, {recursive: true});
      const rustEnv = {
        ...env, CARGO_HOME: cargoHome, RUSTUP_HOME: rustupHome, RUSTUP_PERMIT_COPY_RENAME: "1",
        RUSTUP_DIST_SERVER: mirrorCfg.rustupDistServer || env.RUSTUP_DIST_SERVER || "https://static.rust-lang.org",
        RUSTUP_UPDATE_ROOT: mirrorCfg.rustupUpdateRoot || env.RUSTUP_UPDATE_ROOT || "https://static.rust-lang.org/rustup",
      };
      const rustupBin = path.join(cargoHome, "bin", "rustup");
      if (!fss.existsSync(rustupBin)) {
        const initDir = path.join(rustDir, `.bootstrap-${randomUUID()}`);
        await fs.mkdir(initDir);
        const init = path.join(initDir, "rustup-init");
        const url = `${rustEnv.RUSTUP_UPDATE_ROOT}/dist/${gnuArch}-unknown-linux-gnu/rustup-init`;
        emit(18, "正在初始化 rustup 管理器…");
        try {
          await download(url, init);
          await verifyArchive(init, {checksumUrl: url + ".sha256"}, network);
          await fs.chmod(init, 0o755);
          await runCommandStream(init, ["-y", "--no-modify-path", "--profile", "minimal", "--default-toolchain", "none"], {env: rustEnv, opKey});
        } finally { await fs.rm(initDir, {recursive: true, force: true}); }
      }
      emit(35, `正在通过 rustup 安装 Rust ${resolvedVer}…`);
      await runCommandStream(rustupBin, ["toolchain", "install", resolvedVer, "--profile", "minimal"], {
        env: rustEnv, opKey, onLine: l => emit(70, `安装 Rust ${resolvedVer}…`, l),
      });
      await runCommandStream(rustupBin, ["run", resolvedVer, "rustc", "--version"], {env: rustEnv, opKey});
      if (setDefault) await runCommandStream(rustupBin, ["default", resolvedVer], {env: rustEnv, opKey});
      if (Array.isArray(extraTargets) && extraTargets.length > 0) {
        const cleanTargets = extraTargets.filter(t => /^[a-z0-9_-]+$/i.test(t));
        if (cleanTargets.length) {
          emit(85, `追加交叉编译目标：${cleanTargets.join(", ")}…`);
          await runCommandStream(rustupBin, ["target", "add", "--toolchain", resolvedVer, ...cleanTargets], {env: rustEnv, opKey});
        }
      }
    } else if (id === "python") {
      const pyDir = path.join(root, "python");
      const pyBin = path.join(pyDir, "bin");
      await fs.mkdir(pyBin, {recursive: true});
      const uvBin = path.join(pyBin, "uv");
      if (!fss.existsSync(uvBin)) {
        const uvUrl = githubDownloadUrl(`https://github.com/astral-sh/uv/releases/latest/download/uv-${gnuArch}-unknown-linux-gnu.tar.gz`, dlNet);
        const tmp = path.join(pyDir, `uv-${randomUUID().slice(0, 6)}.tar.gz.part`);
        emit(20, `正在下载 uv (${gnuArch})…`);
        try {
          await download(uvUrl, tmp);
          await verifyArchive(tmp, {checksumUrl: uvUrl + ".sha256"}, network);
          await fs.mkdir(stageDir, {recursive: true});
          await runCommandStream("tar", ["-xzf", tmp, "-C", stageDir], {env, opKey});
          const sub = (await fs.readdir(stageDir))[0];
          for (const b of ["uv", "uvx"]) {
            if (fss.existsSync(path.join(stageDir, sub, b))) {
              await fs.copyFile(path.join(stageDir, sub, b), path.join(pyBin, b));
              await fs.chmod(path.join(pyBin, b), 0o755);
            }
          }
        } finally {
          await fs.rm(tmp, {force: true}).catch(() => {});
          await fs.rm(stageDir, {recursive: true, force: true}).catch(() => {});
        }
      }
      emit(55, `正在通过 uv 安装独立便携 Python ${resolvedVer}…`);
      const pyEnv = {...env, UV_PYTHON_INSTALL_DIR: path.join(pyDir, "pythons"), UV_PYTHON_BIN_DIR: pyBin, ...(dlNet.githubMirrorPrefix ? {UV_PYTHON_INSTALL_MIRROR: `${dlNet.githubMirrorPrefix}/https://github.com/astral-sh/python-build-standalone/releases/download`} : {})};
      await runCommandStream(uvBin, ["python", "install", resolvedVer], {env: pyEnv, opKey, onLine: l => emit(80, `安装 Python ${resolvedVer}…`, l)});
      if (setDefault) await switchPythonActive(home, resolvedVer, pyEnv);
    } else if (id === "pnpm") {
      emit(25, `正在安装 pnpm@${resolvedVer}…`);
      await fs.mkdir(stageDir, {recursive: true});
      const npmCmd = "npm";
      try {
        await runCommandStream(npmCmd, ["install", "-g", "--engine-strict", `pnpm@${resolvedVer}`, "--prefix", stageDir], {env, opKey, onLine: l => emit(65, `安装 pnpm@${resolvedVer}…`, l)});
        await execFileAsync(path.join(stageDir, "bin", "pnpm"), ["--version"], {env, timeout: 8000});
        await fs.mkdir(path.dirname(verDir), {recursive: true});
        await replaceDirectory(stageDir, verDir);
        if (setDefault) await setActiveSymlink(home, id, resolvedVer, env);
      } finally { await fs.rm(stageDir, {recursive: true, force: true}).catch(() => {}); }
    } else {
      // go / zig / node / java / bun / gradle / kotlin / maven / dotnet / dart / wasi-sdk 统一版本化归档安装流水线
      const tmpArchive = path.join(root, id, `${path.basename(dl.filename || resolvedVer)}.${randomUUID().slice(0, 6)}.part`);
      await fs.mkdir(path.dirname(tmpArchive), {recursive: true});
      emit(20, `正在下载 ${spec.name} ${resolvedVer}…`);
      try {
        await download(dl.url, tmpArchive, l => emit(45, `下载 ${spec.name} ${resolvedVer}…`, l));
        assertNotAborted();
        emit(68, "正在校验安装包…");
        await verifyArchive(tmpArchive, dl, network);
        assertNotAborted();
        emit(78, `正在解压 ${spec.name} ${resolvedVer}…`);
        await fs.mkdir(stageDir, {recursive: true});
        if (dl.filename.endsWith(".tar.xz")) {
          await extractTarXz(tmpArchive, stageDir, env, opKey);
        } else if (dl.filename.endsWith(".zip")) {
          await runCommandStream("unzip", ["-oq", tmpArchive, "-d", stageDir], {env, opKey});
        } else {
          await runCommandStream("tar", ["-xzf", tmpArchive, "-C", stageDir], {env, opKey});
        }
        assertNotAborted();
        const entries = await fs.readdir(stageDir);
        const extractedRoot = entries.length === 1 && fss.statSync(path.join(stageDir, entries[0])).isDirectory()
          ? path.join(stageDir, entries[0]) : stageDir;

        if (id === "bun") {
          emit(88, `正在验证 Bun ${resolvedVer} 可执行性…`);
          const bunStageRoot = path.join(root, id, `.bun-stage-${resolvedVer}-${randomUUID().slice(0, 6)}`);
          const bunBinDir = path.join(bunStageRoot, "bin");
          try {
            await fs.mkdir(bunBinDir, {recursive: true});
            await fs.copyFile(path.join(extractedRoot, "bun"), path.join(bunBinDir, "bun"));
            await fs.chmod(path.join(bunBinDir, "bun"), 0o755);
            await fs.symlink("bun", path.join(bunBinDir, "bunx"));
            await execFileAsync(path.join(bunBinDir, "bun"), ["--version"], {env: {...env, BUN_INSTALL: bunStageRoot}, timeout: 10_000});
            assertNotAborted();
            await fs.mkdir(path.dirname(verDir), {recursive: true});
            await replaceDirectory(bunStageRoot, verDir);
          } finally {
            await fs.rm(bunStageRoot, {recursive: true, force: true}).catch(() => {});
          }
        } else {
          // 切换前冒烟自检：使用隔离的新版本环境变量，确保探测的是刚解包的版本而非旧 current
          emit(88, `正在验证 ${spec.name} ${resolvedVer} 可执行性…`);
          if (id === "node") {
            const tools = env.SOLBRAID_INSTALL_TOOLS || "/opt/galiais-install-tools/current";
            const libs = "'" + (tools + "/node-libs").replace(/'/g, "'\\''") + "'";
            await fs.mkdir(path.join(extractedRoot, "shims"), {recursive: true});
            await fs.writeFile(path.join(extractedRoot, "shims", "node"),
              '#!/bin/sh\nroot=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)\n' +
              'export LD_LIBRARY_PATH=' + libs + '${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}\nexec "$root/bin/node" "$@"\n', {mode: 0o755});
          }
          if (id === "dotnet") {
            // A pristine Ubuntu base has no ICU. Isolate the bundled runtime libraries
            // to dotnet and its children instead of changing every agent's loader path.
            const tools = env.SOLBRAID_INSTALL_TOOLS || "/opt/galiais-install-tools/current";
            const triplet = process.arch === "arm64" ? "aarch64-linux-gnu" : "x86_64-linux-gnu";
            const quote = text => "'" + text.replace(/'/g, "'\\''") + "'";
            await fs.mkdir(path.join(extractedRoot, "bin"), {recursive: true});
            await fs.writeFile(path.join(extractedRoot, "bin", "dotnet"),
              '#!/bin/sh\nroot=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)\n' +
              'export LD_LIBRARY_PATH=' + quote(tools + "/usr/lib/" + triplet + ":" + tools + "/lib/" + triplet) + '${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}\nexec "$root/dotnet" "$@"\n', {mode: 0o755});
          }
          await validateToolchainRoot(spec, extractedRoot, env);
          assertNotAborted();
          await replaceDirectory(extractedRoot, verDir);
        }
        if (setDefault) await setActiveSymlink(home, id, resolvedVer, env);
      } finally {
        await fs.rm(tmpArchive, {force: true}).catch(() => {});
        await fs.rm(stageDir, {recursive: true, force: true}).catch(() => {});
      }
    }

    assertNotAborted();
    emit(95, "正在更新全局工具链环境投影…");
    await writeToolchainProfile(home, baseEnv);
    invalidateToolchainCache(home);
    const status = await listToolchains(home, {hasHostAptBridge: typeof onAptExec === "function", baseEnv, refresh: true});
    if (setDefault && !status.toolchains.find(t => t.id === id)?.installed) {
      throw new Error(`${spec.name} 已解包，但启用后运行验证失败，请检查 Java 或运行库依赖`);
    }
    assertNotAborted();
    emit(100, `${spec.name} ${resolvedVer} 安装完成`);
    return {ok: true, id, version: resolvedVer, status};
  } catch (error) {
    onProgress({id, stage: "error", percent: 0, message: redactNetworkText(error.message || error)});
    throw error;
  } finally {
    if (activeOps.get(opKey)?.token === opToken) activeOps.delete(opKey);
  }
}

async function switchPythonActive(home, version, env) {
  const pyDir = path.join(toolchainsRoot(home), "python");
  const uvBin = path.join(pyDir, "bin", "uv");
  const pyEnv = {...env, UV_PYTHON_INSTALL_DIR: path.join(pyDir, "pythons")};
  const {stdout} = await execFileAsync(uvBin, ["python", "find", "--managed-python", "--no-project", version], {env: pyEnv, timeout: 10_000});
  const pyPath = stdout.trim();
  if (!pyPath || !fss.existsSync(pyPath)) throw new Error(`未找到已安装的 Python ${version}`);
  const checked = await execFileAsync(pyPath, ["--version"], {env: pyEnv, timeout: 10_000});
  const actualVersion = /Python (\d+\.\d+\.\d+)/.exec(checked.stdout || checked.stderr)?.[1];
  if (!actualVersion) throw new Error("无法验证所选 Python 版本");
  for (const name of ["python3", "python"]) {
    const target = path.join(pyDir, "bin", name), temp = `${target}.${randomUUID()}.tmp`;
    await fs.symlink(pyPath, temp);
    await fs.rename(temp, target);
  }
  const st = await readJsonSafe(statePath(home), {active: {}});
  st.active = {...(st.active || {}), python: actualVersion};
  await writeJsonAtomic(statePath(home), st);
}

/** 秒级切换已安装的多版本工具链默认激活版本（原子切换 current 软链）。 */
export async function useToolchainVersion(options = {}) {
  return withToolchainOperation(options.id, () => useVersion(options));
}

export async function withToolchainOperation(id, task) {
  if (activeOps.size) throw new Error("工具链中心已有任务正在执行，请等待完成或先终止当前任务");
  const op = {token: randomUUID(), abortController: new AbortController(), child: null, startedAt: Date.now(), id};
  activeOps.set(id, op);
  try { return await task(id, op.abortController.signal); }
  finally { if (activeOps.get(id) === op) activeOps.delete(id); }
}

export {runCommandStream as runToolchainCommand};

async function useVersion({home, id, version, hasHostAptBridge = false, baseEnv = process.env} = {}) {
  const spec = TOOLCHAIN_CATALOG.find(t => t.id === id);
  if (!spec) throw new Error(`未知工具链：${id}`);
  const ver = assertSafeVersion(version);
  const {env: tcEnv} = buildManagedToolchainEnv(home, baseEnv, await readJsonSafe(mirrorMetaPath(home), {}));
  const env = {...baseEnv, ...tcEnv};
  if (id === "android-sdk") {
    const sdkHome = detectAndroidSdkHome(home, env);
    if (!/^android-\d+$/.test(ver) || !fss.existsSync(path.join(sdkHome, "platforms", ver, "android.jar"))) {
      throw new Error(`未在 ${sdkHome}/platforms 中找到 ${ver}`);
    }
    const st = await readJsonSafe(statePath(home), {active: {}});
    st.active = {...(st.active || {}), "android-sdk": ver};
    await writeJsonAtomic(statePath(home), st);
  } else if (id === "rust") {
    const rustupBin = path.join(toolchainsRoot(home), "rust", "cargo", "bin", "rustup");
    await execFileAsync(rustupBin, ["default", ver], {env, timeout: 15_000});
  } else if (id === "python") {
    await switchPythonActive(home, ver, env);
  } else {
    await setActiveSymlink(home, id, ver, env);
  }
  await writeToolchainProfile(home, baseEnv);
  invalidateToolchainCache(home);
  return {ok: true, id, version: ver, activeVersion: ver, status: await listToolchains(home, {hasHostAptBridge, baseEnv, refresh: true})};
}

/** 卸载单个指定版本，或卸载该工具链全部托管版本。 */
export async function uninstallToolchain(options = {}) {
  return withToolchainOperation(options.id, () => uninstallVersion(options));
}

async function uninstallVersion({home, id, version = "", hasHostAptBridge = false, baseEnv = process.env} = {}) {
  const spec = TOOLCHAIN_CATALOG.find(t => t.id === id);
  if (!spec || id === "cpp-apt") throw new Error(`工具链 ${id} 不支持托管卸载`);
  const root = toolchainsRoot(home);
  const {env: tcEnv} = buildManagedToolchainEnv(home, baseEnv, await readJsonSafe(mirrorMetaPath(home), {}));
  const env = {...baseEnv, ...tcEnv};

  if (version) {
    const ver = assertSafeVersion(version);
    if (id === "android-sdk") {
      const sdkHome = detectAndroidSdkHome(home, env);
      if (!/^android-\d+$/.test(ver)) throw new Error("无效的 Android API 版本");
      await fs.rm(path.join(sdkHome, "platforms", ver), {recursive: true, force: true});
    } else if (id === "rust") {
      const rustupBin = path.join(root, "rust", "cargo", "bin", "rustup");
      await execFileAsync(rustupBin, ["toolchain", "uninstall", ver], {env, timeout: 30_000});
    } else if (id === "python") {
      const uvBin = path.join(root, "python", "bin", "uv");
      const pyEnv = {...env, UV_PYTHON_INSTALL_DIR: path.join(root, "python", "pythons")};
      await execFileAsync(uvBin, ["python", "uninstall", ver], {env: pyEnv, timeout: 30_000});
      const st = await readJsonSafe(statePath(home), {active: {}});
      const {versions: remPy} = await listInstalledVersionsFor(home, "python", pyEnv);
      if (st.active?.python === ver || !fss.existsSync(path.join(root, "python", "bin", "python3"))) {
        if (remPy.length > 0) {
          await switchPythonActive(home, remPy[0], pyEnv).catch(() => {});
        } else {
          await fs.rm(path.join(root, "python", "bin", "python3"), {force: true}).catch(() => {});
          await fs.rm(path.join(root, "python", "bin", "python"), {force: true}).catch(() => {});
          if (st.active) delete st.active.python;
          await writeJsonAtomic(statePath(home), st);
        }
      }
    } else {
      await fs.rm(path.join(root, id, "versions", ver), {recursive: true, force: true});
      const curLink = path.join(root, id, "current");
      // 直接使用 readlink 而非 existsSync：目标刚被删除后 current 为悬空软链，existsSync 会误判为 false
      const linkedTarget = await fs.readlink(curLink).catch(() => "");
      if (linkedTarget && path.basename(linkedTarget) === ver) {
        await fs.rm(curLink, {force: true});
        const remaining = await fs.readdir(path.join(root, id, "versions")).catch(() => []);
        if (remaining.length > 0) {
          remaining.sort((a, b) => b.localeCompare(a, undefined, {numeric: true}));
          for (const candidate of remaining) {
            try { await setActiveSymlink(home, id, candidate, env); break; } catch {}
          }
        }
      }
    }
  } else {
    if (id === "android-sdk") throw new Error("请指定要移除的 Android SDK API 版本（如 android-35），避免误删整个 android-sdk 目录");
    await fs.rm(path.join(root, id), {recursive: true, force: true});
    if (id === "java") await fs.rm(path.join(root, "jdk"), {recursive: true, force: true});
  }
  await writeToolchainProfile(home, baseEnv);
  invalidateToolchainCache(home);
  return {ok: true, id, version, status: await listToolchains(home, {hasHostAptBridge, baseEnv, refresh: true})};
}

export async function applyMirrorPreset(options = {}) {
  return withToolchainOperation("mirrors", () => setMirrorPreset(options));
}

async function setMirrorPreset({home, preset = "cn"} = {}) {
  const p = MIRROR_PRESETS[preset];
  if (!p) throw new Error(`不支持的镜像预设：${preset}`);
  const curNet = await readDownloadNetwork(home);
  await saveDownloadNetwork({...curNet, npmRegistry: p.npmRegistry, pypiIndexUrl: p.pypiIndexUrl}, home);
  await writeJsonAtomic(mirrorMetaPath(home), {preset: p.id, goProxy: p.goProxy, rustupDistServer: p.rustupDistServer, rustupUpdateRoot: p.rustupUpdateRoot});
  await fs.rm(path.join(toolchainsRoot(home), "version-cache"), {recursive: true, force: true}).catch(() => {});
  await writeToolchainProfile(home);
  invalidateToolchainCache(home);
  return {ok: true, preset: p.id, label: p.label};
}

export async function getCacheStats(home) {
  const buckets = [
    {id: "npm", label: "npm 缓存", path: path.join(home, ".npm")},
    {id: "pnpm", label: "pnpm 存储", path: path.join(home, ".local", "share", "pnpm")},
    {id: "go", label: "Go 编译/模块缓存", path: path.join(home, ".cache", "go-build")},
    {id: "cu-go", label: "跨端编译 Go 缓存", path: path.join(home, ".galiais", "computer-use", "go-cache")},
    {id: "cargo", label: "Cargo 索引缓存", path: path.join(toolchainsRoot(home), "rust", "cargo", "registry", "cache")},
    {id: "uv", label: "uv 缓存", path: path.join(home, ".cache", "uv")},
    {id: "pip", label: "pip 缓存", path: path.join(home, ".cache", "pip")},
    {id: "gradle", label: "Gradle 缓存", path: path.join(home, ".gradle", "caches")},
    {id: "maven", label: "Maven 本地仓库", path: path.join(home, ".m2", "repository")},
    {id: "dart", label: "Dart Pub 缓存", path: path.join(home, ".pub-cache")},
    {id: "nuget", label: ".NET NuGet 缓存", path: path.join(home, ".nuget", "packages")},
    {id: "apt", label: "APT 下载包缓存", path: "/var/cache/apt/archives"},
  ];
  const entries = [];
  let totalBytes = 0;
  for (const b of buckets) {
    const bytes = await dirSizeBytes(b.path, 4);
    totalBytes += bytes;
    entries.push({...b, bytes});
  }
  return {ok: true, totalBytes, entries};
}

export async function cleanCaches(options = {}) {
  return withToolchainOperation("cache", () => cleanSelectedCaches(options));
}

async function cleanSelectedCaches({home, ids = [], onAptExec = null} = {}) {
  const stats = await getCacheStats(home);
  const selected = ids.length ? stats.entries.filter(e => ids.includes(e.id)) : stats.entries.filter(e => e.id !== "gradle");
  let freedBytes = 0;
  for (const e of selected) {
    if (e.bytes <= 0) continue;
    try {
      if (e.id === "apt") {
        if (await isAptDirectlyWritable()) await execFileAsync("apt-get", ["clean"], {timeout: 20_000}).catch(() => {});
        else if (typeof onAptExec === "function") await onAptExec({action: "clean"}).catch(() => {});
      } else {
        await fs.rm(e.path, {recursive: true, force: true});
      }
      const afterBytes = await dirSizeBytes(e.path, 4);
      freedBytes += Math.max(0, e.bytes - afterBytes);
    } catch {}
  }
  return {ok: true, freedBytes, after: await getCacheStats(home)};
}

export {fetchAvailableVersions};
