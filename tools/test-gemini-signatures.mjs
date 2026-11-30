import assert from "node:assert/strict";
import {Readable} from "node:stream";
import {
  isGeminiBase64, encodeGeminiSignature, decodeGeminiSignature,
  protectGeminiResponseSignatures, restoreGeminiRequestSignatures, protectGeminiResponse,
} from "../runtime/gemini-signatures.mjs";
import {parseSse} from "../runtime/provider-translators.mjs";

const opaque = "signed-payload==#relay/route:42";
const encoded = encodeGeminiSignature(opaque);
assert(isGeminiBase64(encoded));
assert.equal(decodeGeminiSignature(encoded), opaque);
assert.equal(encodeGeminiSignature(encoded), encoded);
for (const valid of ["", "c2lnbmVk", "YQ==", "YWI=", "YQ==\r\n"]) {
  assert(isGeminiBase64(valid));
  assert.equal(encodeGeminiSignature(valid), valid);
  assert.equal(decodeGeminiSignature(valid), valid);
}
for (const invalid of [opaque, "YQ", "a===", "Y Q==", "=YQ=", "____", "中文", "\ud800"]) {
  assert(!isGeminiBase64(invalid));
  assert.equal(decodeGeminiSignature(encodeGeminiSignature(invalid)), invalid);
}
// An opaque signature resembling our envelope must not be decoded if corrupted.
const corrupt = Buffer.from(Buffer.from(encoded, "base64").toString("utf8").replace("route:42", "route:43")).toString("base64");
assert.equal(decodeGeminiSignature(corrupt), corrupt);

const body = {
  candidates: [{index: 0, content: {role: "model", parts: [
    {text: "Thought 中文", thought: true, thoughtSignature: opaque},
    {functionCall: {name: "lookup", args: {q: "query"}}, thoughtSignature: "c2lnbmVk"},
  ]}, finishReason: "STOP"}],
  usageMetadata: {promptTokenCount: 10, candidatesTokenCount: 5},
};
const snapshot = structuredClone(body);
const protectedBody = protectGeminiResponseSignatures(body);
assert.deepEqual(body, snapshot, "Response protection must not mutate the original response");
assert.equal(protectedBody.candidates[0].content.parts[0].thoughtSignature, encoded);
assert.equal(protectedBody.candidates[0].content.parts[1].thoughtSignature, "c2lnbmVk");
const request = {contents: [protectedBody.candidates[0].content], systemInstruction: {parts: [{text: "Keep context"}]}};
const restored = restoreGeminiRequestSignatures(request);
assert.deepEqual(restored.contents, [body.candidates[0].content]);
assert.equal(request.contents[0].parts[0].thoughtSignature, encoded, "Restoration must not mutate retry/failover history");
assert.deepEqual(restoreGeminiRequestSignatures({generateContentRequest: request}).generateContentRequest, restored);
assert.equal(protectGeminiResponseSignatures(snapshot.candidates[0].content), snapshot.candidates[0].content);

for (const newline of ["\n", "\r\n", "\r"]) {
  const data = JSON.stringify(body, null, 2).split("\n").map(line => `data: ${line}`).join(newline);
  const frame = `: upstream heartbeat${newline}event: message${newline}id: frame-1${newline}retry: 1000${newline}${data}${newline}${newline}`;
  const bytes = Buffer.from(frame);
  // Deliberately split Unicode characters, CRLF pairs and data prefixes across HTTP chunks.
  const chunks = Array.from({length: Math.ceil(bytes.length / 7)}, (_, i) => bytes.subarray(i * 7, (i + 1) * 7));
  const upstream = new Response(Readable.toWeb(Readable.from(chunks)), {headers: {"content-type": "text/event-stream", "content-length": String(bytes.length), "x-request-id": "fixture"}});
  upstream.providerStreamed = false;
  const output = await protectGeminiResponse(upstream);
  assert.equal(output.providerStreamed, false);
  assert.equal(output.headers.get("content-length"), null);
  assert.equal(output.headers.get("x-request-id"), "fixture");
  const raw = await output.text();
  for (const metadata of [": upstream heartbeat", "event: message", "id: frame-1", "retry: 1000"]) assert(raw.includes(metadata));
  // parseSse accepts LF/CRLF. Normalize lone CR only for this assertion.
  const events = [];
  for await (const event of parseSse(new Response(raw.replace(/\r\n|\r/g, "\n")).body)) events.push(event);
  assert.equal(events.length, 1);
  assert.deepEqual(JSON.parse(events[0].data), protectedBody);
}

const json = await protectGeminiResponse(new Response(JSON.stringify(body), {headers: {"content-type": "application/json", etag: "stale"}}));
assert.deepEqual(await json.json(), protectedBody);
assert.equal(json.headers.get("etag"), null);
const failure = new Response('{"error":{"code":429,"message":"Rate limited"}}', {status: 429, headers: {"content-type": "application/json"}});
assert.equal(await protectGeminiResponse(failure), failure);
const errorFrame = 'data: {"error":{"code":400,"message":"Invalid request"}}\n\ndata: [DONE]\n\n';
assert.equal(await (await protectGeminiResponse(new Response(errorFrame, {headers: {"content-type": "text/event-stream"}}))).text(), errorFrame);
const unterminated = `data: ${JSON.stringify(body)}`;
assert.equal(await (await protectGeminiResponse(new Response(unterminated, {headers: {"content-type": "text/event-stream"}}))).text(), `data: ${JSON.stringify(protectedBody)}`);
const oversized = await protectGeminiResponse(new Response("data: " + "x".repeat(8 * 1024 * 1024), {headers: {"content-type": "text/event-stream"}}));
await assert.rejects(oversized.text(), /frame exceeded 8 MB/);
let cancelled = false;
const cancellable = new Response(new ReadableStream({pull(c) { c.enqueue(Buffer.from(`data: ${JSON.stringify(body)}\n\n`)); }, cancel() { cancelled = true; }}), {headers: {"content-type": "text/event-stream"}});
const reader = (await protectGeminiResponse(cancellable)).body.getReader();
await reader.read(); await reader.cancel();
for (let i = 0; i < 20 && !cancelled; i++) await new Promise(resolve => setTimeout(resolve, 5));
assert(cancelled, "Cancelling the client must release the upstream response");
console.log("Gemini signatures: opaque routing signatures, immutable history, fragmented transport and cancellation passed.");
