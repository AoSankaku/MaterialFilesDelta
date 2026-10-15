# Recover Unicode aliases in legacy sync history

## Report and reproduction

The user runs a two-way sync between an SD card and a saved Nextcloud storage.
Version `9115a9b5` can browse the remote files but fails to start syncing. Runs
`8ac173c1` and `e7e6a47f` stop after approximately six seconds, before scanning:
`validation / RIGHT / IOException / other`, with zero operations.

The previous logs contain interrupted transfers using both decomposed and
composed Japanese filenames. Legacy history can therefore contain NFC/NFD
aliases. The existing implementation rejects these history rows even if both
actual folders are empty. Its plain IOException is classified as `other`, and
the runner still labels history validation as the right folder.

This matches the reported failure exactly in a local DAV reproduction. The
user's actual database was not obtained; this is a reproduced client defect
consistent with the report, rather than confirmation from the live database.

## RED

Checkpoint: `3943de13`, `Test: Reproduce sync failures with legacy Unicode history`.
The focused test expects successful reconciliation of duplicate legacy history
with empty current folders. The original implementation returns ERROR with
`SyncFailureDiagnostic(stage=validation, side=RIGHT, relativePath="",
exceptionTypes=[IOException], reason=other)`.

Log: `build/task-verification/sync-legacy-history-red.log`.

Further assertions cover live filename ambiguity and directory aliases with
explicit or missing parent history rows. They were written before the fix;
the first RED invocation above predates those additional assertions.

## Intended behavior and safety boundaries

- Normalize legacy history aliases only when a selected endpoint is Nextcloud.
  Equal file histories may merge. Directory aliases, including implicit parent
  prefixes, require conservative reconciliation because a directory entry does
  not prove that its child histories match.
- Represent uncertain history explicitly with a reserved marker. Preserve it
  in persisted baselines and comparisons. A marker also prevents an older app
  that ignores the new flag from equating it with a real file or directory.
- Under uncertain history, differing current sides require review in both sync
  modes, including when a file exists on only one side. Do not infer a deletion
  or silently overwrite a changed destination from that history.
- Carry uncertainty to observed and historical descendants so partial
  checkpoints retain protection for operations that have not completed.
- Clear uncertainty after successful final verification against actual files.
  Preserve normal plan fingerprints when no uncertain history is present;
  include uncertain paths in fingerprints when they exist.
- Keep live NFC/NFD filename collisions blocked. Report their actual side and
  relative path with a Japanese/English explanation instead of a generic
  connection message. Do not automatically delete or rename either file.
- Reject history markers in live snapshots and recovery proofs. Validate legacy
  paths and structure before migration. Keep transfer staging, journal,
  comparison approval, and content revalidation protections.

## GREEN and review

The focused check passes 64 tests with zero failures/errors/skips:

| Area | Tests | Evidence |
| --- | --- | --- |
| Nextcloud Unicode integration | 16 | Legacy aliases; equal-file merging; both modes; explicit/implicit directory prefixes; one-side and both-absent cases; approval then no-op; partial checkpoint/reopen; file replacement; initial/final live collisions; ordinary DAV naming |
| Planner | 14 | Unknown history requires review; live markers rejected; approval fingerprints retain normal compatibility |
| Repository | 27 | Durable unknown history/comparisons; old JSON defaults; marker without flag; recovery proof rejection |
| Resolution selection | 5 | Existing selection behavior and unknown-history label |
| Diagnostic privacy/localization | 2 | Correct side/path, no raw secret messages, Japanese/English explanation |

Log: `build/task-verification/sync-legacy-history-green.log`.

Independent review found and verified fixes for final-scan collision validation,
impossible historical descendants after a folder-to-file replacement, and
quadratic prefix scans. The final runner keeps its working baseline sorted so
successful file copies prune only the relevant descendant range. History
validation failures are no longer attributed to the right folder.

After those final adjustments, three focused regression checks pass:
file-replacement checkpoints, partial-resolution checkpoints followed by a
repository reopen, and the conflict UI approval through manager execution and
the following no-op run. Log:
`build/task-verification/sync-legacy-history-final.log`.

The normal v2 fingerprint is also checked against an independent fixed wire
format value, and an old JSON marker without its flag produces the same
uncertain-history fingerprint. This targeted check passes in
`build/task-verification/sync-history-fingerprint.log`.

Independent final review found no unresolved issues. Verification uses installed
JDK 21, offline Gradle, in-process Kotlin, and `--no-daemon`. Compilation is part
of these focused test tasks; no full suite was run.

## Limits

Verification uses local DAV fixtures and Android unit tests. The user's SD card
and geographically restricted Nextcloud instance are not accessed. This change
does not claim a successful sync on that device or silently resolve distinct
existing files whose names normalize to the same Nextcloud path.
