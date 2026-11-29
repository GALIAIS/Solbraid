# Super Agent validation

This audit exercises the production coordinator for Codex, Claude Code and
Antigravity, real Git worktrees, and installed CLI processes. It does not require
paid model requests or alter provider credentials.

## Fixes

- Serialize worktree preparation so concurrent tickets do not collide with the
  runtime's repository lock. Retain ownership metadata when cancellation arrives
  during preparation, and check cancellation again after diff collection.
- Use a dedicated read-only workspace diff RPC for tickets without isolation;
  managed-worktree validation still protects merge and discard operations.
- Restore interrupted, queued and approval-waiting tickets as blocked, requiring
  explicit retry. Increasing the worker limit immediately drains the queue.
- Give every engine adapter the same task-completion contract. Cancelled, failed,
  incomplete and truncated turns cannot become successful worker results. Empty
  turns cannot reuse an earlier task's answer. Reject duplicate task waiters.
- Preserve a newly created child when effort configuration fails, and apply
  configuration again on retry instead of silently ignoring errors.
- Publish Claude's prompt/running state before sending the RPC, allowing fast
  completion events to remain authoritative. Bound interruption acknowledgement
  and completion waits; close an unresponsive query while retaining its transcript
  for the next send. An interrupted result always fails its worker waiter.
- Validate Antigravity's result status in addition to its exit code. Cancellation
  remains cancellation even when the CLI handles SIGTERM and exits with code 0,
  or when it arrives before process creation.
- Only suppress future ticket persistence after record deletion succeeds. Surface
  filesystem failures and allow retries after cleanup or record deletion fails.
- Distinguish inherited provider settings, explicit official providers and routing
  groups. Clear stale model/effort choices when switching provider selection.
- Render large ticket boards through a finite lazy viewport.

## Automated coverage

`SuperAgentCoordinatorTest` executes the actual coordinator with a controlled host:
all three engine routes, provider/model/effort propagation, queue limits, serialized
preparation, increasing parallelism, approvals, cancellation, retry, merge, discard,
deletion failure, effort failure, interrupted restoration, runtime reset, trust
revocation, diff failure, merge conflict, delayed cleanup, and provider persistence.

`node tools/test-super-agent-worktrees.mjs` creates disposable Git repositories and
checks isolated changes, subdirectories, Unicode and space-containing filenames,
dirty-target rejection, successful merge, conflict rollback, idempotent discard,
ownership validation, 350-file preview bounds and ticket persistence.

`node tools/self-test.mjs` includes those Git tests, the production stream parser,
and Claude interruption lifecycle tests. The latter cover missing results, hung or
failed control acknowledgements, normal completion, idle sessions and protecting a
new turn from an old interruption request.

`node tools/test-super-agent-clis.mjs` is an opt-in test requiring installed CLIs.
It starts actual Codex app-server, the production Claude SDK host and the production
Antigravity stream driver against deterministic localhost model endpoints. Each
must complete a streamed answer, interrupt a held request, successfully retry, and
report a rejected model request as failure. It also applies Claude effort settings.
The tested installations are Codex 0.172.0, Claude Code 2.1.332 and Antigravity 1.5.18.
The provider-error fixture uses HTTP 400; upstream authentication and retry
behavior are outside this fixture's assertions.

The Android unit suite and release build run with the project's local ARM64 SDK
and signing configuration. Release packaging verifies runtime assets, native
components and the Claude SDK, including the new interruption lifecycle module.
The final unit run passed 153 tests, including 14 coordinator regression tests.
Runtime self-tests and all three installed CLI tests passed. Packaging verifies
75 runtime assets, 14 ARM64 native files and 30 SDK files.

## Limits

The CLI suite validates protocol execution against localhost. It does not certify
every external provider, account, model, permission-controlled tool or model's code
quality. Git mutations and coordinator scheduling have independent regression
tests; they are not represented as a single Android UI-driven model-editing test.
The prior device-control requests were cancelled, so interactive tap/scroll checks
have not been certified. Installation/startup health is checked separately through
the application's self-build watchdog.
