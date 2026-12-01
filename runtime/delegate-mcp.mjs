// GALIAIS 通用多边委派 MCP 服务器（stdio，零第三方依赖）。
// 由 claude-host.mjs 与 agent-hub.mjs 为允许委派的会话启动，向模型提供：
//   - delegate_to_agent(agent_id, task, description?, model?, effort?, resume_session_id?)：
//     委派给任意已安装 Agent（含同引擎隔离派生），支持多子代理并行、无执行时长上限与上下文续跑
//   - delegate_to_codex(task, description?, model?, effort?, resume_session_id?)：向后兼容快捷委派给 OpenAI Codex
import net from "node:net";

const socketPath = process.env.GALIAIS_DELEGATE_SOCKET;
const token = process.env.GALIAIS_DELEGATE_TOKEN;
const enabled = Boolean(socketPath && token);

const MAX_TASK_CHARS = 100_000;
const MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
const ALLOWED_EFFORTS = new Set(["low", "medium", "high", "xhigh", "max"]);

const optionalSubagentProperties = {
  description: {
    type: "string",
    description: "简短的任务标题（3-12 个字），用于时间线卡片和子会话命名（可选）",
  },
  model: {
    type: "string",
    description: "可选：为本次子代理指定模型 ID（留空则沿用目标 Agent 默认模型）",
  },
  effort: {
    type: "string",
    enum: ["low", "medium", "high", "xhigh", "max"],
    description: "可选：为本次子代理指定推理强度（low / medium / high / xhigh / max）",
  },
  resume_session_id: {
    type: "string",
    description: "可选：传入此前由本会话派生的子代理 session_id，以复用其完整上下文继续追问或迭代",
  },
};

const tools = [
  {
    name: "delegate_to_agent",
    description: "把一个独立、边界清晰的子任务委派给指定的本地 Agent（如 codex、claude、antigravity；支持同引擎隔离派生与多子代理并行执行，无总时长限制）。可指定简洁标题、模型、推理强度，或通过 resume_session_id 复用已有子代理上下文。",
    inputSchema: {
      type: "object",
      properties: {
        agent_id: {
          type: "string",
          description: "目标 Agent 标识，例如 codex、claude、antigravity",
        },
        task: {
          type: "string",
          description: "完整、可独立执行的任务描述，包括目标、约束和验收方式",
        },
        ...optionalSubagentProperties,
      },
      required: ["agent_id", "task"],
      additionalProperties: false,
    },
  },
  {
    name: "delegate_to_codex",
    description: "把一个独立、边界清晰的子任务交给 OpenAI Codex 在同一工作区完成，并返回它的最终回答（支持多子代理并行、无总时长限制，可指定模型/推理强度或续跑已有子代理）。不要用于简单问题。",
    inputSchema: {
      type: "object",
      properties: {
        task: {type: "string", description: "完整、可独立执行的任务描述，包括目标、约束和验收方式"},
        ...optionalSubagentProperties,
      },
      required: ["task"],
      additionalProperties: false,
    },
  },
];

function send(packet) { process.stdout.write(JSON.stringify(packet) + "\n"); }

// 默认不设墙钟超时上限（0），仅当显式配置正数 GALIAIS_DELEGATE_TIMEOUT_MS 时启用。
const rawTimeoutEnv = Number(process.env.GALIAIS_DELEGATE_TIMEOUT_MS);
const DELEGATE_TIMEOUT_MS = Number.isFinite(rawTimeoutEnv) && rawTimeoutEnv > 0 ? Math.max(1_000, rawTimeoutEnv) : 0;

function optionalCleanString(raw, maxLen) {
  if (typeof raw !== "string") return undefined;
  const clean = raw.trim();
  return clean ? clean.slice(0, maxLen) : undefined;
}

function delegate(payload) {
  return new Promise((resolve) => {
    const connection = net.createConnection(socketPath);
    let buffer = "";
    let settled = false;
    const finish = (value) => {
      if (!settled) {
        settled = true;
        if (timer) clearTimeout(timer);
        connection.destroy();
        resolve(value);
      }
    };
    const timer = DELEGATE_TIMEOUT_MS > 0
      ? setTimeout(() => finish({ok: false, text: "委派等待超时，已中止本次等待"}), DELEGATE_TIMEOUT_MS)
      : null;
    connection.setEncoding("utf8");
    connection.once("connect", () => connection.write(JSON.stringify({token, ...payload}) + "\n"));
    connection.on("data", (chunk) => {
      buffer += chunk;
      if (Buffer.byteLength(buffer, "utf8") > MAX_RESPONSE_BYTES) { finish({ok: false, text: "委派结果超过限制"}); return; }
      const end = buffer.indexOf("\n");
      if (end < 0) return;
      try { const reply = JSON.parse(buffer.slice(0, end)); finish({ok: reply.ok === true, text: String(reply.text ?? "")}); }
      catch { finish({ok: false, text: "委派结果格式无效"}); }
    });
    connection.once("error", (error) => finish({ok: false, text: "无法连接委派通道：" + error.message}));
    connection.once("close", () => finish({ok: false, text: "委派通道已关闭"}));
  });
}

async function handle(message) {
  const {id, method, params} = message;
  if (id === undefined) return;
  try {
    if (method === "initialize") {
      send({jsonrpc: "2.0", id, result: {protocolVersion: params?.protocolVersion ?? "2025-06-18", capabilities: {tools: {}}, serverInfo: {name: "galiais", version: "1.2.0"}}});
    } else if (method === "ping") {
      send({jsonrpc: "2.0", id, result: {}});
    } else if (method === "tools/list") {
      send({jsonrpc: "2.0", id, result: {tools: enabled ? tools : []}});
    } else if (method === "tools/call") {
      if (!enabled) throw Object.assign(new Error("此会话未启用委派"), {code: -32602});
      const name = params?.name;
      if (name !== "delegate_to_codex" && name !== "delegate_to_agent") {
        throw Object.assign(new Error("Unknown tool"), {code: -32602});
      }
      const args = params?.arguments && typeof params.arguments === "object" ? params.arguments : {};
      const targetAgent = name === "delegate_to_agent" ? String(args.agent_id ?? "").trim().toLowerCase() : "codex";
      const task = args.task;
      if (!targetAgent || !/^[a-z0-9_-]{1,48}$/.test(targetAgent)) throw Object.assign(new Error("Invalid agent_id"), {code: -32602});
      if (typeof task !== "string" || !task.trim() || task.length > MAX_TASK_CHARS) throw Object.assign(new Error("Invalid task"), {code: -32602});
      const description = optionalCleanString(args.description, 120);
      const model = optionalCleanString(args.model, 120);
      const rawEffort = optionalCleanString(args.effort, 16)?.toLowerCase();
      if (rawEffort !== undefined && !ALLOWED_EFFORTS.has(rawEffort)) {
        throw Object.assign(new Error("Invalid effort: expected low, medium, high, xhigh, or max"), {code: -32602});
      }
      const resumeSessionId = optionalCleanString(args.resume_session_id, 128);
      if (resumeSessionId !== undefined && !/^[a-zA-Z0-9._-]{1,128}$/.test(resumeSessionId)) {
        throw Object.assign(new Error("Invalid resume_session_id"), {code: -32602});
      }
      const result = await delegate({
        targetAgent,
        task,
        ...(description ? {description} : {}),
        ...(model ? {model} : {}),
        ...(rawEffort ? {effort: rawEffort} : {}),
        ...(resumeSessionId ? {resumeSessionId} : {}),
      });
      send({jsonrpc: "2.0", id, result: {content: [{type: "text", text: result.text || "（没有返回文字结果）"}], isError: !result.ok}});
    } else {
      throw Object.assign(new Error("Method not found"), {code: -32601});
    }
  } catch (error) {
    send({jsonrpc: "2.0", id, error: {code: error.code ?? -32603, message: error.message}});
  }
}

let input = "";
process.stdin.setEncoding("utf8");
process.stdin.on("data", (chunk) => {
  input += chunk;
  if (input.length > 8 * 1024 * 1024) process.exit(1);
  let end;
  while ((end = input.indexOf("\n")) >= 0) {
    const line = input.slice(0, end).trim();
    input = input.slice(end + 1);
    if (!line) continue;
    let message;
    try { message = JSON.parse(line); } catch { continue; }
    handle(message);
  }
});
process.stdin.once("end", () => process.exit(0));
