# Large-content responsiveness audit

This audit follows the conversation diff drawer fix. The initial inventory covered
127 scroll sites and 92 potentially expensive parsing, line-splitting, or file-read
sites. Static forms and already bounded previews were reviewed rather than
mechanically converted into nested lazy lists.

## Changes

- Conversation diff and artifact inspection opens immediately, publishes each
  historical page, cancels on dismissal, and reuses successful pages on retry.
  History caches retain extracted results instead of complete conversation pages.
- Multi-file previews in chat, approval requests, and the workspace Git panel
  use bounded lazy views or the searchable file directory. Their statistics and
  turn grouping run on workers.
- Long code uses primitive source offsets and visible rows. Individual rows are
  bounded to 2048 UTF-16 units without splitting surrogate pairs; long minified
  diff lines use the same renderer. Expanding does not truncate the underlying
  source, and the existing copy action still copies the full source.
- Markdown parsing, syntax highlighting, CSV parsing/sorting, and conversation
  filtering/grouping run off the UI thread. Streaming views retain their last
  complete frame until the next result is ready. Parsers are thread-local.
  Markdown block/list/table rendering uses finite lazy viewports for large data.
- Markdown and artifact caches use exact source keys and character budgets,
  preventing stale results on hash collisions and excessive retained text.
- Archived sessions, slash commands, directory/configuration lists, SSH known
  hosts/snippets, environment variables, task/transcript lists, and plugin SDUI
  list items use lazy viewports. SDUI's existing 240-node / 10-level validation
  remains in place; list entries were not included in that node budget.
- Editor comparison, conflict diff, outline, search, and replace-all computation
  run on workers. Outline scanning actually stops after 150 symbols. Regex
  search checks cancellation and a time budget during character access;
  expensive expressions are reported. Replace-all aborts atomically on timeout
  and cannot overwrite edits made while it was computing.
- JSON tree filtering uses iterative traversal, cancellation, bounded output,
  depth protection, and unambiguous paths. Search walks beyond unrelated branches
  and the old 400-element array preview limit to find later matches.
- Terminal image decoding runs in the frame worker, not Canvas drawing. Decode
  size and cache memory are bounded; invisible/disposed animations are stopped.
  Agent image previews decode on a worker with sampling; EXIF reads use IO.

## Automated validation

`LargeContentTest`, `ArtifactInspectionTest`, and `DiffInspectionTest` cover:

- 1500 changed files and 600,000 changed lines;
- a 100,000-line diff and a 2,088,895-character text with a million-character line;
- Unicode boundaries, CRLF/CR/empty lines, and cancellation;
- a 50,000-entry JSON array, a late nested search match, 10,000 nested containers,
  colliding-looking JSON paths, and a real traversal/output budget;
- pathological regex cancellation/timeouts and replacement capture groups;
- progressive history publication, ordering, overlapping pages, version numbering,
  retry after failure/cancellation, cursor cycles, and equal-hash source strings.

The completed Android unit suite contains 139 passing tests. The latest stress
run reported 5 ms for grouping 1500 files, 151 ms for uncached statistics over
600,000 lines, 1 ms for cached statistics, 34 ms for indexing a 100,000-line
patch, and 61 ms for indexing the mixed large-text sample. These are worker
computation timings, not UI frame measurements.

Run `:app:testDebugUnitTest :app:assembleRelease` with the project's local SDK,
ABI, and signing options. Release packaging also verifies bundled runtime and
native files. Timings printed by the tests are diagnostic; correctness assertions
and generous timeouts avoid tying tests to one phone's CPU speed.

## Device checks

After installing the release, verify startup health and use the UI to:

1. Open the conversation diff drawer, scroll/search the file directory, open a
   patch, return to the directory, dismiss, and reopen while history is loading.
2. Open artifacts before history finishes, inspect available items, and dismiss.
3. Open a large code/JSON file, expand/scroll/search it, then close immediately
   while analysis is running. Check that the latest file/query owns the results.
4. Open archived conversations, configuration lists, workspace Git, and SSH
   lists with enough entries to require scrolling.
5. Display a large inline terminal image/animation while typing and scrolling;
   switch panes and leave the terminal to check animation cleanup.

Repeat on a slower device and with large real histories. Unit benchmarks do not
measure Android frame timing, GPU decoding, or every third-party plugin. Existing
file-editor paging, preview limits, and native media format support still apply.

Device interaction status: reading the current app tree succeeded, but the
subsequent diff-drawer click and tree requests returned a cancelled control
request. The interactive checklist above has not been certified in this run.
No screenshot or shell input workaround was used.
