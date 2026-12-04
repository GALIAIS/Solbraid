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
const ALLOWED_EFFORTS = new Set(["inherit", "none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra"]);

const optionalSubagentProperties = {
  description: {
    type: "string",
    description: "简短的任务标题（3-12 个字），用于时间线卡片和子会话命名（可选）",
  },
  model: {
    type: "string",
    description: "可选：模型 ID；省略时继承父会话或用户配置，跨引擎时用目标默认，续跑时保留子会话模型",
  },
  effort: {
    type: "string",
    enum: ["inherit", "none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra"],
    description: "可选：推理强度，必须受所选模型支持；省略或 inherit 遵循继承配置",
  },
  resume_session_id: {
    type: "string",
    description: "可选：传入此前由本会话派生的子代理 session_id，以复用其完整上下文继续追问或迭代",
  },
};

const tools = [
  {
    name: "delegate_to_agent",
    description: "把一个独立、边界清晰的子任务委派给子代理在当前工作区完成并返回结果（支持多子代理并行、无总时长限制）。省略 agent_id 或传 \"inherit\" 时默认继承当前父会话的 Agent、模型与推理强度（或沿用用户设置的默认子代理）；也可显式指定 codex、claude、antigravity 与 model/effort，或用 resume_session_id 续跑已有子代理。",
    inputSchema: {
      type: "object",
      properties: {
        agent_id: {
          type: "string",
          description: "可选：目标 Agent 标识（如 codex、claude、antigravity；留空或传 inherit 则默认继承父会话 Agent 与模型）",
        },
        task: {
          type: "string",
          description: "完整、可独立执行的任务描述，包括目标、约束和验收方式",
        },
        ...optionalSubagentProperties,
      },
      required: ["task"],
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

function optionalCleanString(raw, maxLen, field) {
  if (raw === undefined) return undefined;
  if (typeof raw !== "string" || raw.trim().length > maxLen) {
    throw Object.assign(new Error(`Invalid ${field}`), {code: -32602});
  }
  return raw.trim() || undefined;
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
      if (name === "delegate_to_agent" && args.agent_id != null &&
          (typeof args.agent_id !== "string" || args.agent_id.trim().length > 48)) {
        throw Object.assign(new Error("Invalid agent_id"), {code: -32602});
      }
      const rawAgentId = name === "delegate_to_agent" ? optionalCleanString(args.agent_id, 48, "agent_id")?.toLowerCase() : "codex";
      const targetAgent = (!rawAgentId || rawAgentId === "inherit" || rawAgentId === "self") ? "" : rawAgentId;
      const task = args.task;
      if (targetAgent && !/^[a-z0-9_-]{1,48}$/.test(targetAgent)) throw Object.assign(new Error("Invalid agent_id"), {code: -32602});
      if (typeof task !== "string" || !task.trim() || task.length > MAX_TASK_CHARS) throw Object.assign(new Error("Invalid task"), {code: -32602});
      const description = optionalCleanString(args.description, 120, "description");
      const model = optionalCleanString(args.model, 120, "model");
      const rawEffort = optionalCleanString(args.effort, 16, "effort")?.toLowerCase();
      if (rawEffort !== undefined && !ALLOWED_EFFORTS.has(rawEffort)) {
        throw Object.assign(new Error("Invalid effort: expected " + [...ALLOWED_EFFORTS].join(", ")), {code: -32602});
      }
      const resumeSessionId = optionalCleanString(args.resume_session_id, 128, "resume_session_id");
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
