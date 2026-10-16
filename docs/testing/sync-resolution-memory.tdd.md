# Keep conflict choices through interrupted sync attempts

## Report and evidence

The user reports selecting the left copy of the same music files repeatedly,
then seeing conflicts again after another scan. The latest supplied log ends
during run e3c8a778's scan, after run 1504a519 reported eleven conflicts. It does
not establish the outcome of the latest attempt. Older October 15 logs show
stale-plan failures before the first mutation on a decomposed Unicode filename;
those runs precede the Unicode-path corrections already present on main.

The current manager consumes pendingResolution before starting its worker and
clears comparisons on interrupted/stale attempts. There was no separate durable
record of the user's per-conflict choices. A failed attempt therefore lost them.
Review scans also applied their stricter lookup policy to cache persistence,
discarding verified metadata-only digests needed by later ordinary scans.

## RED

Checkpoint f7165c93 (`Test: Reproduce lost sync choices and discarded review
caches`) adds six focused tests. They compile and four fail at runtime:

- A real manager attempt consumes its approval and stops on a changed plan;
  after reopening the repository, an unchanged conflict has no restored choice.
- A completed review discards metadata digests, causing an unrelated file to be
  downloaded again during the following ordinary run.
- English and Japanese scan presentations do not explain why counts restart
  while checking an approved selection.

The two passing negative controls reject changed conflict contents, children,
history and identity, new parent conflicts, and mirror approvals.

Log: `build/task-verification/sync-resolution-memory-red.log`.
The manager fixture uses the existing in-process DAV server. Earlier fixture
attempts with local Android filesystem roots did not reach the intended
assertion and are not counted as defect evidence.

## Intended behavior

Remembered choices are drafts for a fresh conflict review, separate from a
one-time approval to execute an exact plan. Bind each draft to the task mode,
root identity, exact conflict root, both subtree snapshots, baseline history,
absence, and ancestor evidence. Restore a choice only when that scope is still
identical. Do not transfer a child choice to a new parent conflict or remember a
full-folder mirror approval. Completion and explicit recovery invalidation
retire old drafts. Reopening a draft must not authorize writes or deletions.

Review scans must still read selected subtrees and metadata-only files freshly,
including the final verification. They may retain freshly verified digests for
later ordinary scans without reusing them during the same strict review.

## GREEN

Thirty-two targeted tests pass with no failures, errors, or skips. Resource and
Kotlin compilation pass as part of the check. Coverage includes:

- Real manager approval consumption, a stale attempt, repository reopen, draft
  restoration despite unrelated changes, and draft retirement on completion.
- Changed subtrees, new parent conflicts, root/mode identity, ancestor types,
  unknown history, and deletion-side absence invalidating remembered choices.
- Old and malformed optional state decoding without granting execution approval.
- Exact one-time approval and deletion approval, per-operation checkpoints,
  recovery invalidation, and interval changes during an active run.
- Fresh content reads for selected subtrees, unchanged strong-tag reuse only for
  unrelated files, same-size edits with preserved metadata, final-scan freshness,
  Unicode path exclusions, mirror freshness, and future ordinary cache reuse.
- English/Japanese verification messages and protected recovery notifications.

Log: `build/task-verification/sync-resolution-memory-green.log`. Execution uses
JDK 21, offline Gradle, in-process Kotlin, and --no-daemon. No full suite was run.
Independent read-only review found no required issue in persistence, scope
binding, approval handling, recovery/completion lifetime, UI restoration, or
strict cache policy.

## Limits

Each attempt still inventories both roots and revalidates its exact execution
plan. The displayed scan counts describe that verification pass, including
cache hits; they do not measure network bytes alone. No byte-offset transfer
resume or persisted-inventory shortcut is introduced. Verification uses
Robolectric and local DAV fixtures. The user's SD card, Nextcloud instance, and
physical Android device are unavailable in this environment.
