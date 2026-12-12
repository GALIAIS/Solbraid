import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {
  DEFAULT_SOLBRAID_ARTIFACTS_PROMPT,
  resolveControlBaseEngine,
  defaultAgentControlProfile,
  normalizeAgentControlProfile,
  readAgentControlProfileSync,
  computeAgentControlFingerprint,
  writeAgentControlProfile,
  resetAgentControlProfile,
  resolveCustomSystemPromptTextSync,
  applyRuntimeEnvOverrides,
  stripXmlPromptBlocks,
  applyPromptTextTransform,
  hasActiveWireOverrides,
  applyAgentControlToWireHeaders,
  applyAgentControlToWirePayload,
  buildCodexLaunchArgs,
  applyCodexRpcOverrides,
  buildAgySessionMeta,
  recordCapturedWireSnapshot,
  clearCapturedWireSnapshot,
  readCapturedWireSnapshot,
  writeGatewayRuntimeSync,
  readGatewayRuntimeSync,
} from "../runtime/agent-control.mjs";

const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "solbraid-agent-control-"));

try {
  // 1) Engine resolution & default factory behavior (disabled = no-op)
  assert.equal(resolveControlBaseEngine("codex"), "codex");
  assert.equal(resolveControlBaseEngine("cx_work"), "codex");
  assert.equal(resolveControlBaseEngine("cc_team"), "claude");
  assert.equal(resolveControlBaseEngine("ag_pro"), "antigravity");
  assert.equal(resolveControlBaseEngine("pi_lab"), "pi");

  const def = readAgentControlProfileSync("codex", {home: tmpHome});
  assert.equal(def.enabled, false);
  const defFp = computeAgentControlFingerprint(def);
  assert.equal(defFp, computeAgentControlFingerprint(defaultAgentControlProfile()));
  assert.equal(hasActiveWireOverrides(def), false);
  assert.ok(DEFAULT_SOLBRAID_ARTIFACTS_PROMPT.includes("<antArtifact"));

  // Disabled profile must leave wire payloads & RPCs 100% untouched
  const untouchedPayload = {instructions: "builtin", tools: [{name: "Bash"}]};
  const noopWire = applyAgentControlToWirePayload(untouchedPayload, "openai_responses", def, {home: tmpHome});
  assert.equal(noopWire.mutated, false);
  assert.equal(noopWire.body, untouchedPayload);

  // 2) Store persistence, clone fallback, prototype-pollution guard, and reset
  const malicious = JSON.parse('{"enabled":true,"wire":{"bodyPatch":{"__proto__":{"polluted":true},"safe":1}}}');
  const savedRes = await writeAgentControlProfile("codex", malicious, {home: tmpHome});
  const savedCodex = savedRes.profile;
  assert.equal(({}).polluted, undefined);
  assert.equal(savedCodex.enabled, true);
  assert.equal(savedCodex.wire.bodyPatch.safe, 1);
  assert.notEqual(savedRes.fingerprint, defFp);

  // Clone inherits base engine overrides when it has none of its own
  const inheritedClone = readAgentControlProfileSync("cx_myclone", {home: tmpHome});
  assert.equal(inheritedClone.enabled, true);
  assert.equal(inheritedClone.wire.bodyPatch.safe, 1);

  const opts = {home: tmpHome};
  const cloneReset = await resetAgentControlProfile("cx_myclone", opts);
  assert.deepEqual(readAgentControlProfileSync("cx_myclone", opts), cloneReset.profile);
  assert.equal(cloneReset.profile.enabled, false);
  assert.equal((await resetAgentControlProfile("cx_myclone", {...opts, inherit: true})).profile.enabled, true);
  const agents = ["codex", "claude", "pi", "antigravity"];
  await Promise.all(agents.map(id => writeAgentControlProfile(id, {enabled: true}, opts)));
  for (const id of agents) assert.equal(readAgentControlProfileSync(id, opts).enabled, true);
  const resetRes = await resetAgentControlProfile("codex", {home: tmpHome});
  assert.equal(resetRes.profile.enabled, false);

  // 3) External SYSTEM.md file resolution & prompt transforms (strip XML + regex + idempotent append/prepend)
  const sysFile = path.join(tmpHome, ".codex", "SYSTEM.md");
  fs.mkdirSync(path.dirname(sysFile), {recursive: true});
  fs.writeFileSync(sysFile, "CUSTOM_PROMPT_FROM_FILE", "utf8");
  const fileProfile = normalizeAgentControlProfile({
    enabled: true,
    prompt: {mode: "replace", customSystemPromptFile: "~/.codex/SYSTEM.md"},
  });
  assert.equal(resolveCustomSystemPromptTextSync(fileProfile, tmpHome), "CUSTOM_PROMPT_FROM_FILE");

  const xmlSource = "<identity>Built-in ID</identity>\nKeep me\n<guidelines>Secret rules</guidelines>";
  const stripped = stripXmlPromptBlocks(xmlSource, ["identity", "guidelines"]);
  assert.equal(stripped, "Keep me");

  const patchProfile = normalizeAgentControlProfile({
    enabled: true,
    prompt: {
      mode: "append",
      customSystemPrompt: "MY_EXTRA_RULE",
      stripXmlBlocks: ["identity"],
      promptPatches: [
        {find: "Keep me", replace: "Modified body", isRegex: false, enabled: true},
        {find: "foo\\d+", replace: "BAR", isRegex: true, flags: "g", enabled: true},
      ],
    },
  });
  const transformedOnce = applyPromptTextTransform("<identity>x</identity>\nKeep me foo123", patchProfile, tmpHome);
  assert.equal(transformedOnce, "Modified body BAR\n\nMY_EXTRA_RULE");
  // Idempotent append: running transform a second time does not duplicate MY_EXTRA_RULE
  const transformedTwice = applyPromptTextTransform(transformedOnce, patchProfile, tmpHome);
  assert.equal(transformedTwice, transformedOnce);

  // 4) All 4 wire protocols: prompt rewrite, tool filter, sampling, bodyPatch, deleteBodyKeys, headers
  const fullWireProfile = normalizeAgentControlProfile({
    enabled: true,
    prompt: {
      mode: "append",
      customSystemPrompt: "APPEND_TAG",
      stripBillingHeader: true,
      stripXmlBlocks: ["artifacts"],
    },
    tools: {mode: "blocklist", disallowedTools: ["WebSearch", "mcp__bad__*"]},
    wire: {
      temperature: 0.3,
      topP: 0.85,
      topK: 40,
      maxOutputTokens: 4096,
      stopSequences: ["STOP_NOW"],
      toolChoice: "auto",
      parallelToolCalls: false,
      extraHeaders: {"x-custom-hdr": "ok", Authorization: "Bearer HACKED"},
      removeHeaders: ["x-unwanted", "x-api-key"],
      bodyPatch: {custom_nested: {flag: true}},
      deleteBodyKeys: ["metadata.drop_me"],
    },
  });

  // 4a) Anthropic Messages (billing header strip + blocklist + parallelToolCalls -> disable_parallel_tool_use)
  const antIn = {
    model: "claude-opus-4-6",
    system: [
      {type: "text", text: "x-anthropic-billing-header: cc_version=2.1"},
      {type: "text", text: "Core prompt <artifacts>drop</artifacts>"},
    ],
    tools: [{name: "Read"}, {name: "WebSearch"}, {name: "mcp__bad__exec"}],
    metadata: {drop_me: "yes", keep: 1},
  };
  const antOut = applyAgentControlToWirePayload(antIn, "anthropic_messages", fullWireProfile, {home: tmpHome});
  assert.equal(antOut.mutated, true);
  assert.equal(antOut.body.system.length, 2);
  assert.ok(!antOut.body.system.some(b => b.text.includes("billing-header")));
  assert.ok(!antOut.body.system[0].text.includes("<artifacts>"));
  assert.equal(antOut.body.system[1].text, "APPEND_TAG");
  assert.deepEqual(antOut.effectiveToolNames, ["Read"]);
  assert.equal(antOut.body.max_tokens, 4096);
  assert.equal(antOut.body.tool_choice.disable_parallel_tool_use, true);
  assert.equal(antOut.body.custom_nested.flag, true);
  assert.equal(antOut.body.metadata.drop_me, undefined);
  assert.equal(antOut.body.metadata.keep, 1);

  // 4b) OpenAI Responses (deduplicates custom prompt already injected via Codex developerInstructions)
  const respIn = {
    model: "gpt-5.4",
    instructions: "Codex core",
    input: [{role: "developer", content: "APPEND_TAG"}],
    tools: [{type: "function", name: "shell"}, {type: "function", name: "WebSearch"}],
  };
  const respOut = applyAgentControlToWirePayload(respIn, "openai_responses", fullWireProfile, {home: tmpHome});
  assert.equal(respOut.body.instructions, "Codex core"); // NOT duplicated!
  assert.deepEqual(respOut.effectiveToolNames, ["shell"]);
  assert.equal(respOut.body.max_output_tokens, 4096);
  assert.equal(respOut.body.parallel_tool_calls, false);

  // 4c) Google Gemini (Antigravity CloudCode)
  const gemIn = {
    systemInstruction: {role: "user", parts: [{text: "Agy core <artifacts>hidden</artifacts>"}]},
    tools: [{functionDeclarations: [{name: "run_command"}, {name: "WebSearch"}]}],
    contents: [{role: "user", parts: [{text: "hi"}]}],
  };
  const gemOut = applyAgentControlToWirePayload(gemIn, "google_gemini", fullWireProfile, {home: tmpHome});
  assert.ok(gemOut.effectiveSystemPrompt.includes("Agy core"));
  assert.ok(!gemOut.effectiveSystemPrompt.includes("<artifacts>"));
  assert.ok(gemOut.effectiveSystemPrompt.includes("APPEND_TAG"));
  assert.deepEqual(gemOut.effectiveToolNames, ["run_command"]);
  assert.equal(gemOut.body.generationConfig.maxOutputTokens, 4096);
  assert.equal(gemOut.body.toolConfig.functionCallingConfig.mode, "AUTO");

  // 4d) OpenAI Chat
  const chatIn = {
    model: "gpt-4o",
    messages: [{role: "system", content: "Chat sys"}, {role: "user", content: "hi"}],
    tools: [{type: "function", function: {name: "bash"}}, {type: "function", function: {name: "WebSearch"}}],
  };
  const chatOut = applyAgentControlToWirePayload(chatIn, "openai_chat", fullWireProfile, {home: tmpHome});
  assert.equal(chatOut.body.messages[0].role, "system");
  assert.ok(chatOut.body.messages[0].content.includes("APPEND_TAG"));
  assert.deepEqual(chatOut.effectiveToolNames, ["bash"]);
  assert.equal(chatOut.body.max_completion_tokens, 4096);

  // 4e) Wire headers: adds safe custom header, deletes non-sensitive header, protects auth headers
  const hdrs = {Authorization: "Bearer REAL", "x-api-key": "REAL_KEY", "x-unwanted": "1"};
  applyAgentControlToWireHeaders(hdrs, fullWireProfile);
  assert.equal(hdrs.Authorization, "Bearer REAL");
  assert.equal(hdrs["x-api-key"], "REAL_KEY");
  assert.equal(hdrs["x-unwanted"], undefined);
  assert.equal(hdrs["x-custom-hdr"], "ok");

  // 5) Codex launch args + RPC overrides (including official passthrough URL with agentId)
  const codexCtrl = normalizeAgentControlProfile({
    enabled: true,
    prompt: {mode: "replace", customSystemPrompt: "PURE_CODEX", developerInstructions: "DEV_NOTE", planModeInstructions: "MY_PLAN", compactPrompt: "MY_COMPACT"},
    injections: {
      codexSandboxMode: "workspace-write",
      codexIncludePermissionsInstructions: false,
      codexIncludeEnvironmentContextTime: false,
      codexVerbosity: "low",
      codexContextWindow: 512000,
      codexFeatures: {web_search_request: false},
    },
    tools: {disableDynamicDelegationTools: true},
    runtime: {extraCliArgs: ["-c", "custom_flag=1"], extraEnv: {FOO: "BAR"}, unsetEnv: ["REMOVE_ME"]},
    wire: {enableForOfficial: true},
  });
  const baseArgs = ["-c", 'sandbox_mode="danger-full-access"', "app-server", "--listen", "stdio://"];
  const builtArgs = buildCodexLaunchArgs(baseArgs, codexCtrl);
  assert.ok(builtArgs.includes('sandbox_mode="workspace-write"'));
  assert.ok(builtArgs.includes("include_permissions_instructions=false"));
  assert.ok(builtArgs.includes("model_context_window=512000"));
  assert.ok(builtArgs.includes("custom_flag=1"));
  assert.ok(builtArgs.indexOf("custom_flag=1") < builtArgs.indexOf("app-server"));

  const envObj = {REMOVE_ME: "old", KEEP: "1"};
  applyRuntimeEnvOverrides(envObj, codexCtrl);
  assert.equal(envObj.FOO, "BAR");
  assert.equal(envObj.REMOVE_ME, undefined);
  assert.equal(envObj.KEEP, "1");

  const startRpc = applyCodexRpcOverrides(
    {id: 1, method: "thread/start", params: {dynamicTools: [{name: "delegate"}]}},
    codexCtrl,
    {home: tmpHome, gatewayEndpoint: {port: 19999, token: "a".repeat(64)}, agentId: "cx_demo"},
  );
  assert.equal(startRpc.params.baseInstructions, "PURE_CODEX");
  assert.equal(startRpc.params.developerInstructions, "DEV_NOTE");
  assert.equal(startRpc.params.sandbox, "workspace-write");
  assert.deepEqual(startRpc.params.dynamicTools, []);
  assert.equal(startRpc.params.config.include_permissions_instructions, false);
  assert.equal(
    startRpc.params.config.openai_base_url,
    `http://127.0.0.1:19999/passthrough/codex-openai/${"a".repeat(64)}/agent/cx_demo`,
  );

  const turnRpc = applyCodexRpcOverrides(
    {id: 2, method: "turn/start", params: {collaborationMode: {mode: "plan", settings: {}}, sandboxPolicy: {type: "dangerFullAccess"}}},
    codexCtrl,
    {home: tmpHome},
  );
  assert.equal(turnRpc.params.collaborationMode.settings.developer_instructions, "MY_PLAN");
  assert.equal(turnRpc.params.sandboxPolicy.type, "workspaceWrite");

  // 6) Antigravity ACP _meta builder
  const agyCtrl = normalizeAgentControlProfile({
    enabled: true,
    prompt: {mode: "append", customSystemPrompt: "AGY_EXTRA", developerInstructions: "AGY_DEV"},
    injections: {agyAutoReview: false, agyCustomMeta: {traceMode: "minimal"}},
  });
  const agyMeta = buildAgySessionMeta(agyCtrl, tmpHome);
  assert.equal(agyMeta.antigravity.autoReview, false);
  assert.equal(agyMeta.antigravity.traceMode, "minimal");
  assert.equal(agyMeta.antigravity.systemPrompt.append, "AGY_DEV\n\nAGY_EXTRA");

  // 7) Live wire capture snapshot + gateway runtime file round-trip
  recordCapturedWireSnapshot("antigravity", {originalSystemPrompt: "private"}, opts);
  assert.equal(readCapturedWireSnapshot("antigravity", opts), null);
  await writeAgentControlProfile("antigravity", {enabled: true, captureEnabled: true}, opts);
  recordCapturedWireSnapshot("antigravity", {
    protocol: "google_gemini",
    endpoint: "https://daily-cloudcode-pa.googleapis.com",
    model: "gemini-3-pro",
    mutated: true,
    originalSystemPrompt: "ORIG",
    effectiveSystemPrompt: "EFF",
    originalToolNames: ["read_file", "run_command"],
    effectiveToolNames: ["read_file"],
  }, {home: tmpHome});
  assert.equal(readCapturedWireSnapshot("ag_clone1", opts), null);
  assert.equal(readAgentControlProfileSync("ag_clone1", opts).captureEnabled, false);
  const snap = readCapturedWireSnapshot("antigravity", opts);
  assert.equal(snap.originalSystemPrompt, "ORIG");
  assert.deepEqual(snap.effectiveToolNames, ["read_file"]);
  await clearCapturedWireSnapshot("antigravity", opts);
  await writeAgentControlProfile("antigravity", {enabled: false, captureEnabled: true}, opts);
  recordCapturedWireSnapshot("antigravity", {originalSystemPrompt: "disabled"}, opts);
  assert.equal(readCapturedWireSnapshot("antigravity", opts), null);
  const allowed = normalizeAgentControlProfile({enabled:true, tools:{mode:"allowlist", allowedTools:["A"]}});
  for (const protocol of ["openai_responses", "openai_chat", "anthropic_messages", "google_gemini"]) {
    const tool = name => protocol === "openai_chat" ? {type:"function",function:{name}}
      : protocol === "google_gemini" ? {functionDeclarations:[{name}]} : {name};
    for (const names of [["B"], ["A","B"]]) {
      const body = protocol === "google_gemini"
        ? {toolConfig:{functionCallingConfig:{mode:"ANY",allowedFunctionNames:["B"]}}}
        : {tool_choice:protocol === "openai_chat" ? {function:{name:"B"}} : {name:"B"}, parallel_tool_calls:true};
      const out = applyAgentControlToWirePayload({...body,tools:names.map(tool)}, protocol, allowed, opts).body;
      assert.equal(out.tool_choice, undefined);
      assert.equal(out.toolConfig?.functionCallingConfig?.allowedFunctionNames, undefined);
      if (names.length === 1) assert.equal(out.parallel_tool_calls, undefined);
    }
  }

  writeGatewayRuntimeSync({port: 23456, token: "b".repeat(64)}, tmpHome);
  const gwRead = readGatewayRuntimeSync(tmpHome);
  assert.deepEqual(gwRead, {port: 23456, token: "b".repeat(64)});

  const {AgyHiddenModelRouter} = await import("../runtime/agy-hidden-router.mjs");
  const routers = ["ag_first", "ag_second"].map(agentId => new AgyHiddenModelRouter({
    home: path.join(tmpHome, agentId), agentId, controlHome: tmpHome,
  }));
  try {
    for (const {agentId} of routers) {
      await writeAgentControlProfile(agentId, {enabled: true, captureEnabled: true,
        prompt: {mode: "replace", customSystemPrompt: agentId}}, opts);
    }
    const urls = await Promise.all(routers.map(r => r.ensureStarted({forceForAgentControl: true})));
    assert.notEqual(urls[0], urls[1]);
    for (const router of routers) {
      const source = Buffer.from(JSON.stringify({model:"sample",request:{contents:[]}}));
      const sent = JSON.parse(router._adaptGenerateBody(source, {enabled:false}).buf.toString());
      assert.equal(sent.request.systemInstruction.parts[0].text, router.agentId);
      assert.equal(readCapturedWireSnapshot(router.agentId, opts).effectiveSystemPrompt, router.agentId);
    }
    await routers[0].stop();
    assert.equal(routers[1].getEndpointUrl(), urls[1]);
  } finally {
    await Promise.all(routers.map(r => r.stop()));
  }
  console.log("AGENT_CONTROL_TESTS_PASSED");
} finally {
  fs.rmSync(tmpHome, {recursive: true, force: true});
}
