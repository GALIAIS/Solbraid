// 跨三引擎统一历史全文检索引擎：
// 1) Antigravity: Node 22 内置 node:sqlite 只读查询 conversation_summaries.db FTS5 索引（无表时安全降级 LIKE）
// 2) Claude Code: 对齐 Claude Desktop transcript-search-worker 的 64 KiB -> 512 KiB 两阶段流式读取 + O_NOFOLLOW 防符号链接劫持
// 3) Codex: 遍历 ~/.codex/sessions/**/*.jsonl 流式检索并按匹配度与最近更新时间综合排序
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";

const STAGE1_BYTES = 64 * 1024;
const STAGE2_BYTES = 512 * 1024;
const MAX_FILES_PER_ENGINE = 400;

function makeSnippet(text, queryLower) {
  const clean = String(text || "").replace(/\s+/g, " ").trim();
  if (!clean) return "";
  const idx = clean.toLowerCase().indexOf(queryLower);
  if (idx < 0) return clean.slice(0, 140);
  const start = Math.max(0, idx - 48);
  const end = Math.min(clean.length, idx + queryLower.length + 92);
  return `${start > 0 ? "…" : ""}${clean.slice(start, end)}${end < clean.length ? "…" : ""}`;
}

function countOccurrences(haystackLower, needleLower) {
  if (!needleLower) return 0;
  let count = 0, pos = 0;
  while (count < 50) {
    const idx = haystackLower.indexOf(needleLower, pos);
    if (idx < 0) break;
    count++;
    pos = idx + needleLower.length;
  }
  return count;
}

/** 异步 O_NOFOLLOW 两阶段安全读取文件头部与扩展窗，防符号链接劫持、事件循环阻塞与大文件 OOM。 */
async function readFileSafeStaged(filePath, maxBytes = STAGE1_BYTES) {
  const flags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0);
  let fh;
  try {
    fh = await fsp.open(filePath, flags);
    const stat = await fh.stat();
    if (!stat.isFile()) return null;
    const toRead = Math.min(stat.size, maxBytes);
    const buf = Buffer.allocUnsafe(toRead);
    const bytesRead = toRead > 0 ? (await fh.read(buf, 0, toRead, 0)).bytesRead : 0;
    return {
      text: buf.subarray(0, bytesRead).toString("utf8"),
      size: stat.size,
      mtimeMs: stat.mtimeMs,
      truncated: stat.size > bytesRead,
    };
  } catch {
    return null;
  } finally {
    if (fh) {
      await fh.close().catch(() => {});
    }
  }
}

async function collectFiles(rootDir, predicate, maxFiles = MAX_FILES_PER_ENGINE) {
  const out = [];
  const walk = async (dir, depth = 0) => {
    if (depth > 5 || out.length >= maxFiles) return;
    let entries;
    try { entries = await fsp.readdir(dir, {withFileTypes: true}); } catch { return; }
    for (const ent of entries) {
      if (out.length >= maxFiles) break;
      if (ent.isSymbolicLink()) continue;
      const full = path.join(dir, ent.name);
      if (ent.isDirectory()) await walk(full, depth + 1);
      else if (ent.isFile() && predicate(ent.name, full)) out.push(full);
    }
  };
  await walk(rootDir, 0);
  return out;
}

function extractReadableTextFromJsonl(raw) {
  const parts = [];
  let title = "";
  let cwd = "";
  for (const line of raw.split(/\r?\n/)) {
    const t = line.trim();
    if (!t.startsWith("{")) continue;
    let obj;
    try { obj = JSON.parse(t); } catch { continue; }
    if (!cwd && typeof obj.cwd === "string") cwd = obj.cwd;
    if (!cwd && typeof obj.payload?.cwd === "string") cwd = obj.payload.cwd;
    if (obj.type === "summary" && typeof obj.summary === "string" && !title) title = obj.summary;
    const content = obj.message?.content ?? obj.payload?.content ?? obj.content;
    if (typeof content === "string") {
      parts.push(content);
    } else if (Array.isArray(content)) {
      for (const blk of content) {
        if (typeof blk?.text === "string") parts.push(blk.text);
        else if (typeof blk?.thinking === "string") parts.push(blk.thinking);
      }
    }
    if (typeof obj.text === "string") parts.push(obj.text);
  }
  return {joined: parts.join("\n"), title, cwd};
}

async function searchJsonlEngine({engine, rootDir, queryLower, limit}) {
  const files = await collectFiles(rootDir, name => name.endsWith(".jsonl"));
  const hits = [];
  const CONCURRENCY = 12;
  let cursor = 0;
  const worker = async () => {
    while (cursor < files.length) {
      const file = files[cursor++];
      let staged = await readFileSafeStaged(file, STAGE1_BYTES);
      if (!staged) continue;
      let lower = staged.text.toLowerCase();
      if (!lower.includes(queryLower) && staged.truncated) {
        staged = await readFileSafeStaged(file, STAGE2_BYTES);
        if (!staged) continue;
        lower = staged.text.toLowerCase();
      }
      if (!lower.includes(queryLower)) continue;
      const extracted = extractReadableTextFromJsonl(staged.text);
      const body = extracted.joined || staged.text;
      const matchCount = countOccurrences(body.toLowerCase(), queryLower);
      if (matchCount === 0) continue;
      const sessionId = path.basename(file, ".jsonl");
      hits.push({
        engine,
        sessionId,
        title: extracted.title || sessionId,
        cwd: extracted.cwd || "",
        updatedAt: Math.round(staged.mtimeMs),
        matchCount,
        snippet: makeSnippet(body, queryLower),
        sourcePath: file,
      });
    }
  };
  await Promise.all(Array.from({length: Math.min(CONCURRENCY, files.length)}, worker));
  hits.sort((a, b) => (b.matchCount - a.matchCount) || (b.updatedAt - a.updatedAt));
  return hits.slice(0, limit);
}

async function searchAntigravitySqlite({home, query, queryLower, limit}) {
  const dbPath = path.join(home, ".gemini", "antigravity-cli", "conversation_summaries.db");
  try {
    const st = fs.lstatSync(dbPath);
    if (!st.isFile() || st.isSymbolicLink()) return [];
  } catch {
    return [];
  }
  let DatabaseSync;
  try {
    ({DatabaseSync} = await import("node:sqlite"));
  } catch {
    return [];
  }
  let db;
  try {
    db = new DatabaseSync(dbPath, {readOnly: true});
    const tables = db.prepare("SELECT name, sql FROM sqlite_master WHERE type='table'").all();
    const ftsTable = tables.find(t => /fts5/i.test(String(t.sql || "")));
    const hits = [];
    if (ftsTable) {
      const ftsName = String(ftsTable.name).replace(/[^a-zA-Z0-9_]/g, "");
      const safeMatch = `"${String(query).replace(/"/g, '""')}"`;
      try {
        const rows = db.prepare(`SELECT * FROM ${ftsName} WHERE ${ftsName} MATCH ? LIMIT ?`).all(safeMatch, limit);
        for (const r of rows) {
          const id = String(r.conversation_id || r.id || r.cascade_id || "");
          const title = String(r.title || r.summary || id);
          const body = Object.values(r).filter(v => typeof v === "string").join(" ");
          hits.push({
            engine: "antigravity",
            sessionId: id,
            title,
            cwd: String(r.workspace || r.cwd || ""),
            updatedAt: Number(r.updated_at || r.last_modified_time || 0) || 0,
            matchCount: Math.max(1, countOccurrences(body.toLowerCase(), queryLower)),
            snippet: makeSnippet(body, queryLower),
          });
        }
      } catch {}
    }
    if (hits.length === 0) {
      const summaryTbl = tables.find(t => /summary|conversation/i.test(String(t.name || "")) && !/fts/i.test(String(t.name || "")));
      if (summaryTbl) {
        const tblName = String(summaryTbl.name).replace(/[^a-zA-Z0-9_]/g, "");
        const cols = db.prepare(`PRAGMA table_info(${tblName})`).all().map(c => String(c.name));
        const textCols = cols.filter(c => /title|summary|prompt|text|workspace|cwd|name/i.test(c));
        if (textCols.length > 0) {
          const where = textCols.map(c => `LOWER(COALESCE(${c}, '')) LIKE ?`).join(" OR ");
          const like = `%${queryLower}%`;
          const rows = db.prepare(`SELECT * FROM ${tblName} WHERE ${where} LIMIT ?`).all(...textCols.map(() => like), limit);
          for (const r of rows) {
            const id = String(r.conversation_id || r.id || r.cascade_id || "");
            const body = textCols.map(c => String(r[c] || "")).join(" ");
            hits.push({
              engine: "antigravity",
              sessionId: id,
              title: String(r.title || r.summary || id),
              cwd: String(r.workspace || r.cwd || ""),
              updatedAt: Number(r.updated_at || r.last_modified_time || 0) || 0,
              matchCount: Math.max(1, countOccurrences(body.toLowerCase(), queryLower)),
              snippet: makeSnippet(body, queryLower),
            });
          }
        }
      }
    }
    return hits;
  } catch {
    return [];
  } finally {
    try { db?.close(); } catch {}
  }
}

/** 跨三引擎统一全文检索入口（支持限定 engines / limit / 自定义 home 供测试）。 */
export async function searchAllEnginesHistory({
  query = "",
  engines = ["antigravity", "claude", "codex"],
  limit = 30,
  home = process.env.HOME || os.homedir() || "/home/agent",
} = {}) {
  const trimmed = String(query || "").trim();
  if (!trimmed) return {ok: true, query: "", results: [], counts: {}};
  const queryLower = trimmed.toLowerCase();
  const maxPerEngine = Math.max(5, Math.min(100, Number(limit) || 30));
  const wanted = new Set(Array.isArray(engines) ? engines.map(e => String(e).toLowerCase()) : ["antigravity", "claude", "codex"]);

  const tasks = [];
  if (wanted.has("antigravity")) {
    tasks.push(searchAntigravitySqlite({home, query: trimmed, queryLower, limit: maxPerEngine}));
  }
  if (wanted.has("claude")) {
    tasks.push(searchJsonlEngine({
      engine: "claude",
      rootDir: path.join(home, ".claude", "projects"),
      queryLower,
      limit: maxPerEngine,
    }));
  }
  if (wanted.has("codex")) {
    tasks.push(searchJsonlEngine({
      engine: "codex",
      rootDir: path.join(home, ".codex", "sessions"),
      queryLower,
      limit: maxPerEngine,
    }));
  }
  const chunks = await Promise.all(tasks);
  const merged = chunks.flat();
  merged.sort((a, b) => (b.matchCount - a.matchCount) || (b.updatedAt - a.updatedAt));
  const results = merged.slice(0, maxPerEngine);
  const counts = {};
  for (const r of merged) counts[r.engine] = (counts[r.engine] || 0) + 1;
  return {ok: true, query: trimmed, totalMatched: merged.length, counts, results};
}
