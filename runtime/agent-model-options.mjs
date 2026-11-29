export const REASONING_EFFORTS = ["low", "medium", "high", "xhigh", "max"];

// Custom models use the gateway's upstream capabilities, not agy's built-in model catalog.
// Carry the selection in the local route so concurrent sessions and later turns cannot race.
export function agyModelOptions(env, effort, customProvider) {
  const nextEnv = {...env};
  if (!effort) return {env: nextEnv, args: []};
  if (!REASONING_EFFORTS.includes(effort)) throw new Error(`未知推理强度：${effort}`);
  if (!customProvider) return {env: nextEnv, args: ["--effort", effort]};
  for (const key of ["GOOGLE_GEMINI_BASE_URL", "GEMINI_API_BASE_URL", "AGY_LLM_GATEWAY_URL"]) {
    if (!nextEnv[key]) continue;
    const url = new URL(nextEnv[key]);
    if (url.hostname !== "127.0.0.1") throw new Error("自定义模型推理强度需要本地服务商网关");
    url.pathname = url.pathname.replace(/\/$/, "").replace(/\/effort\/[a-z]+$/, "") + `/effort/${effort}`;
    nextEnv[key] = url.toString().replace(/\/$/, "");
  }
  return {env: nextEnv, args: []};
}

export function applyGatewayEffort(body, protocol, effort, model = "") {
  if (!effort) return body;
  if (!REASONING_EFFORTS.includes(effort)) throw new Error(`未知推理强度：${effort}`);
  if (protocol === "openai_responses") return {...body, reasoning: {...body.reasoning, effort}};
  if (protocol === "openai_chat") return {...body, reasoning_effort: effort};
  if (protocol === "anthropic_messages") {
    return {...body, thinking: {type: "adaptive"}, output_config: {...body.output_config, effort}};
  }
  if (protocol === "google_gemini") {
    const thinkingConfig = /gemini-2[.]5/i.test(model)
      ? {thinkingBudget: {low: 1024, medium: 8192, high: 24576, xhigh: 32768, max: -1}[effort], includeThoughts: true}
      : {thinkingLevel: effort, includeThoughts: true};
    return {...body, generationConfig: {...body.generationConfig, thinkingConfig}};
  }
  throw new Error(`协议 ${protocol} 尚未声明推理强度参数`);
}
