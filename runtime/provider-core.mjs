import {spawn} from "node:child_process";
import {createHash} from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";
import {createInterface} from "node:readline";

const root = path.join(process.env.HOME || "/home/agent", ".galiais", "provider-home");
let starting;
let child;
let activeInfo;
let catalog;
let fetching;
let closing = false;

async function start() {
  await fs.mkdir(root, {recursive: true, mode: 0o700});
  if (closing) throw new Error("服务商组件正在关闭");
  const proc = spawn("/opt/galiais-native/libbin_provider_core.so", ["solbraid-providers"], {
    cwd: root, env: {...process.env, HOME: root, XDG_CONFIG_HOME: path.join(root, ".config"),
      XDG_CACHE_HOME: path.join(root, ".cache"), XDG_DATA_HOME: path.join(root, ".local/share")},
    stdio: ["pipe", "ignore", "ignore", "pipe"],
  });
  child = proc;
  return new Promise((resolve, reject) => {
    const lines = createInterface({input: proc.stdio[3]});
    const timer = setTimeout(() => { proc.kill(); reject(new Error("服务商组件启动超时")); }, 30_000);
    const closed = error => {
      clearTimeout(timer);
      if (child === proc) { child = undefined; activeInfo = undefined; starting = undefined; catalog = undefined; fetching = undefined; }
      reject(error);
    };
    proc.once("exit", (code, signal) => closed(new Error("服务商组件已退出（" + (signal || code) + "）")));
    proc.once("error", error => closed(new Error("无法启动服务商组件（" + (error.code || "启动失败") + "）")));
    proc.stdin.on("error", () => proc.kill());
    lines.once("line", line => {
      clearTimeout(timer);
      try {
        const info = JSON.parse(line);
        if (!Number.isInteger(info.port) || info.port < 1 || info.port > 65535 ||
            ![info.admin, info.client].every(s => typeof s === "string" && /^[A-Za-z0-9_-]{43}$/.test(s))) throw Error();
        activeInfo = info;
        resolve(info);
      } catch { proc.kill(); reject(new Error("服务商组件启动响应无效")); }
    });
  });
}

export function providerService() {
  if (!starting) {
    const launched = start().catch(error => {
      if (starting === launched) starting = undefined;
      throw error;
    });
    starting = launched;
  }
  return starting;
}

export async function providerCatalog(refresh = false) {
  const info = await providerService();
  if (!refresh && catalog) return catalog;
  if (fetching) return fetching;
  const pending = (async () => {
    const response = await fetch("http://127.0.0.1:" + info.port + "/catalog", {
      headers: {"X-Solbraid-Client": info.client}, redirect: "error", signal: AbortSignal.timeout(45_000),
    });
    if (!response.ok) throw new Error("读取服务商目录失败（HTTP " + response.status + "）");
    const entries = await response.json();
    if (!Array.isArray(entries)) throw new Error("服务商目录格式无效");
    const next = new Map();
    for (const entry of entries) {
      if (![entry.Source, entry.ID, entry.Name].every(v => typeof v === "string") || !entry.ID || !entry.Source) continue;
      const group = entry.Source === "group" && entry.ID.startsWith("group/");
      const identity = (group ? "group:" + entry.ID : "provider:" + entry.Source);
      const id = "mp_" + createHash("sha256").update(identity).digest("hex").slice(0, 32);
      if (!next.has(id)) next.set(id, {id, name: entry.Name || entry.Source, models: [], options: []});
      const provider = next.get(id);
      provider.models.push(entry.ID);
      provider.options.push({id: entry.ID, label: entry.Label || entry.ID,
        efforts: Array.isArray(entry.Efforts) ? entry.Efforts : [], context: entry.Context || 0});
    }
    if (activeInfo !== info) throw new Error("服务商组件已重启，请重试");
    catalog = next;
    return next;
  })();
  fetching = pending;
  try { return await pending; } finally { if (fetching === pending) fetching = undefined; }
}

export function managedProviderId(id) { return /^mp_[0-9a-f]{32}$/.test(id); }

export async function managedRoute(id) {
  const entry = (await providerCatalog()).get(id);
  if (!entry) return null;
  const {port, client} = await providerService();
  const base = "http://127.0.0.1:" + port + "/inference";
  return {id: entry.id, name: entry.name, models: entry.models, protocol: "openai_responses", baseUrl: base + "/v1",
    responsesUrl: base + "/v1", chatUrl: base + "/v1", anthropicUrl: base, geminiUrl: base + "/v1beta",
    authMode: "none", headers: {"X-Solbraid-Client": client}};
}

export function closeProviderService() {
  closing = true;
  child?.stdin.end();
}
