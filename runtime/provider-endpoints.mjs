const protocols = ["openai_responses", "openai_chat", "anthropic_messages", "google_gemini"];
const generationEndpoint = /\/models\/[^/]+:(?:streamGenerateContent|generateContent|countTokens)$/i;
const completionEndpoint = /\/(?:chat\/completions|responses|messages|models)$/i;

export function providerApiRoot(address) {
  const url = new URL(address);
  url.pathname = url.pathname.replace(/\/+$/, "").replace(generationEndpoint, "").replace(completionEndpoint, "");
  return url.toString().replace(/\/+$/, "");
}

export function normalizeProviderEndpoint(address, protocol) {
  if (!protocols.includes(protocol)) return address;
  const url = new URL(address);
  if (!url.pathname || url.pathname === "/") {
    url.pathname = protocol === "google_gemini" ? "/v1beta" : "/v1";
  }
  return url.toString().replace(/\/+$/, "");
}

function endpoint(base, protocol, models = false) {
  const suffix = models ? "/models" : protocol === "openai_responses" ? "/responses"
    : protocol === "openai_chat" ? "/chat/completions" : "/messages";
  return base + (protocol === "anthropic_messages" && !base.endsWith("/v1") ? "/v1" : "") + suffix;
}

async function readProbeJson(response) {
  if (!/\bjson\b/i.test(response.headers.get("content-type") || "")) {
    await response.body?.cancel();
    return null;
  }
  const reader = response.body?.getReader();
  if (!reader) return null;
  const chunks = [];
  let size = 0;
  try {
    for (;;) {
      const {value, done} = await reader.read();
      if (done) break;
      size += value.byteLength;
      if (size > 1024 * 1024) { await reader.cancel(); return null; }
      chunks.push(value);
    }
    return JSON.parse(Buffer.concat(chunks).toString("utf8"));
  } catch { return null; }
  finally { reader.releaseLock(); }
}

function modelIds(data, protocol) {
  const list = protocol === "google_gemini" ? data?.models : data?.data;
  if (!Array.isArray(list)) return null;
  if (protocol === "google_gemini" && !list.some(m => typeof m?.name === "string" && m.name.startsWith("models/"))) return null;
  return [...new Set(list.filter(m => protocol !== "google_gemini" || !Array.isArray(m.supportedGenerationMethods)
      || m.supportedGenerationMethods.includes("generateContent"))
    .map(m => typeof m === "string" ? m : (m?.id || m?.name || ""))
    .filter(m => typeof m === "string" && m).map(m => m.replace(/^models\//, "")))].sort();
}

/** Probe API validation responses without sending a prompt or selecting a billable model. */
export async function detectProviderEndpoint(provider, request, {timeoutMs = 18000, attemptTimeoutMs = 4000} = {}) {
  const started = Date.now();
  const totalSignal = AbortSignal.timeout(timeoutMs);
  const rawRoot = providerApiRoot(provider.baseUrl);
  const hasVersion = /\/v\d+(?:beta\d*|alpha\d*)?$/.test(new URL(rawRoot).pathname);
  const roots = [...new Set([rawRoot, ...(!hasVersion ? [rawRoot + "/v1", rawRoot + "/v1beta"] : [])])];
  const ordered = [...new Set([provider.protocol, ...protocols])].filter(p => protocols.includes(p));
  const observed = new Set();
  const outcomes = [];
  const get = async (candidate, url, method) => {
    const parsed = new URL(url);
    for (const [key, value] of Object.entries(provider.queryParams || {})) parsed.searchParams.set(key, String(value));
    const signal = AbortSignal.any([totalSignal, AbortSignal.timeout(attemptTimeoutMs)]);
    const response = await request(candidate, parsed.toString(), {method, signal, ...(method === "POST" ? {body: "{}"} : {})});
    observed.add(response.status);
    const data = await readProbeJson(response);
    return {response, data};
  };
  for (const root of roots) {
    if (totalSignal.aborted) break;
    // At most four protocol checks at once; no key-pool cooldown or usage state is changed.
    const results = await Promise.all(ordered.map(async protocol => {
      const defaults = protocol === "anthropic_messages" ? ["x-api-key", "bearer"]
        : protocol === "google_gemini" ? ["x-goog-api-key"] : ["bearer"];
      const authModes = provider.apiKey ? [...new Set([provider.authMode, ...defaults])].filter(mode => mode !== "none") : ["none"];
      for (const authMode of authModes) {
        if (totalSignal.aborted) return null;
        const candidate = {...provider, protocol, baseUrl: root, authMode};
        const isGemini = protocol === "google_gemini";
        try {
          const {response, data} = await get(candidate, endpoint(root, protocol, isGemini), isGemini ? "GET" : "POST");
          if ([401, 403].includes(response.status)) continue;
          if (isGemini && response.ok) {
            const models = modelIds(data, protocol);
            if (models !== null) return {...candidate, models};
          }
          const message = String(data?.error?.message || "");
          if (!isGemini && [400, 422].includes(response.status) && data?.error &&
              /\b(model|messages|input|contents|max_tokens)\b/i.test(message) &&
              /required|missing|must|provide|specify|empty|必填|缺少|不能为空/i.test(message)) {
            return {...candidate, models: []};
          }
          return null;
        } catch (error) { outcomes.push(error?.name || "Error"); return null; }
      }
      return null;
    }));
    const found = results.find(Boolean);
    if (found) {
      // Preserve root endpoints that genuinely work without an API version prefix.
      let models = found.models;
      if (!models.length && !totalSignal.aborted) {
        try {
          const {response, data} = await get(found, endpoint(found.baseUrl, found.protocol, true), "GET");
          if (response.ok) models = modelIds(data, found.protocol) || [];
        } catch { /* Some services do not expose a model list. */ }
      }
      const baseUrl = new URL(found.baseUrl).pathname.replace(/\/+$/, "") ? found.baseUrl
        : endpoint(found.baseUrl, found.protocol, found.protocol === "google_gemini");
      return {protocol: found.protocol, baseUrl, authMode: found.authMode, models, latencyMs: Date.now() - started};
    }
  }
  if (observed.has(401) || observed.has(403)) throw new Error("自动识别未通过认证，请检查 API Key 或认证方式");
  if (observed.has(429)) throw new Error("服务商限制了检测请求，请稍后重试");
  if (totalSignal.aborted || outcomes.includes("TimeoutError")) throw new Error("服务商自动识别超时，请检查地址和网络连接");
  throw new Error("未识别到可用的模型接口，请检查 API 地址，或手动选择协议并填写服务商提供的接口路径");
}
