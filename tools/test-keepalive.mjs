#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import net from "node:net";
import {spawn, execFileSync} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

function sleep(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

async function waitFor(fn, timeoutMs = 6000, label = "condition") {
  const deadline = Date.now() + timeoutMs;
  let lastErr = null;
  while (Date.now() < deadline) {
    try {
      const val = await fn();
      if (val) return val;
    } catch (e) {
      lastErr = e;
    }
    await sleep(40);
  }
  throw new Error(`Timed out waiting for ${label}${lastErr ? `: ${lastErr.message}` : ""}`);
}

function testShellAndManifestContracts() {
  // 1. Shell POSIX syntax checks
  execFileSync("sh", ["-n", path.join(ROOT, "runtime", "chroot-keepalive.sh")], {stdio: "pipe"});
  execFileSync("sh", ["-n", path.join(ROOT, "runtime", "run-linux.sh")], {stdio: "pipe"});

  // 2. components.json must register chroot-keepalive.sh
  const manifest = JSON.parse(fs.readFileSync(path.join(ROOT, "runtime", "components.json"), "utf8"));
  assert.ok(manifest.runtimeFiles.includes("chroot-keepalive.sh"), "chroot-keepalive.sh must be listed in runtime/components.json");

  // 3. chroot-keepalive.sh must be pure POSIX without awk dependency and use event-driven FIFO read
  const keepaliveSrc = fs.readFileSync(path.join(ROOT, "runtime", "chroot-keepalive.sh"), "utf8");
  assert.ok(!/\bawk\b/.test(keepaliveSrc), "chroot-keepalive.sh must not depend on awk (missing on stock Android Toybox)");
  assert.ok(keepaliveSrc.includes("guard.ctl"), "chroot-keepalive.sh must use guard.ctl FIFO");
  assert.ok(keepaliveSrc.includes("/sys/power/wake_lock") && keepaliveSrc.includes("/sys/power/wake_unlock"), "chroot-keepalive.sh must manage kernel wake_lock/wake_unlock");
  assert.ok(keepaliveSrc.includes("oom_score_adj"), "chroot-keepalive.sh must harden oom_score_adj");
  assert.ok(keepaliveSrc.includes("verify_zero_brick_invariants"), "chroot-keepalive.sh must enforce zero-brick sandbox path invariants");
  assert.ok(keepaliveSrc.includes("resolve_safe_daemon_oom_score"), "chroot-keepalive.sh must enforce MemAvailable low-memory watermark");
  assert.ok(keepaliveSrc.includes("harden_android_app_process") && keepaliveSrc.includes("-700"), "chroot-keepalive.sh must elevate Android host process to SYSTEM_SERVICE (-700)");
  assert.ok(keepaliveSrc.includes("--disable-system-hardening") && keepaliveSrc.includes("disable_system_hardening"), "chroot-keepalive.sh must support toggling off and reverting system-service hardening");
  assert.ok(keepaliveSrc.includes("persist.sys.safemode") && keepaliveSrc.includes("boot_circuit_file"), "chroot-keepalive.sh boot script must check Safe Mode and 2-strike bootloop circuit breaker");
  assert.ok(keepaliveSrc.includes('com.galiais.agent.START_RUNTIME'), "chroot-keepalive.sh must revive VmRuntimeService with exact START_RUNTIME action");
  assert.ok(!keepaliveSrc.includes('com.galiais.agent.action.START'), "chroot-keepalive.sh must not use invalid action.START");
  assert.ok(keepaliveSrc.includes('-f 0x00000020'), "chroot-keepalive.sh must include FLAG_INCLUDE_STOPPED_PACKAGES when reviving service");
  assert.ok(keepaliveSrc.includes('CLIENT_DETACHED') && keepaliveSrc.includes('tempwhitelist'), "chroot-keepalive.sh must handle idle CLIENT_DETACHED revive with tempwhitelist");
  assert.ok(keepaliveSrc.includes('guard_ver_file') && keepaliveSrc.includes('script_fingerprint'), "chroot-keepalive.sh must auto-restart stale guard-loop after APK update");
  assert.ok(keepaliveSrc.includes('stop_guard_process_only'), "chroot-keepalive.sh must separate internal guard restart from explicit stop_power_guard");
  assert.ok(keepaliveSrc.includes('modules_update_dir') && keepaliveSrc.includes('chmod 755 "$stage/system/priv-app/Solbraid/lib/"*/*.so') && keepaliveSrc.includes('u:object_r:system_file:s0'), "chroot-keepalive.sh must stage live updates into modules_update, preserve 0755 on native .so, and restore SELinux labels");
  assert.ok(keepaliveSrc.includes('runtime-target.state'), "chroot-keepalive.sh must respect explicit runtime-target.state before reviving VmRuntimeService");
  assert.ok(!keepaliveSrc.includes('/dev/cpuctl/top-app/cgroup.procs'), "chroot-keepalive.sh must never force background daemons into top-app cpuctl boost group");
  assert.ok(keepaliveSrc.includes('/dev/cpuset/system-background/cgroup.procs') && keepaliveSrc.includes('demote_build_daemons'), "chroot-keepalive.sh must pin background daemons to efficiency cpuset and demote build daemons");
  assert.ok(keepaliveSrc.includes('wl_ns=$((wl_sec * 1000000000))') && keepaliveSrc.includes('v2_has_cpu_controllers'), "chroot-keepalive.sh must use bounded kernel wakelock timeouts and cgroup v2 controller detection");
  assert.ok(!keepaliveSrc.includes('IFS= read -r _kids < "$ch_f" 2>/dev/null || continue'), "chroot-keepalive.sh must not skip no-LF /proc/*/children files via `read || continue`");

  // 3b. Behavioral POSIX sh test: reading a /proc/<pid>/task/<tid>/children file with NO trailing newline must not drop PIDs
  const noLfOut = execFileSync("sh", ["-c", `
    tmpf=$(mktemp)
    trap 'rm -f "$tmpf"' EXIT
    printf '101 202 303' > "$tmpf"
    _kids=""
    IFS= read -r _kids < "$tmpf" 2>/dev/null || true
    printf '%s' "$_kids"
  `], {encoding: "utf8"});
  assert.equal(noLfOut, "101 202 303", "POSIX sh read pattern must retain PIDs from no-trailing-LF children files");

  // 3c. guest-mux.mjs must enforce bounded backpressure and propagate appForeground
  const muxSrc = fs.readFileSync(path.join(ROOT, "runtime", "guest-mux.mjs"), "utf8");
  assert.ok(muxSrc.includes("MAX_CLIENT_WRITE_BYTES") && muxSrc.includes("resumeChildStdout") && muxSrc.includes("appForeground"), "guest-mux.mjs must enforce socket/stdin backpressure and propagate appForeground");

  // 4. acp-driver.mjs and claude-host.mjs must notify guard.ctl with HARDEN when spawning Level-2 worker processes
  const acpDriverSrc = fs.readFileSync(path.join(ROOT, "runtime", "acp-driver.mjs"), "utf8");
  assert.ok(acpDriverSrc.includes("HARDEN ${child.pid}"), "acp-driver.mjs must notify guard.ctl on child spawn");
  const claudeHostFull = fs.readFileSync(path.join(ROOT, "runtime", "claude-host.mjs"), "utf8");
  assert.ok(claudeHostFull.includes("notifyPowerGuardHarden"), "claude-host.mjs must notify guard.ctl when starting Claude processes");

  // 4. agent-hub.mjs 0Hz idle invariants: no unconditional 1Hz disk polling; handles galiais/clientState & on-demand idle timer
  const hubSrc = fs.readFileSync(path.join(ROOT, "runtime", "agent-hub.mjs"), "utf8");
  assert.ok(!/setInterval\(\s*syncUsageNow\s*,\s*1000\s*\)/.test(hubSrc), "agent-hub.mjs must not poll disk at 1Hz unconditionally");
  assert.ok(hubSrc.includes("galiais/clientState") && hubSrc.includes("clientAppForeground"), "agent-hub.mjs must handle galiais/clientState including appForeground");
  assert.ok(hubSrc.includes("stopUsageWatchers"), "agent-hub.mjs must stop usage watchers when detached/screenOff");
  assert.ok(hubSrc.includes("ensureDriverIdleTimer"), "agent-hub.mjs must arm ACP idle hibernation timer only while drivers exist");

  // 5. claude-host.mjs and provider-gateway.mjs must handle/ignore id-less JSON-RPC notifications (galiais/clientState) without throwing Invalid RPC identity
  const claudeHostSrc = fs.readFileSync(path.join(ROOT, "runtime", "claude-host.mjs"), "utf8");
  assert.ok(claudeHostSrc.includes('packet.method === "galiais/clientState"'), "claude-host.mjs must handle galiais/clientState notification");
  assert.ok(claudeHostSrc.includes("if (packet.id === undefined) continue;"), "claude-host.mjs must ignore id-less notifications before handle(packet)");
  const gatewaySrc = fs.readFileSync(path.join(ROOT, "runtime", "provider-gateway.mjs"), "utf8");
  assert.ok(gatewaySrc.includes("if (packet.id === undefined) continue;"), "provider-gateway.mjs must ignore id-less notifications");
}

function connectMux(sockPath) {
  return new Promise((resolve, reject) => {
    const socket = net.createConnection(sockPath);
    const messages = [];
    const rl = createInterface({input: socket, crlfDelay: Infinity});
    rl.on("line", line => {
      if (!line.trim()) return;
      try { messages.push(JSON.parse(line)); } catch {}
    });
    socket.once("connect", () => resolve({
      socket,
      messages,
      send(obj) { socket.write(JSON.stringify(obj) + "\n"); },
      async waitForMsg(pred, label, timeoutMs = 5000) {
        return waitFor(() => messages.find(pred), timeoutMs, label);
      },
      close() {
        rl.close();
        socket.destroy();
      },
    }));
    socket.once("error", reject);
  });
}

async function testGuestMuxPowerGuardAndAutoHeal() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-keepalive-"));
  const muxDir = path.join(tmpDir, "mux");
  fs.mkdirSync(muxDir, {recursive: true});
  const guardFifo = path.join(muxDir, "guard.ctl");
  execFileSync("mkfifo", [guardFifo]);

  // Open FIFO RDWR with a POSIX sh reader (mirrors chroot-keepalive.sh's exact `exec 3<>"$fifo"` pattern)
  const guardReader = spawn("sh", ["-c", 'exec 3<>"$1"; while IFS= read -r line <&3; do printf "%s\\n" "$line"; done', "_", guardFifo], {
    stdio: ["ignore", "pipe", "pipe"],
  });
  const guardLines = [];
  const fifoRl = createInterface({input: guardReader.stdout, crlfDelay: Infinity});
  fifoRl.on("line", line => {
    if (line.trim()) guardLines.push(line.trim());
  });
  // Give the reader shell a brief moment to open fd 3 RDWR before daemon spawns
  await sleep(100);

  const stateLog = path.join(tmpDir, "backend-events.log");
  const mockBackend = path.join(tmpDir, "mock-backend.mjs");
  fs.writeFileSync(mockBackend, `
import fs from "node:fs";
import {createInterface} from "node:readline";

const logFile = process.env.TEST_BACKEND_LOG;
function record(entry) {
  fs.appendFileSync(logFile, JSON.stringify({pid: process.pid, ...entry}) + "\\n");
}
record({event: "boot"});
const rl = createInterface({input: process.stdin, crlfDelay: Infinity});
rl.on("line", line => {
  if (!line.trim()) return;
  let msg;
  try { msg = JSON.parse(line); } catch { return; }
  record({event: "rx", method: msg.method, params: msg.params, id: msg.id});
  if (msg.method === "initialize") {
    process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {ok: true, pid: process.pid}}) + "\\n");
  } else if (msg.method === "turn/start") {
    process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {started: true}}) + "\\n");
    process.stdout.write(JSON.stringify({method: "turn/started", params: {id: "t1"}}) + "\\n");
    setTimeout(() => {
      process.stdout.write(JSON.stringify({method: "turn/completed", params: {id: "t1", output: "done-offline"}}) + "\\n");
    }, 350);
  } else if (msg.method === "ping") {
    process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {pong: true, pid: process.pid}}) + "\\n");
  } else if (msg.method === "crash/now") {
    process.exit(42);
  }
});
`);

  const muxScript = path.join(ROOT, "runtime", "guest-mux.mjs");
  const env = {
    ...process.env,
    HOME: tmpDir,
    GALIAIS_MUX_DIR: muxDir,
    GALIAIS_MUX_TEST_SCRIPT: mockBackend,
    GALIAIS_MUX_TEST_CLIENT_STATE: "1",
    GALIAIS_MUX_TEST_AUTO_HEAL: "1",
    TEST_BACKEND_LOG: stateLog,
  };

  // Start daemon directly via --daemon mode
  const daemon = spawn(process.execPath, [muxScript, "--daemon", "test"], {
    env,
    stdio: ["ignore", "pipe", "pipe"],
  });
  let daemonStderr = "";
  daemon.stderr.on("data", d => { daemonStderr += d.toString(); });

  const sockPath = path.join(muxDir, "test.sock");
  let c1 = null;
  let c2 = null;
  let c3 = null;
  try {
    await waitFor(() => fs.existsSync(sockPath), 5000, "mux socket");

    // Verify HARDEN notifications sent to guard.ctl for daemon and child
    await waitFor(() => guardLines.filter(l => l.startsWith("HARDEN ")).length >= 2, 4000, "HARDEN guard notifications");

    // 1. Connect client 1 and initialize with keepAlive=true
    c1 = await connectMux(sockPath);
    c1.send({jsonrpc: "2.0", id: 1, method: "initialize", params: {galiaisKeepAlive: true}});
    const initRes = await c1.waitForMsg(m => m.id === 1, "initialize response");
    const firstChildPid = initRes.result.pid;
    assert.ok(firstChildPid > 0);

    // 2. Push screenOff=true via galiais/powerState and verify backend received clientState
    c1.send({jsonrpc: "2.0", id: 2, method: "galiais/powerState", params: {screenOff: true, activeTurn: false}});
    const psRes = await c1.waitForMsg(m => m.id === 2, "powerState response");
    assert.equal(psRes.result.screenOff, true);
    assert.equal(psRes.result.guardLockActive, false, "must NOT hold kernel wakelock while idle");

    await waitFor(() => {
      if (!fs.existsSync(stateLog)) return false;
      const entries = fs.readFileSync(stateLog, "utf8").trim().split("\n").map(l => JSON.parse(l));
      return entries.some(e => e.method === "galiais/clientState" && e.params?.attached === true && e.params?.screenOff === true);
    }, 3000, "backend clientState attached+screenOff");

    // 3. Start a turn and immediately detach client 1 (simulating Android app killed / swiped away mid-turn)
    c1.send({jsonrpc: "2.0", id: 3, method: "turn/start", params: {}});
    await c1.waitForMsg(m => m.method === "turn/started", "turn/started");
    c1.close();
    c1 = null;

    // Verify backend notified attached=false AND guard.ctl received TURN_START
    await waitFor(() => guardLines.some(l => l.startsWith("TURN_START test ")), 3000, "guard TURN_START on detached turn");
    // Wait for detached turn to complete (~350ms) and verify guard.ctl immediately gets TURN_END
    await waitFor(() => guardLines.some(l => l === "TURN_END test"), 4000, "guard TURN_END after offline completion");

    // 4. Reattach client 2 -> must get cached initialize AND replayed offline turn/completed event
    c2 = await connectMux(sockPath);
    c2.send({jsonrpc: "2.0", id: 10, method: "initialize", params: {galiaisKeepAlive: true}});
    const init2 = await c2.waitForMsg(m => m.id === 10, "cached initialize response");
    assert.equal(init2.result.pid, firstChildPid);
    const replayed = await c2.waitForMsg(m => m.method === "turn/completed" && m.params?.output === "done-offline", "replayed offline turn/completed");
    assert.equal(replayed.params.id, "t1");

    // 5. Simulate backend crash while client detaches -> verify bounded auto-heal respawns child & queues galiais/daemonRecovered
    c2.send({jsonrpc: "2.0", id: 11, method: "crash/now", params: {}});
    c2.close();
    c2 = null;

    // Wait for second boot in backend log (1s first backoff)
    await waitFor(() => {
      const entries = fs.readFileSync(stateLog, "utf8").trim().split("\n").map(l => JSON.parse(l));
      return entries.some(e => e.event === "boot" && e.pid !== firstChildPid);
    }, 5000, "auto-healed backend respawn");

    // Wait for silent re-initialize to complete on the new child
    await waitFor(() => {
      const entries = fs.readFileSync(stateLog, "utf8").trim().split("\n").map(l => JSON.parse(l));
      return entries.some(e => e.pid !== firstChildPid && e.method === "initialized");
    }, 4000, "silent re-initialize after auto-heal");

    // Reconnect client 3 -> receives galiais/daemonRecovered and ping works on the new child PID
    c3 = await connectMux(sockPath);
    c3.send({jsonrpc: "2.0", id: 20, method: "initialize", params: {galiaisKeepAlive: true}});
    await c3.waitForMsg(m => m.id === 20, "post-heal initialize");
    const recovered = await c3.waitForMsg(m => m.method === "galiais/daemonRecovered", "daemonRecovered notice");
    assert.equal(recovered.params.channel, "test");
    assert.equal(recovered.params.code, 42);

    c3.send({jsonrpc: "2.0", id: 21, method: "ping", params: {}});
    const pong = await c3.waitForMsg(m => m.id === 21, "ping after auto-heal");
    assert.equal(pong.result.pong, true);
    assert.notEqual(pong.result.pid, firstChildPid, "child must have been respawned with a new PID");
    c3.close();
    c3 = null;
  } finally {
    if (c1) c1.close();
    if (c2) c2.close();
    if (c3) c3.close();
    try { daemon.kill("SIGTERM"); } catch {}
    await new Promise(resolve => {
      const timer = setTimeout(resolve, 2500);
      daemon.once("exit", () => { clearTimeout(timer); resolve(); });
    });
    fifoRl.close();
    try { guardReader.kill("SIGKILL"); } catch {}
    fs.rmSync(tmpDir, {recursive: true, force: true});
    if (daemonStderr.trim()) {
      // Only informational; do not fail unless assertion failed
    }
  }
}

async function testGuestMuxClaudeSessionsAndInitError() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-mux-p0-"));
  const muxDir = path.join(tmpDir, "mux");
  fs.mkdirSync(muxDir, {recursive: true});
  const guardFifo = path.join(muxDir, "guard.ctl");
  execFileSync("mkfifo", [guardFifo]);

  const guardLines = [];
  const guardReader = spawn("sh", ["-c", 'exec 3<>"$1"; while IFS= read -r line <&3; do printf "%s\\n" "$line"; done', "_", guardFifo], {
    stdio: ["ignore", "pipe", "pipe"],
  });
  const fifoRl = createInterface({input: guardReader.stdout, crlfDelay: Infinity});
  fifoRl.on("line", line => { if (line.trim()) guardLines.push(line.trim()); });
  await sleep(100);

  const mockBackend = path.join(tmpDir, "mock-claude-hub.mjs");
  fs.writeFileSync(mockBackend, `
import {createInterface} from "node:readline";
let initCount = 0;
const rl = createInterface({input: process.stdin, crlfDelay: Infinity});
rl.on("line", line => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") {
    initCount++;
    if (initCount === 1) {
      process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, error: {code: -32000, message: "transient boot error"}}) + "\\n");
    } else {
      process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {ok: true, initCount}}) + "\\n");
    }
  } else if (msg.method === "claude/send") {
    process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {accepted: true}}) + "\\n");
    setTimeout(() => {
      process.stdout.write(JSON.stringify({jsonrpc: "2.0", method: "claude/message", params: {message: {type: "result", subtype: "success"}}}) + "\\n");
    }, 150);
  } else if (msg.method === "sessions/prompt") {
    process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {accepted: true}}) + "\\n");
    setTimeout(() => {
      process.stdout.write(JSON.stringify({jsonrpc: "2.0", method: "sessions/completed", params: {sessionId: "s1"}}) + "\\n");
    }, 150);
  }
});
`);

  const muxScript = path.join(ROOT, "runtime", "guest-mux.mjs");
  const sockPath = path.join(muxDir, "test.sock");
  const daemonArgs = [muxScript, "--daemon", "test"];
  const daemonEnv = {
    ...process.env,
    HOME: tmpDir,
    GALIAIS_MUX_DIR: muxDir,
    GALIAIS_MUX_TEST_SCRIPT: mockBackend,
  };
  const d1 = spawn(process.execPath, daemonArgs, {env: daemonEnv, stdio: ["ignore", "pipe", "pipe"]});
  // Spawn a racing second --daemon immediately to verify exclusive startup lockfile avoids split-brain
  const d2 = spawn(process.execPath, daemonArgs, {env: daemonEnv, stdio: ["ignore", "pipe", "pipe"]});

  let c1 = null;
  let c2 = null;
  try {
    await waitFor(() => fs.existsSync(sockPath), 5000, "mux socket ready");
    // Wait briefly for the racing daemon to exit cleanly
    await new Promise(resolve => {
      let done = false;
      const fin = () => { if (!done) { done = true; resolve(); } };
      d1.once("exit", fin);
      d2.once("exit", fin);
      setTimeout(fin, 1500);
    });
    const aliveDaemons = [d1, d2].filter(d => d.exitCode === null);
    assert.equal(aliveDaemons.length, 1, "exactly one daemon must win the startup lockfile");

    // 1. First initialize returns JSON-RPC error -> must clear initReqId so second initialize succeeds!
    c1 = await connectMux(sockPath);
    c1.send({jsonrpc: "2.0", id: 1, method: "initialize", params: {galiaisKeepAlive: true}});
    const initErr = await c1.waitForMsg(m => m.id === 1, "first initialize error");
    assert.ok(initErr.error, "first initialize should propagate backend error");
    c1.close();
    c1 = null;

    c2 = await connectMux(sockPath);
    c2.send({jsonrpc: "2.0", id: 2, method: "initialize", params: {galiaisKeepAlive: true}});
    const initOk = await c2.waitForMsg(m => m.id === 2, "second initialize after error");
    assert.equal(initOk.result?.ok, true, "second initialize must not deadlock after prior init error");

    // 2. Claude turn signal: claude/send + client detach -> guard TURN_START, then claude/message {type:"result"} -> TURN_END
    c2.send({jsonrpc: "2.0", id: 3, method: "claude/send", params: {}});
    await c2.waitForMsg(m => m.id === 3, "claude/send ack");
    c2.close();
    c2 = null;
    await waitFor(() => guardLines.some(l => l.startsWith("TURN_START test ")), 3000, "claude TURN_START");
    await waitFor(() => guardLines.some(l => l === "TURN_END test"), 3000, "claude TURN_END on result message");

    // 3. Agent Hub sessions/prompt + client detach -> guard TURN_START, then sessions/completed -> TURN_END
    const beforeCount = guardLines.length;
    c2 = await connectMux(sockPath);
    c2.send({jsonrpc: "2.0", id: 20, method: "initialize", params: {galiaisKeepAlive: true}});
    await c2.waitForMsg(m => m.id === 20, "cached initialize before sessions/prompt");
    c2.send({jsonrpc: "2.0", id: 4, method: "sessions/prompt", params: {}});
    await c2.waitForMsg(m => m.id === 4, "sessions/prompt ack");
    c2.close();
    c2 = null;
    await waitFor(() => guardLines.slice(beforeCount).some(l => l.startsWith("TURN_START test ")), 3000, "sessions/prompt TURN_START");
    await waitFor(() => guardLines.slice(beforeCount).some(l => l === "TURN_END test"), 3000, "sessions/completed TURN_END");
  } finally {
    if (c1) c1.close();
    if (c2) c2.close();
    for (const d of [d1, d2]) { try { d.kill("SIGTERM"); } catch {} }
    await sleep(300);
    fifoRl.close();
    try { guardReader.kill("SIGKILL"); } catch {}
    fs.rmSync(tmpDir, {recursive: true, force: true});
  }
}

async function main() {
  testShellAndManifestContracts();
  await testGuestMuxPowerGuardAndAutoHeal();
  await testGuestMuxClaudeSessionsAndInitError();
  console.log("KEEPALIVE_TESTS_PASSED");
}

main().catch(err => {
  console.error("KEEPALIVE_TESTS_FAILED:", err);
  process.exit(1);
});
