// Keep the local streaming client alive while a nonstreaming provider computes
// its complete response. Empty SSE lines carry no model output or token usage.
const waiting = new WeakMap();
export const PROVIDER_HEARTBEAT_MS = 15_000;

export function keepProviderConnectionAlive(res, intervalMs = PROVIDER_HEARTBEAT_MS) {
  if (waiting.has(res) || res.headersSent || res.destroyed || res.writableEnded) return;
  const state = {committed: false, stop: null};
  const timer = setInterval(() => {
    if (res.destroyed || res.writableEnded) { state.stop(); return; }
    if (!res.headersSent) res.writeHead(200, {"Content-Type": "text/event-stream; charset=utf-8", "Cache-Control": "no-cache", "Connection": "keep-alive"});
    // Antigravity rejects SSE comments and splits events on double LF. Emit a
    // complete empty event: a single LF leaves an unmatched prefix before the
    // next data frame whenever the number of heartbeats is odd.
    res.write("\n\n");
  }, intervalMs);
  timer.unref?.();
  state.stop = () => {
    clearInterval(timer);
    res.off("close", state.stop);
    res.off("finish", state.stop);
  };
  waiting.set(res, state);
  res.once("close", state.stop);
  res.once("finish", state.stop);
}

export function canRetryProviderResponse(res) {
  return !res.destroyed && !res.writableEnded && (!res.headersSent || waiting.get(res)?.committed === false);
}

// A real response commits the selected provider and stops heartbeats before any
// raw upstream chunks are forwarded, so heartbeats cannot split an SSE frame.
export function startProviderStream(res, status = 200, headers = {}) {
  const state = waiting.get(res);
  if (state) { state.committed = true; state.stop(); }
  if (!res.headersSent) res.writeHead(status, {"Content-Type": "text/event-stream; charset=utf-8", "Cache-Control": "no-cache", ...headers});
}

// Keep an already-open SSE response alive during silent upstream reasoning pauses
// without ever splitting an in-flight SSE data line.
export function createStreamIdleHeartbeat(res, {intervalMs = PROVIDER_HEARTBEAT_MS, payload = "\n\n"} = {}) {
  let atBoundary = true;
  let tail = "";
  let timer = null;
  let stopped = false;
  const reset = () => {
    if (timer) clearTimeout(timer);
    if (stopped || res.destroyed || res.writableEnded) return;
    timer = setTimeout(() => {
      timer = null;
      if (stopped || res.destroyed || res.writableEnded) return;
      if (res.headersSent && atBoundary) {
        try { res.write(payload); } catch { stop(); return; }
      }
      reset();
    }, intervalMs);
    timer.unref?.();
  };
  const stop = () => {
    if (stopped) return;
    stopped = true;
    if (timer) clearTimeout(timer);
    timer = null;
    res.off("close", stop);
    res.off("finish", stop);
  };
  res.once("close", stop);
  res.once("finish", stop);
  reset();
  return {
    touch(chunkText = "\n\n") {
      if (stopped) return;
      if (typeof chunkText === "string" && chunkText.length > 0) {
        tail = (tail + chunkText).slice(-4);
        atBoundary = tail.endsWith("\n\n") || tail.endsWith("\r\n\r\n");
      }
      reset();
    },
    stop,
  };
}

export function providerErrorMessage(error) {
  const descriptions = {
    UND_ERR_CONNECT_TIMEOUT: "连接上游超时", UND_ERR_HEADERS_TIMEOUT: "等待上游响应头超时",
    UND_ERR_BODY_TIMEOUT: "读取上游响应超时", UND_ERR_SOCKET: "上游连接提前关闭",
    ECONNRESET: "上游连接被重置", ECONNREFUSED: "上游拒绝连接", ECONNABORTED: "网络连接被中断",
    EPIPE: "上游管道提前关闭", ENETUNREACH: "网络不可达", EHOSTUNREACH: "无法路由到上游主机",
    ERR_STREAM_PREMATURE_CLOSE: "流式连接提前关闭", HPE_INVALID_EOF_STATE: "上游响应提前结束",
    ENOTFOUND: "无法解析上游域名", EAI_AGAIN: "上游域名解析暂时失败",
    ETIMEDOUT: "连接上游超时", CERT_HAS_EXPIRED: "上游 TLS 证书已过期",
    UNABLE_TO_VERIFY_LEAF_SIGNATURE: "无法验证上游 TLS 证书",
  };
  const details = new Set();
  const visit = (value, depth = 0) => {
    if (!value || depth > 4) return;
    if (Object.hasOwn(descriptions, value.code)) details.add(`${value.code}：${descriptions[value.code]}`);
    visit(value.cause, depth + 1);
    if (Array.isArray(value.errors)) value.errors.slice(0, 8).forEach(e => visit(e, depth + 1));
  };
  visit(error);
  return `${error?.message || String(error)}${details.size ? ` · ${[...details].join("；")}` : ""}`;
}
