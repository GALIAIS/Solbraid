import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {randomUUID} from 'node:crypto';
import {fileURLToPath} from 'node:url';
import {prepareWorktree, diffWorktree, diffWorkspace, mergeWorktree, discardWorktree, saveTicketRecord, listTicketRecords, deleteTicketRecord} from '../runtime/worktree-manager.mjs';

export async function testSuperAgentWorktrees() {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'solbraid-superagent-'));
  const git = async (args, cwd = dir) => (await promisify(execFile)('git', args, {cwd})).stdout.trim();
  const managed = [];
  const records = [];
  const prepare = async (repoCwd = dir) => {
    const wt = await prepareWorktree({repoCwd, ticketId: 'test-' + randomUUID()});
    managed.push(wt);
    return wt;
  };
  try {
    await git(['init', '-b', 'main']);
    await git(['config', 'user.name', 'Super Agent Test']);
    await git(['config', 'user.email', 'super-agent-test@example.invalid']);
    await assert.rejects(prepare(), /初始提交/);
    await fs.mkdir(path.join(dir, 'sub'));
    await fs.writeFile(path.join(dir, 'sub', 'base.txt'), 'baseline\n');
    await git(['add', '.']); await git(['commit', '-m', 'Initialize test fixture']);
    const wt = await prepare(path.join(dir, 'sub'));
    assert.equal(wt.targetCwd, path.join(wt.worktreePath, 'sub'));
    await fs.writeFile(path.join(wt.targetCwd, 'base.txt'), 'worker change\n');
    await fs.writeFile(path.join(wt.targetCwd, '中文 space.txt'), 'new file\n');
    const diff = await diffWorktree(wt);
    assert.equal(diff.warning, null);
    assert.deepEqual(new Set(diff.files), new Set(['sub/base.txt', 'sub/中文 space.txt']));
    assert.equal(diff.added, 2); assert.equal(diff.removed, 1);
    assert.equal(await fs.readFile(path.join(dir, 'sub/base.txt'), 'utf8'), 'baseline\n');
    await assert.rejects(diffWorktree({worktreePath: dir}), /托管范围/);
    await fs.writeFile(path.join(dir, 'untracked.txt'), 'local change\n');
    const local = await diffWorkspace({cwd: dir});
    assert.ok(local.files.includes('untracked.txt'));
    await assert.rejects(mergeWorktree(wt), /未提交/);
    assert.equal(await fs.readFile(path.join(dir, 'untracked.txt'), 'utf8'), 'local change\n');
    await fs.rm(path.join(dir, 'untracked.txt'));
    const merged = await mergeWorktree({...wt, commitMessage: 'Merge worker fixture'});
    assert.equal(merged.ok, true); assert.equal(merged.cleanupPending, false);
    assert.equal(await fs.readFile(path.join(dir, 'sub/base.txt'), 'utf8'), 'worker change\n');
    assert.equal(await git(['status', '--porcelain']), '');
    await assert.rejects(fs.stat(wt.worktreePath), {code: 'ENOENT'});

    const a = await prepare(), b = await prepare();
    await fs.writeFile(path.join(a.worktreePath, 'sub/base.txt'), 'first worker\n');
    await fs.writeFile(path.join(b.worktreePath, 'sub/base.txt'), 'second worker\n');
    assert.equal((await mergeWorktree(a)).ok, true);
    const conflict = await mergeWorktree(b);
    assert.equal(conflict.ok, false); assert.deepEqual(conflict.conflicts, ['sub/base.txt']);
    assert.equal(await git(['status', '--porcelain']), '');
    assert.equal(await fs.readFile(path.join(dir, 'sub/base.txt'), 'utf8'), 'first worker\n');
    assert.equal(await fs.readFile(path.join(b.worktreePath, 'sub/base.txt'), 'utf8'), 'second worker\n');
    await discardWorktree(b);
    await discardWorktree(b); // Retrying cleanup after a lost response is safe.

    const many = await prepare();
    await fs.mkdir(path.join(many.worktreePath, 'generated'));
    for (let i = 0; i < 350; i++) await fs.writeFile(path.join(many.worktreePath, 'generated', `${i}.txt`), 'long line\n'.repeat(150));
    const manyDiff = await diffWorktree(many);
    assert.equal(manyDiff.files.length, 350);
    assert.ok(manyDiff.warning); assert.ok(manyDiff.diff.length <= 400_000);
    await assert.rejects(discardWorktree({...many, worktreePath: dir}), /不属于/);
    await discardWorktree(many);

    const id = 'test-record-' + randomUUID(); records.push(id);
    await saveTicketRecord({id, title: 'Saved fixture', stage: 'working', updatedAt: 1});
    await saveTicketRecord({id, title: 'Updated fixture', stage: 'awaiting_review', updatedAt: 2});
    assert.equal((await listTicketRecords()).find(t => t.id === id)?.title, 'Updated fixture');
    await deleteTicketRecord(id);
    assert.equal((await listTicketRecords()).some(t => t.id === id), false);
  } finally {
    for (const wt of managed.reverse()) await discardWorktree(wt).catch(() => {});
    for (const id of records) await deleteTicketRecord(id);
    await fs.rm(dir, {recursive: true, force: true});
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testSuperAgentWorktrees();
  console.log('SUPER_AGENT_WORKTREE_TESTS_PASSED');
}
