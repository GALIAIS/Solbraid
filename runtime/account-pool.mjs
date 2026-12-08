import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import {createHash, randomUUID} from "node:crypto";
import {execFile, execFileSync} from "node:child_process";
import {promisify} from "node:util";
import {readCodexSessionTelemetry} from "./session-telemetry.mjs";

const execFileAsync = promisify(execFile);

export const SUPPORTED_POOL_AGENTS = Object.freeze(["antigravity", "claude", "codex"]);
const PENDING_SWITCH_TTL_MS = 90_000;

function sha256Hex(input) {
  return createHash("sha256").update(String(input || "")).digest("hex");
}

function decodeJwtPayload(jwtStr) {
  if (typeof jwtStr !== "string" || !jwtStr.includes(".")) return null;
  const parts = jwtStr.split(".");
  if (parts.length < 2) return null;
  try {
    const json = Buffer.from(parts[1], "base64url").toString("utf8");
    return JSON.parse(json);
  } catch {
    return null;
  }
}

export function getAgentCredentialFiles(agentId, home = process.env.HOME || os.homedir()) {
  const id = String(agentId || "").trim().toLowerCase();
  if (id === "antigravity") {
    return [
      {key: "agy_cli_oauth", path: path.join(home, ".gemini", "antigravity-cli", "antigravity-oauth-token"), primary: true},
      {key: "jetski_oauth", path: path.join(home, ".gemini", "jetski-standalone-oauth-token"), primary: true},
      {key: "user_scope", path: path.join(home, ".config", "antigravity", "credential-user-scope"), primary: false},
      {key: "agy_oauth_creds", path: path.join(home, ".gemini", "antigravity", "oauth_creds.json"), primary: true},
      {key: "root_oauth_creds", path: path.join(home, ".gemini", "oauth_creds.json"), primary: true},
    ];
  }
  if (id === "claude") {
    return [
      {key: "claude_credentials", path: path.join(home, ".claude", ".credentials.json"), primary: true},
      {key: "claude_state", path: path.join(home, ".claude.json"), primary: false, oauthAccountOnly: true},
    ];
  }
  if (id === "codex") {
    const codexHome = process.env.CODEX_HOME || path.join(home, ".codex");
    return [
      {key: "codex_auth", path: path.join(codexHome, "auth.json"), primary: true},
    ];
  }
  throw new Error(`不支持的账号池 Agent：${agentId}`);
}

export function inspectLiveAgentCredential(agentId, home = process.env.HOME || os.homedir()) {
  const id = String(agentId || "").trim().toLowerCase();
  const specs = getAgentCredentialFiles(id, home);
  const files = {};
  let hasPrimary = false;
  let email = "";
  let planType = "";
  let authMethod = "none";
  let rtSeed = "";
  let latestMtimeMs = 0;

  for (const spec of specs) {
    if (!fs.existsSync(spec.path)) continue;
    let st;
    try { st = fs.statSync(spec.path); } catch { continue; }
    if (!st.isFile() || st.size <= 0) continue;
    let raw = "";
    try { raw = fs.readFileSync(spec.path, "utf8"); } catch { continue; }
    if (!raw.trim()) continue;
    if (st.mtimeMs > latestMtimeMs) latestMtimeMs = st.mtimeMs;

    if (spec.oauthAccountOnly) {
      try {
        const parsed = JSON.parse(raw);
        if (parsed?.oauthAccount && typeof parsed.oauthAccount === "object") {
          files[spec.key] = JSON.stringify({oauthAccount: parsed.oauthAccount});
          email = email || String(parsed.oauthAccount.emailAddress || parsed.oauthAccount.email || "").trim();
          planType = planType || String(parsed.oauthAccount.subscriptionType || parsed.oauthAccount.organizationName || "").trim();
        }
      } catch {}
      continue;
    }

    files[spec.key] = raw;
    if (spec.primary) hasPrimary = true;

    try {
      const parsed = JSON.parse(raw);
      if (id === "antigravity") {
        authMethod = parsed.auth_method || parsed.authMethod || "oauth-personal";
        email = email || String(parsed.id_token_email || parsed.email || parsed.account_email || parsed.user?.email || "").trim();
        let tokObj = parsed;
        if (typeof parsed.token === "string" && parsed.token.trim().startsWith("{")) {
          try { tokObj = JSON.parse(parsed.token); } catch {}
        }
        const rt = String(tokObj?.refresh_token || parsed?.refresh_token || "").trim();
        if (rt && !rtSeed) rtSeed = rt;
        const idJwt = decodeJwtPayload(tokObj?.id_token || parsed?.id_token || "");
        if (!email && idJwt?.email) email = String(idJwt.email).trim();
      } else if (id === "claude") {
        const oauth = parsed?.claudeAiOauth || parsed;
        if (oauth?.accessToken || oauth?.refreshToken) {
          hasPrimary = true;
          authMethod = "claude.ai";
          planType = planType || String(oauth.subscriptionType || oauth.rateLimitTier || "").trim();
          const rt = String(oauth.refreshToken || oauth.accessToken || "").trim();
          if (rt && !rtSeed) rtSeed = rt;
          if (!email && oauth.email) email = String(oauth.email).trim();
        }
      } else if (id === "codex") {
        const tokens = parsed?.tokens || {};
        if (tokens.refresh_token || tokens.access_token || tokens.id_token) {
          hasPrimary = true;
          authMethod = "chatgpt";
          const rt = String(tokens.refresh_token || tokens.account_id || tokens.access_token || "").trim();
          if (rt && !rtSeed) rtSeed = rt;
          const jwt = decodeJwtPayload(tokens.id_token || tokens.access_token || "");
          if (jwt) {
            email = email || String(jwt.email || jwt["https://api.openai.com/profile"]?.email || "").trim();
            const authClaim = jwt["https://api.openai.com/auth"] || {};
            planType = planType || String(authClaim.chatgpt_plan_type || "").trim();
          }
        } else if (parsed?.OPENAI_API_KEY) {
          hasPrimary = true;
          authMethod = "apiKey";
          rtSeed = String(parsed.OPENAI_API_KEY).trim();
        }
      }
    } catch {
      const m = raw.match(/[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}/);
      if (m && !email) email = m[0];
    }
  }

  if (!hasPrimary || Object.keys(files).length === 0) {
    return {exists: false, agentId: id, credHash: "", rtHash: "", email: "", planType: "", authMethod: "none", mtimeMs: 0, files: {}};
  }

  const canonical = Object.keys(files).sort().map(k => `${k}:${files[k].trim()}`).join("\n---\n");
  const credHash = sha256Hex(canonical);
  const rtHash = rtSeed ? sha256Hex(`${id}:rt:${rtSeed}`) : credHash;

  return {
    exists: true,
    agentId: id,
    credHash,
    rtHash,
    email: email.toLowerCase(),
    accountName: email.toLowerCase(),
    tier: planType || null,
    planType,
    authMode: authMethod,
    authMethod,
    mtimeMs: latestMtimeMs || Date.now(),
    files,
    bundle: {files},
  };
}

export function restoreAgentCredentialBundle(agentId, bundle, home = process.env.HOME || os.homedir()) {
  const id = String(agentId || "").trim().toLowerCase();
  const specs = getAgentCredentialFiles(id, home);
  const files = bundle?.files && typeof bundle.files === "object"
    ? bundle.files
    : (bundle && typeof bundle === "object" ? bundle : {});
  let restoredCount = 0;

  for (const spec of specs) {
    const raw = files[spec.key];
    if (spec.oauthAccountOnly) {
      if (!raw) continue;
      try {
        const savedOauth = JSON.parse(raw)?.oauthAccount;
        if (savedOauth && typeof savedOauth === "object") {
          let existingState = {};
          if (fs.existsSync(spec.path)) {
            try { existingState = JSON.parse(fs.readFileSync(spec.path, "utf8")) || {}; } catch {}
          }
          existingState.oauthAccount = savedOauth;
          fs.mkdirSync(path.dirname(spec.path), {recursive: true, mode: 0o700});
          const tmp = `${spec.path}.${process.pid}.tmp`;
          fs.writeFileSync(tmp, JSON.stringify(existingState, null, 2) + "\n", {mode: 0o600});
          fs.renameSync(tmp, spec.path);
          restoredCount++;
        }
      } catch {}
      continue;
    }

    if (typeof raw === "string" && raw.trim()) {
      fs.mkdirSync(path.dirname(spec.path), {recursive: true, mode: 0o700});
      const tmp = `${spec.path}.${process.pid}.tmp`;
      fs.writeFileSync(tmp, raw, {mode: 0o600});
      fs.renameSync(tmp, spec.path);
      restoredCount++;
    } else if (fs.existsSync(spec.path)) {
      try { fs.unlinkSync(spec.path); } catch {}
    }
  }
  return restoredCount > 0;
}

export function clearLiveAgentCredential(agentId, home = process.env.HOME || os.homedir()) {
  const id = String(agentId || "").trim().toLowerCase();
  const specs = getAgentCredentialFiles(id, home);
  for (const spec of specs) {
    if (spec.oauthAccountOnly) {
      if (fs.existsSync(spec.path)) {
        try {
          const cur = JSON.parse(fs.readFileSync(spec.path, "utf8"));
          if (cur && typeof cur === "object" && "oauthAccount" in cur) {
            delete cur.oauthAccount;
            const tmp = `${spec.path}.${process.pid}.tmp`;
            fs.writeFileSync(tmp, JSON.stringify(cur, null, 2) + "\n", {mode: 0o600});
            fs.renameSync(tmp, spec.path);
          }
        } catch {}
      }
      continue;
    }
    if (fs.existsSync(spec.path)) {
      try { fs.unlinkSync(spec.path); } catch {}
    }
  }
}

export class AccountPoolStore {
  constructor({dataDir, home} = {}) {
    this.home = home || process.env.HOME || os.homedir();
    this.dataDir = dataDir || path.join(this.home, ".solbraid", "accounts");
    this.poolPath = path.join(this.dataDir, "pool.json");
    this.vaultDir = path.join(this.dataDir, "vault");
  }

  _ensureDirs() {
    fs.mkdirSync(this.vaultDir, {recursive: true, mode: 0o700});
  }

  _loadState() {
    this._ensureDirs();
    const emptyAgent = () => ({activeKey: null, pendingSwitch: null, accounts: {}});
    const defaultState = {
      version: 2,
      agents: {
        antigravity: emptyAgent(),
        claude: emptyAgent(),
        codex: emptyAgent(),
      },
    };
    try {
      const parsed = JSON.parse(fs.readFileSync(this.poolPath, "utf8"));
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed) ||
          !parsed.agents || typeof parsed.agents !== "object" || Array.isArray(parsed.agents)) {
        throw new Error("账号索引结构无效");
      }
      for (const id of ["antigravity", "claude", "codex"]) {
        if (!Object.hasOwn(parsed.agents, id)) {
          parsed.agents[id] = emptyAgent();
        }
        const pool = parsed.agents[id];
        if (!pool || typeof pool !== "object" || Array.isArray(pool) ||
            !pool.accounts || typeof pool.accounts !== "object" || Array.isArray(pool.accounts)) {
          throw new Error(`账号索引结构无效：${id}`);
        }
      }
      return parsed;
    } catch (error) {
      if (error.code === "ENOENT") return defaultState;
      throw new Error("无法读取账号索引，已保留原文件；请检查文件权限或从备份恢复 pool.json", {cause: error});
    }
  }

  _saveState(state) {
    this._ensureDirs();
    const tmp = `${this.poolPath}.${process.pid}.tmp`;
    fs.writeFileSync(tmp, JSON.stringify(state, null, 2) + "\n", {mode: 0o600});
    fs.renameSync(tmp, this.poolPath);
  }

  _bundlePath(agentId, slotKey) {
    const safeKey = String(slotKey).replace(/[^a-zA-Z0-9._@-]/g, "_");
    return path.join(this.vaultDir, `${agentId}__${safeKey}.json`);
  }

  _saveBundle(agentId, slotKey, bundle) {
    this._ensureDirs();
    const p = this._bundlePath(agentId, slotKey);
    const tmp = `${p}.${process.pid}.tmp`;
    fs.writeFileSync(tmp, JSON.stringify(bundle, null, 2) + "\n", {mode: 0o600});
    fs.renameSync(tmp, p);
    return p;
  }

  _readBundle(agentId, slotKey) {
    const p = this._bundlePath(agentId, slotKey);
    if (!fs.existsSync(p)) return null;
    try {
      return JSON.parse(fs.readFileSync(p, "utf8"));
    } catch {
      return null;
    }
  }

  _invalidateDuplicateSlots(agentPool, keepKey, {rtHash, credHash, email}) {
    let invalidated = 0;
    for (const [k, meta] of Object.entries(agentPool.accounts)) {
      if (k === keepKey || !meta) continue;
      const sameRt = rtHash && meta.rtHash && meta.rtHash === rtHash;
      const sameCred = credHash && meta.credHash && meta.credHash === credHash;
      const sameEmail = email && meta.email && meta.email.toLowerCase() === email.toLowerCase();
      if (sameRt || sameCred || sameEmail) {
        meta.credHash = null;
        meta.rtHash = null;
        meta.needsReauth = true;
        meta.invalidatedBy = keepKey;
        meta.invalidatedAt = new Date().toISOString();
        invalidated++;
      }
    }
    return invalidated;
  }

  reconcileAgent(agentId) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    if (!pool) return {activeKey: null, live: {exists: false}, accounts: []};

    if (pool.pendingSwitch?.startedAt) {
      const age = Date.now() - new Date(pool.pendingSwitch.startedAt).getTime();
      if (!Number.isFinite(age) || age > PENDING_SWITCH_TTL_MS) {
        pool.pendingSwitch = null;
      }
    }

    const live = inspectLiveAgentCredential(id, this.home);
    const crossAccountPending = Boolean(
      pool.pendingSwitch?.expectedEmail &&
      live.email &&
      pool.pendingSwitch.expectedEmail !== live.email.toLowerCase(),
    );
    if (live.exists && live.credHash && !crossAccountPending) {
      let matchedKey = null;
      for (const [k, meta] of Object.entries(pool.accounts)) {
        if (!meta) continue;
        if ((live.rtHash && meta.rtHash === live.rtHash) || meta.credHash === live.credHash) {
          matchedKey = k;
          break;
        }
        if (live.email && meta.email && live.email.toLowerCase() === meta.email.toLowerCase()) {
          matchedKey = k;
          break;
        }
      }
      if (!matchedKey && pool.pendingSwitch?.targetKey && pool.accounts[pool.pendingSwitch.targetKey]) {
        const targetMeta = pool.accounts[pool.pendingSwitch.targetKey];
        if (!targetMeta.email || !live.email || targetMeta.email.toLowerCase() === live.email.toLowerCase()) {
          matchedKey = pool.pendingSwitch.targetKey;
        }
      }
      if (!matchedKey) {
        matchedKey = live.email
          ? live.email.toLowerCase()
          : `${id}-${(live.rtHash || live.credHash).slice(0, 8)}`;
      }
      const existing = pool.accounts[matchedKey] || {};
      pool.accounts[matchedKey] = {
        key: matchedKey,
        agentId: id,
        email: live.email || existing.email || null,
        alias: existing.alias || live.accountName || live.email || matchedKey,
        tier: live.tier || existing.tier || null,
        authMode: live.authMode || existing.authMode || "oauth",
        credHash: live.credHash,
        rtHash: live.rtHash || existing.rtHash || null,
        disabled: Boolean(existing.disabled),
        needsReauth: false,
        addedAt: existing.addedAt || new Date().toISOString(),
        lastActiveAt: new Date().toISOString(),
        quota: existing.quota || null,
      };
      this._saveBundle(id, matchedKey, live.bundle);
      this._invalidateDuplicateSlots(pool, matchedKey, {
        rtHash: live.rtHash,
        credHash: live.credHash,
        email: live.email,
      });
      pool.activeKey = matchedKey;
      if (pool.pendingSwitch?.targetKey === matchedKey) {
        pool.pendingSwitch = null;
      }
      this._saveState(state);
    }

    const accounts = Object.values(pool.accounts).map((acc) => ({
      ...acc,
      isActive: acc.key === pool.activeKey && live.exists,
      hasSavedBundle: fs.existsSync(this._bundlePath(id, acc.key)),
    }));
    return {
      agentId: id,
      activeKey: pool.activeKey,
      pendingSwitch: pool.pendingSwitch,
      live: {
        exists: live.exists,
        email: live.email,
        accountName: live.accountName,
        tier: live.tier,
        authMode: live.authMode,
        credHash: live.credHash,
      },
      accounts,
    };
  }

  listAll() {
    return {
      antigravity: this.reconcileAgent("antigravity"),
      claude: this.reconcileAgent("claude"),
      codex: this.reconcileAgent("codex"),
    };
  }

  prepareAdd(agentId, {alias, expectedEmail, clearLive = true} = {}) {
    const id = String(agentId || "").trim().toLowerCase();
    this.reconcileAgent(id);
    const state = this._loadState();
    const pool = state.agents[id];
    const liveBefore = inspectLiveAgentCredential(id, this.home);
    if (liveBefore.exists && liveBefore.bundle) {
      this._saveBundle(id, "__last_backup__", liveBefore.bundle);
    }
    const targetKey = expectedEmail
      ? String(expectedEmail).trim().toLowerCase()
      : `pending-${Date.now().toString(36)}`;
    pool.pendingSwitch = {
      action: "add",
      targetKey,
      alias: alias ? String(alias).trim() : null,
      expectedEmail: expectedEmail ? String(expectedEmail).trim().toLowerCase() : null,
      previousActiveKey: pool.activeKey || null,
      previousCredHash: liveBefore.credHash || null,
      startedAt: new Date().toISOString(),
    };
    this._saveState(state);
    if (clearLive) {
      clearLiveAgentCredential(id, this.home);
    }
    return this.reconcileAgent(id);
  }

  completeAdd(agentId, {alias} = {}) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    const live = inspectLiveAgentCredential(id, this.home);
    if (!live.exists || !live.credHash) {
      return {
        ok: false,
        error: "未检测到新的有效登录凭据，请先完成 OAuth 或 CLI 登录。",
        pool: this.reconcileAgent(id),
      };
    }
    const pending = pool.pendingSwitch;
    if (pending?.expectedEmail && live.email && pending.expectedEmail !== live.email.toLowerCase()) {
      return {
        ok: false,
        crossAccountBlocked: true,
        error: `防串号拦截：预期登录账号 ${pending.expectedEmail}，实际登录为 ${live.email}`,
        pool: this.reconcileAgent(id),
      };
    }
    const slotKey = (live.email || pending?.expectedEmail || `${id}-${(live.rtHash || live.credHash).slice(0, 8)}`).toLowerCase();
    const existing = pool.accounts[slotKey] || {};
    pool.accounts[slotKey] = {
      key: slotKey,
      agentId: id,
      email: live.email || existing.email || pending?.expectedEmail || null,
      alias: alias || pending?.alias || existing.alias || live.accountName || live.email || slotKey,
      tier: live.tier || existing.tier || null,
      authMode: live.authMode || existing.authMode || "oauth",
      credHash: live.credHash,
      rtHash: live.rtHash || existing.rtHash || null,
      disabled: false,
      needsReauth: false,
      addedAt: existing.addedAt || new Date().toISOString(),
      lastActiveAt: new Date().toISOString(),
      quota: existing.quota || null,
    };
    this._saveBundle(id, slotKey, live.bundle);
    this._invalidateDuplicateSlots(pool, slotKey, {
      rtHash: live.rtHash,
      credHash: live.credHash,
      email: live.email,
    });
    pool.activeKey = slotKey;
    pool.pendingSwitch = null;
    this._saveState(state);
    return {ok: true, key: slotKey, pool: this.reconcileAgent(id)};
  }

  rollbackAdd(agentId) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    const prevKey = pool.pendingSwitch?.previousActiveKey || pool.activeKey;
    let restored = false;
    if (prevKey) {
      const bundle = this._readBundle(id, prevKey);
      if (bundle) restored = restoreAgentCredentialBundle(id, bundle, this.home);
    }
    if (!restored) {
      const backup = this._readBundle(id, "__last_backup__");
      if (backup) restored = restoreAgentCredentialBundle(id, backup, this.home);
    }
    pool.pendingSwitch = null;
    this._saveState(state);
    return {ok: restored, pool: this.reconcileAgent(id)};
  }

  switchAccount(agentId, targetKey) {
    const id = String(agentId || "").trim().toLowerCase();
    this.reconcileAgent(id);
    const state = this._loadState();
    const pool = state.agents[id];
    const key = String(targetKey || "").trim();
    const target = pool.accounts[key];
    if (!target) {
      throw new Error(`账号槽位不存在: ${key}`);
    }
    if (target.disabled) {
      throw new Error(`账号 ${target.alias || key} 已禁用，请先启用后再切换`);
    }
    const bundle = this._readBundle(id, key);
    if (!bundle || target.needsReauth) {
      throw new Error(`账号 ${target.alias || key} 凭据已失效或需重新登录`);
    }
    const liveBefore = inspectLiveAgentCredential(id, this.home);
    if (liveBefore.exists && liveBefore.bundle) {
      this._saveBundle(id, "__last_backup__", liveBefore.bundle);
    }
    const ok = restoreAgentCredentialBundle(id, bundle, this.home);
    if (!ok) {
      throw new Error(`恢复账号 ${target.alias || key} 凭据文件失败`);
    }
    const liveAfter = inspectLiveAgentCredential(id, this.home);
    if (target.email && liveAfter.email && target.email.toLowerCase() !== liveAfter.email.toLowerCase()) {
      const backup = this._readBundle(id, "__last_backup__");
      if (backup) restoreAgentCredentialBundle(id, backup, this.home);
      throw new Error(`防串号校验失败：目标账号 ${target.email} 与恢复后凭据 ${liveAfter.email} 不一致，已自动回滚`);
    }
    pool.activeKey = key;
    pool.pendingSwitch = null;
    target.lastActiveAt = new Date().toISOString();
    target.credHash = liveAfter.credHash || target.credHash;
    target.rtHash = liveAfter.rtHash || target.rtHash;
    this._saveState(state);
    return {ok: true, activeKey: key, pool: this.reconcileAgent(id)};
  }

  updateAccount(agentId, key, {alias, disabled} = {}) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    const acc = pool?.accounts?.[key];
    if (!acc) throw new Error(`账号不存在: ${key}`);
    if (alias !== undefined) acc.alias = String(alias).trim() || acc.email || key;
    if (disabled !== undefined) acc.disabled = Boolean(disabled);
    this._saveState(state);
    return this.reconcileAgent(id);
  }

  removeAccount(agentId, key) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    let shouldClearLive = false;
    if (pool?.accounts?.[key]) {
      const removed = pool.accounts[key];
      const wasActive = pool.activeKey === key;
      delete pool.accounts[key];
      const p = this._bundlePath(id, key);
      if (fs.existsSync(p)) {
        try { fs.unlinkSync(p); } catch {}
      }
      if (wasActive) {
        pool.activeKey = null;
        shouldClearLive = true;
      } else {
        const live = inspectLiveAgentCredential(id, this.home);
        if (live.exists && (
          (removed.rtHash && live.rtHash && removed.rtHash === live.rtHash) ||
          (removed.credHash && live.credHash && removed.credHash === live.credHash) ||
          (removed.email && live.email && removed.email.toLowerCase() === live.email.toLowerCase())
        )) {
          shouldClearLive = true;
        }
      }
      this._saveState(state);
    }
    if (shouldClearLive) {
      clearLiveAgentCredential(id, this.home);
    }
    return this.reconcileAgent(id);
  }

  saveQuotaSnapshot(agentId, quotaSnapshot, accountKey = null, {expectedCredHash = null} = {}) {
    const id = String(agentId || "").trim().toLowerCase();
    const state = this._loadState();
    const pool = state.agents[id];
    if (!pool) return null;
    const key = accountKey || pool.activeKey;
    if (key && pool.accounts[key]) {
      const acc = pool.accounts[key];
      // 若并发切换导致该槽位或当前活跃凭据已变更，拒绝将旧账号配额写入新账号槽位
      if (expectedCredHash && acc.credHash && acc.credHash !== expectedCredHash) {
        return null;
      }
      const stamped = quotaSnapshot && typeof quotaSnapshot === "object"
        ? {
            ...quotaSnapshot,
            accountKey: key,
            email: acc.email || quotaSnapshot.email || null,
            credHash: acc.credHash || expectedCredHash || quotaSnapshot.credHash || null,
          }
        : quotaSnapshot;
      acc.quota = stamped;
      this._saveState(state);
      return stamped;
    }
    return quotaSnapshot;
  }
}

export function isQuotaSnapshotValidForAccount(quota, {accountKey = "", credHash = "", email = "", requireCredMatch = false} = {}) {
  if (!quota || typeof quota !== "object") return false;
  const qKey = String(quota.accountKey || "").trim().toLowerCase();
  const wantKey = String(accountKey || "").trim().toLowerCase();
  if (qKey && wantKey && qKey !== wantKey) return false;
  const qHash = String(quota.credHash || "").trim();
  const wantHash = String(credHash || "").trim();
  if (requireCredMatch && wantHash && qHash !== wantHash) return false;
  if (qHash && wantHash && qHash !== wantHash) return false;
  const qEmail = String(quota.email || "").trim().toLowerCase();
  const wantEmail = String(email || "").trim().toLowerCase();
  if (qEmail && wantEmail && qEmail !== wantEmail) return false;
  return true;
}

function normalizeAgyResetTime(raw) {
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed || trimmed.startsWith("1970-01-01")) return null;
  const ms = Date.parse(trimmed);
  if (Number.isFinite(ms) && ms <= 0) return null;
  return trimmed;
}

export function parseAntigravityUsageJson(raw) {
  const parsed = typeof raw === "string" ? JSON.parse(raw.trim() || "{}") : raw;
  if (!parsed || typeof parsed !== "object") return null;
  const windows = [];

  // 1) 官方 agy 1.5.22+ 结构：command.data.groups[].buckets[]
  const groups = Array.isArray(parsed?.command?.data?.groups) ? parsed.command.data.groups : [];
  for (const grp of groups) {
    const grpName = typeof grp?.name === "string" ? grp.name.trim() : "";
    const buckets = Array.isArray(grp?.buckets) ? grp.buckets : [];
    for (const b of buckets) {
      const remRaw = typeof b?.remaining_fraction === "number"
        ? b.remaining_fraction
        : typeof b?.remainingFraction === "number"
          ? b.remainingFraction
          : null;
      if (remRaw === null || !Number.isFinite(remRaw)) continue;
      const rem = Math.max(0, Math.min(1, remRaw));
      const usedPrecise = Number(((1 - rem) * 100).toFixed(1));
      const usedPercent = Math.round(usedPrecise);
      const winRaw = String(b?.window || "").trim().toLowerCase();
      const winType = winRaw === "5h" ? "5h" : (winRaw === "weekly" || winRaw === "7d" ? "weekly" : winRaw);
      const winShort = winType === "5h" ? "5h" : winType === "weekly" ? "7d" : (b?.name || b?.id || "");
      const label = grpName ? `${grpName} · ${winShort}` : (b?.name || b?.id || "Quota");
      windows.push({
        id: String(b?.id || label),
        group: grpName || null,
        window: winType || null,
        label,
        description: typeof b?.description === "string" && b.description.trim() ? b.description.trim() : null,
        remainingFraction: rem,
        usedPercent,
        usedPercentPrecise: usedPrecise,
        resetTime: normalizeAgyResetTime(b?.reset_time || b?.resetTime),
      });
    }
  }

  // 2) 兼容旧版 / LS 形态：parsed.models[]
  if (!windows.length && Array.isArray(parsed.models)) {
    for (const m of parsed.models) {
      const rem = typeof m?.remainingFraction === "number"
        ? m.remainingFraction
        : typeof m?.remainingPercent === "number"
          ? m.remainingPercent / 100
          : 1;
      const clamped = Math.max(0, Math.min(1, rem));
      const usedPrecise = Number(((1 - clamped) * 100).toFixed(1));
      windows.push({
        id: m?.model || m?.id || "default",
        group: null,
        window: "5h",
        label: m?.label || m?.displayName || m?.model || "Model",
        description: null,
        remainingFraction: clamped,
        usedPercent: Math.round(usedPrecise),
        usedPercentPrecise: usedPrecise,
        resetTime: normalizeAgyResetTime(m?.resetTime || m?.reset_time),
      });
    }
  }

  // 3) 兜底解析 TSV 文本（parsed.response）
  if (!windows.length && typeof parsed.response === "string" && parsed.response.includes("\t")) {
    for (const line of parsed.response.split(/\r?\n/)) {
      const cols = line.split("\t").map((c) => c.trim());
      if (cols.length < 3) continue;
      const pctMatch = cols[2].match(/^(\d+(?:\.\d+)?)%$/);
      if (!pctMatch) continue;
      const rem = Math.max(0, Math.min(1, Number(pctMatch[1]) / 100));
      const usedPrecise = Number(((1 - rem) * 100).toFixed(1));
      const isWeekly = /weekly|7d/i.test(cols[1]);
      const is5h = /five\s*hour|5h/i.test(cols[1]);
      const winType = is5h ? "5h" : isWeekly ? "weekly" : "";
      const winShort = is5h ? "5h" : isWeekly ? "7d" : cols[1];
      windows.push({
        id: `${cols[0]}:${winShort}`,
        group: cols[0] || null,
        window: winType || null,
        label: cols[0] ? `${cols[0]} · ${winShort}` : cols[1],
        description: null,
        remainingFraction: rem,
        usedPercent: Math.round(usedPrecise),
        usedPercentPrecise: usedPrecise,
        resetTime: normalizeAgyResetTime(cols[3] || null),
      });
    }
  }

  if (!windows.length) return null;

  const summarize = (subset) => {
    if (!subset.length) return {usedPercent: null, resetAt: null};
    let worstRem = 1;
    let earliestReset = null;
    let earliestMs = Infinity;
    for (const w of subset) {
      if (w.remainingFraction < worstRem) worstRem = w.remainingFraction;
      if (w.resetTime) {
        const ms = Date.parse(w.resetTime);
        if (Number.isFinite(ms) && ms > 0 && ms < earliestMs) {
          earliestMs = ms;
          earliestReset = w.resetTime;
        }
      }
    }
    return {usedPercent: Math.round((1 - worstRem) * 100), resetAt: earliestReset};
  };

  const fiveHourBuckets = windows.filter((w) => w.window === "5h");
  const weeklyBuckets = windows.filter((w) => w.window === "weekly");
  const fiveSum = summarize(fiveHourBuckets.length ? fiveHourBuckets : windows);
  const weekSum = summarize(weeklyBuckets);

  return {
    source: "agy-cli-live",
    updatedAt: new Date().toISOString(),
    tier: parsed.tier || parsed.planName || null,
    description: typeof parsed?.command?.data?.description === "string" ? parsed.command.data.description : null,
    fiveHourUsedPercent: fiveSum.usedPercent,
    fiveHourResetAt: fiveSum.resetAt,
    weeklyUsedPercent: weekSum.usedPercent,
    weeklyResetAt: weekSum.resetAt,
    windows,
  };
}

export function fetchAntigravityLiveQuota({agyBin = "agy", env = process.env, timeoutMs = 10000} = {}) {
  try {
    const raw = execFileSync(agyBin, ["usage", "--json"], {
      env: {...env, GODEBUG: "http2client=0"},
      timeout: timeoutMs,
      encoding: "utf8",
      stdio: ["ignore", "pipe", "ignore"],
    });
    return parseAntigravityUsageJson(raw);
  } catch {
    return null;
  }
}

export async function fetchAntigravityLiveQuotaAsync({agyBin = "agy", env = process.env, timeoutMs = 20000} = {}) {
  try {
    const {stdout} = await execFileAsync(agyBin, ["usage", "--json"], {
      env: {...env, GODEBUG: "http2client=0"},
      timeout: timeoutMs,
      maxBuffer: 256 * 1024,
      encoding: "utf8",
    });
    return parseAntigravityUsageJson(stdout);
  } catch {
    return null;
  }
}

export function normalizeRateLimitWindow(raw, source = "live") {
  if (!raw || typeof raw !== "object") return null;
  const primary = raw.primary || raw.five_hour || raw.fiveHour || raw;
  const secondary = raw.secondary || raw.weekly || raw.seven_day || null;
  const toPct = (w) => {
    if (!w || typeof w !== "object") return null;
    if (typeof w.used_percent === "number") return Math.round(w.used_percent);
    if (typeof w.usedPercent === "number") return Math.round(w.usedPercent);
    if (typeof w.remaining_fraction === "number") return Math.round((1 - w.remaining_fraction) * 100);
    if (typeof w.remainingFraction === "number") return Math.round((1 - w.remainingFraction) * 100);
    return null;
  };
  return {
    source,
    updatedAt: new Date().toISOString(),
    fiveHourUsedPercent: toPct(primary),
    fiveHourResetAt: primary?.resets_at || primary?.resetAt || primary?.reset_time || null,
    weeklyUsedPercent: toPct(secondary),
    weeklyResetAt: secondary?.resets_at || secondary?.resetAt || secondary?.reset_time || null,
  };
}
