# Avoid redundant downloads after conflict approval

## Context

The user confirmed a dedicated Nextcloud storage and reported that choosing the
left version returns to the same conflicts after a long rescan. The screenshot
shows same-size MP3 files with different content hashes. The latest live run's
terminal log is still pending; its exact failure is not yet established.

A separate reproduction demonstrates that approval discarded all persisted
digest caches, and the runner also disabled caching for every resolution scan.
Thus unchanged remote files were downloaded again to calculate SHA-256.

Nextcloud exposes file ETags through its [WebDAV API](https://docs.nextcloud.com/server/stable/developer_manual/client_apis/WebDAV/basic.html).
Recomputing a synthetic directory SHA-256 alone would still require reading
the files. This change reuses existing file digests only when a matching strong
ETag proves the remote representation is unchanged; it does not skip directory
inventories based on folder ETags.

## RED

Checkpoint: `7cc31a0a`, `Test: Cover conflict approval flow and redundant rescans`.

- The actual UI folder-left selection, preview, Apply, service intent approval,
  manager execution, file copies, and next-run no-op all pass with local DAV
  fixtures. The service's `onStartCommand` itself is not executed: the captured
  intent's approval is passed to the same manager entry point.
- `approvedResolutionKeepsStrongTagCacheForUnrelatedFiles` fails because an
  unchanged file is downloaded again after approval. This uses manager-owned
  persistent caches and checks actual HTTP GETs.
- Three initial content-change safety controls pass.

Logs: `build/task-verification/sync-conflict-ui-apply.log` and
`build/task-verification/sync-resolution-cache-red.log` (4 tests, 1 failure).

## Change and safety boundaries

- Preserve digest caches on per-conflict approval. Full mirroring still clears
  them and hashes all contents.
- During a resolution, cache lookup and storage require a strong ETag. This
  policy applies to initial state, newly calculated digests, and final scans.
- Exclude each selected path and its descendants on both sides for the whole
  run. Convert the exclusion to each side's physical filename spelling.
- SD-card metadata-only, missing/weak/malformed ETag entries, and all selected
  content are reread. Unchanged, unselected strong-ETag files can reuse hashes.
- Root binding, full metadata inventories, global comparison and approval
  fingerprints, uncached operation checks, journals, and final verification are
  retained.
- The existing stale-resolution test still verifies fresh same-size edits,
  changed fingerprints, and no mutation. Its cache assertion now permits an
  empty cache-state notification rather than requiring no notification at all.

Independent review checked the policy through the final scan, subtree
boundaries, NFC exclusions, and full-mirror behavior; no unresolved findings.

## GREEN

The following targeted checks pass (12 tests, zero failures/errors/skips):

| Tests | Evidence |
| --- | --- |
| UI approval flow (1) | Selected versions reach manager execution; actual copies; next no-op |
| Manager cache integration (1) | No GET for unchanged strong-ETag files; selected files reread |
| Resolution cache guards (5) | Selected subtree always fresh; metadata-only edits detected before applying and during final scan; NFD choice excludes NFC target; mirror remains fully fresh |
| Existing stale-resolution guard (1) | Same-size preserved-time edit cannot apply old approval |
| Existing cache identity guards (3) | File identity and exact strong ETag remain required |
| Existing invalid-ETag guard (1) | Missing, weak, malformed tags cannot reuse strong cache |

Log: `build/task-verification/sync-resolution-cache-green.log`.
Execution used installed JDK 21 / Android SDK, offline Gradle, in-process Kotlin,
and `--no-daemon`. No full suite was run.

## Limits

The user's SD card and geographically restricted Nextcloud service were not
accessed. The live rescan duration and the repeated-conflict cause remain to be
confirmed using the pending log. This change proves removal of redundant remote
reads in the tested conditions; it does not claim the original conflict is
resolved or that weak/missing-ETag servers gain the same speedup.
