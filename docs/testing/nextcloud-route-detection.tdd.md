# Nextcloud DAV route detection and preflight diagnostics

## Report and scope

The user confirmed that `MatFiles-master-c7fcda83.apk` still stops before the
first operation on `月兎と懐中銀河/02 ぼくらの自転車.mp3`. Runs alternate between
50 copies / 1 deletion / no conflicts and 45 copies / 1 deletion / 5 conflicts.
The former stops in applying with `StaleSyncPlanException`.

The previous Unicode tests assumed the saved WebDAV bookmark itself contained
the complete Nextcloud account route. A bookmark at `/remote.php/dav` with a
selected sync folder beneath `/remote.php/dav/files/<account>` was excluded.
This omission reproduces the reported initial-operation stop. Whether the
user's actual connection uses this configuration is still unconfirmed.

The conflict approval path was also checked: approved runs clear persistent
digest caches, scan fresh content, and require both comparison and resolved
plan fingerprints to match before applying. No bypass of these safeguards was
introduced.

## RED

Checkpoint: `ee4292c4`, `Test: Reproduce sync route detection and preflight diagnostic gaps`.

- The ordinary NFD-local / NFC-Nextcloud file conflict resolves to the chosen
  local version and the following run is a no-op (control passed).
- The same-content case with a saved DAV ancestor stops with `PAUSED`,
  `plan_changed`, `stage=applying`, before mutation (regression failed).
- Two preflight diagnostic tests safely pause but fail their assertions because
  the failing side and the kind of difference are absent.

Logs: `build/task-verification/nextcloud-route-red.log` and
`build/task-verification/sync-preflight-red.log`.

## Change

- Recognize the canonical Nextcloud route in the selected path, while still
  requiring a saved WebDAV bookmark with matching authority and containing root.
- Inspect the stage's parent for upload-hash eligibility, so a stage filename
  cannot complete an otherwise incomplete account route.
- Record the actual preflight side and whether an entry appeared, disappeared,
  changed type, size, or contents. Show these reasons in Japanese and English.
  Arbitrary exception text and credentials are not logged.
- Preserve exact content checks, fresh approval scans, fingerprints, deletion
  approval, staging, and recovery behavior.

## GREEN

Command (JDK 21 / installed Android SDK, offline):

```powershell
.\gradlew.bat :app:testDebugUnitTest `
  --tests 'me.zhanghai.android.files.sync.NextcloudUnicodeSyncTest' `
  --tests 'me.zhanghai.android.files.sync.NextcloudUploadHashEligibilityTest' `
  --tests 'me.zhanghai.android.files.sync.SyncPreflightDiagnosticTest' `
  --tests 'me.zhanghai.android.files.sync.SyncLogSupportTest' `
  '-Pkotlin.compiler.execution.strategy=in-process' --offline --no-daemon --console=plain
```

22 tests passed, zero failures/errors/skips. Log:
`build/task-verification/nextcloud-route-green.log`.

Coverage includes approved conflict application followed by no-op, ancestor
bookmark recognition, account-root upload eligibility, generic DAV separation,
incomplete routes, wrong authority / outside bookmark rejection, source-content
and target-existence diagnostics, both display languages, and existing Unicode
update/deletion/replacement cases.

An independent review identified that a missing leaf could fail inside the
ancestor check before the missing-entry classification. A source-deletion test
first reproduced this (`sync-missing-source-red.log`). Revalidation now checks
parents separately and lets `readEntry` perform the same no-follow safe-leaf
checks and return null for an absent file. The reviewer confirmed the fix.

The final targeted follow-up passed the three diagnostic tests and the two warm
cache source/deletion revalidation guards. Two existing symlink tests were
skipped by their environment assumptions; they are not counted as passing.
Log: `build/task-verification/sync-preflight-guards-green.log`. Across the
selected checks there are 25 distinct passing tests and two skipped tests.

## Limits

These checks use local DAV fixtures. The actual SD card and the geographically
restricted Nextcloud service were not accessed. This verifies the reproduced
configuration bug; it does not establish that this is the user's live cause.
The new preflight diagnostics distinguish filename/existence problems from
actual source or target content changes if the live failure persists.
