import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {pathToFileURL} from "node:url";
import {createAgentConfigStore} from "../runtime/agent-config.mjs";
import toml from "../runtime/vendor-smol-toml.cjs";

export async function testAgentConfig() {
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-config-test-"));
  const store = createAgentConfigStore(home);
  try {
    const cwd = path.join(home, "workspace");
    await fs.mkdir(cwd);
    for (const agentId of ["codex", "claude", "antigravity"]) {
      for (const scope of ["global", "project"]) {
        const listed = await store.list({agentId, scope, cwd});
        assert.ok(listed.files.length >= 3);
        const args = {agentId, scope, cwd, file: listed.files[0].file};
        const initial = await store.read(args);
        assert.equal(initial.exists, false);
        const content = initial.format === "toml" ? '# keep this comment\nmodel = "gpt-test"\n[features]\nweb_search = true\n'
          : '{"model":"gpt-test","unknown":{"keep":[1,2]},"env":{"TOKEN":"local-test"}}\n';
        const saved = await store.write({...args, content, revision: initial.revision});
        assert.equal(await fs.readFile(saved.file, "utf8"), content);
        assert.equal((await fs.stat(saved.file)).mode & 0o777, 0o600);
        assert.equal(saved.hasBackup, true);
        await assert.rejects(() => store.write({...args, content: "bad", revision: saved.revision}));
        assert.equal((await store.read(args)).content, content);
        await assert.rejects(() => store.write({...args, content, revision: "stale"}), /其他操作修改/);
        const edited = await store.editField({...args, content, pointer: "/model", kind: "string", value: "gpt-new"});
        assert.match(edited.content, /gpt-new/);
        if (initial.format === "json") assert.deepEqual(JSON.parse(edited.content).unknown, {keep: [1, 2]});
        const writes = await Promise.allSettled([
          store.write({...args, content: edited.content, revision: saved.revision}),
          store.write({...args, content: edited.content, revision: saved.revision}),
        ]);
        assert.equal(writes.filter(r => r.status === "fulfilled").length, 1);
        const current = await store.read(args);
        const restored = await store.write({...args, revision: current.revision}, true);
        assert.equal(restored.content, content);
        await assert.rejects(() => store.editField({...args, content, pointer: "/__proto__/polluted", kind: "string", value: "bad"}));
      }
    }
    const missing = {agentId: "claude", file: ".claude/agents/new.md"};
    const first = await store.write({...missing, content: "# New agent\n", revision: "missing"});
    const undone = await store.write({...missing, revision: first.revision}, true);
    assert.equal(undone.exists, false);
    await assert.rejects(() => store.read({agentId: "claude", file: ".claude/agents/../../.ssh/id_rsa"}));
    await assert.rejects(() => store.read({agentId: "codex", file: ".codex/auth.json"}));
    await assert.rejects(() => store.list({agentId: "codex", scope: "project", cwd: os.tmpdir()}));
    await fs.writeFile(path.join(home, "private.json"), "{}");
    await fs.symlink(path.join(home, "private.json"), path.join(home, ".claude", "agents", "linked.json"));
    await assert.rejects(() => store.read({agentId: "claude", file: ".claude/agents/linked.json"}), /符号链接/);
    const empty = {agentId: "claude", file: ".claude/settings.json"};
    await assert.rejects(() => store.validate({...empty, content: ""}));
    const typed = {agentId: "codex", file: ".codex/config.toml",
      content: 'items = [{name = "a"}]\ndate = 2026-01-01T12:00:00Z\ninfinity = inf\n'};
    for (const field of (await store.validate(typed)).fields) {
      const edited = await store.editField({...typed, ...field});
      const parsed = toml.parse(edited.content);
      assert.deepEqual(parsed.items, [{name: "a"}]);
      assert.ok(parsed.date instanceof Date);
      assert.equal(parsed.date.toISOString(), "2026-01-01T12:00:00.000Z");
      assert.equal(parsed.infinity, Infinity);
    }
  } finally { await fs.rm(home, {recursive: true, force: true}); }
}
if (process.argv[1] && pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url) {
  await testAgentConfig();
  console.log("AGENT_CONFIG_TESTS_PASSED");
}
