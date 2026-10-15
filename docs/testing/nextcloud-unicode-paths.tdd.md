# Nextcloud Unicode filename synchronization

## Report and reproduced cause

The user syncs an SD card with Nextcloud. The latest supplied log stopped with
`StaleSyncPlanException` before the first of 51 operations, after roughly an
hour of scanning. The failed filename contains `U+307B U+3099` (decomposed
hiragana plus combining dakuten); NFC replaces that pair with `U+307C`.

Nextcloud documents that uploads normalize filenames to NFC:
[Troubleshooting File Name Encoding](https://docs.nextcloud.com/server/latest/admin_manual/configuration_files/external_storage_configuration_gui.html).
The sync planner previously compared the two spellings as different paths.
An absent-target copy could then resolve to the already existing Nextcloud
file, correctly fail its missing-target check, and stop without transferring.
The fix must reconcile path identity before planning, preserving that check.

An older failure in the supplied log was a transfer timeout followed by a
protected recovery artifact. That is distinct from the latest pre-transfer
stale-plan failure. The log does not identify which transfer/verification
request timed out. No server, firewall, network restriction or user data was
changed during this investigation.

## RED checkpoint

- `070b0f61`, `Test: Reproduce Nextcloud Unicode filename sync failures`.
- `NextcloudUnicodeSyncTest.decomposedSourceAndComposedNextcloudTargetAreAlreadyInSync`
  compiled and executed, failing with `expected:<COMPLETE> but was:<PAUSED>`.
- The test uses a spelling-preserving DAV source as the SD filename model and
  a separate Nextcloud-layout fixture whose lookups normalize to NFC. Identical
  file contents and canonically equivalent names must require no mutation.
- Log: `build/task-verification/nextcloud-unicode-red.log`.

## Acceptance criteria

- Match canonical equivalents only when a configured Nextcloud root is involved.
- Preserve existing names on spelling-preserving storage and keep directory
  prefixes consistent across planning, final verification and the baseline.
- Reject ambiguous aliases in either live side or the baseline before writing.
- Preserve content verification, approval fingerprints and deletion checks.
- Keep interrupted operations recoverable, including legacy journal spellings.
- Preserve generic DAV behavior.

## Implementation

The run establishes a single comparison spelling per canonical path. Existing
spellings on the non-Nextcloud side take precedence, then baseline spellings,
then NFC. Directory prefixes use the same choice throughout the tree. Initial
and final snapshots, planning, conflict comparisons and the working baseline
share that mapping. Duplicate canonical keys are rejected rather than merged.

Only a recognized Nextcloud root resolves relative names through NFC. Existing
names elsewhere are retained. Digest caches keep their physical keys, and
planned mutations invalidate the corresponding physical keys on both sides.

Recovery journals record source and destination paths in each side's physical
spelling. Legacy Nextcloud journal paths are reconciled before association and
validation. Root binding, artifact location checks and content proofs remain
required. Replacement-directory proofs use the source's physical child names;
deletion guards resolve every ancestor through the same path policy.

Legacy recovery retains an explicitly supplied logical target spelling through
refresh, comparison and apply, so normalizing the destination cannot change a
spelling-preserving source path during the mandatory second comparison.

## GREEN verification

```powershell
.\gradlew.bat :app:testDebugUnitTest `
  --tests 'me.zhanghai.android.files.sync.NextcloudUnicodeSyncTest' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryEngineTest.oldDecomposedNextcloudJournalMatchesComposedArtifactAndPreservesSourceSpelling' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryEngineTest.manualDecomposedRecoveryTargetKeepsSourceSpellingOnNonNextcloudSide' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryEngineTest.journalRootAndArtifactPathTamperingAreRejected' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryEngineTest.copyContinueRequiresCompleteStageAndUnchangedLiveSourceHash' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryEngineTest.deleteContinueRequiresAbsentSourceAndMatchingBackupHash' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryEngineTest.refreshItemReadsOnlyTheArtifactParentAndRebuildsCandidateNames' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryEngineTest.restoredStageCleanupContinuesWithJapaneseAndBangNamesAfterRestart' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryEngineTest.cleanupCannotDeleteTheOnlyRemainingCopy' `
  --tests 'me.zhanghai.android.files.sync.SyncRunnerTest.directoryReplacementRejectsUnexpectedSourceChildAfterTargetCapture' `
  --tests 'me.zhanghai.android.files.sync.SyncRunnerTest.warmDigestCacheStillRevalidatesCopySourceBeforeApplying' `
  --tests 'me.zhanghai.android.files.sync.SyncRunnerTest.warmDigestCacheStillRevalidatesDeletionTargetBeforeRemovingIt' `
  --tests 'me.zhanghai.android.files.sync.SyncServerHashUploadTest.verifiedStageSkipsOnlyItsReadbackAndPreservesTargetAndBackupChecks' `
  --tests 'me.zhanghai.android.files.sync.SyncServerHashUploadTest.ordinaryWebDavSyncAndBrowserUploadsDoNotRequestServerHashing' `
  '-Pkotlin.compiler.execution.strategy=in-process' --offline --no-daemon --console=plain
```

JDK 21 and the existing Android SDK were selected with process-local
`JAVA_HOME` and `ANDROID_HOME`. The command passed: **20 tests, zero failures,
zero errors, zero skips**. Compilation passed as a prerequisite.
Log: `build/task-verification/nextcloud-unicode-green.log`.

| Test selection | Guarantees | Result |
|---|---|---|
| `NextcloudUnicodeSyncTest` (7) | Equivalent existing names need no write; new copies and both update directions preserve names; tracked deletion still needs approval; legacy baseline migration works; aliases cannot merge ambiguously; generic DAV stays distinct; directory proof hashes use physical names | PASS |
| New Unicode recovery cases (2) | Legacy journals bind to their NFC artifacts; manual NFD mapping survives refresh, compare and apply with the correct source and saved journal | PASS |
| Existing recovery guards (6) | Root/artifact tampering, changed sources/targets, restart cleanup and preservation of the only copy remain protected | PASS |
| Existing runner guards (3) | Replacement subtrees and cached copy/deletion targets are revalidated | PASS |
| Existing upload-hash guards (2) | Nextcloud receipt checks remain required and generic DAV does not request the optimization | PASS |

Independent review identified baseline, directory-proof and recovery-lifecycle
inconsistencies in the initial implementation; all were corrected and
re-reviewed. The final review found no further concrete issues, and
`git diff --check` passed.

Verification uses local DAV fixtures. The user's live Nextcloud server and
physical SD card were not accessed. No full suite or coverage-percentage
measurement was run. Legacy artifacts with no journal and no known source
spelling do not gain a new automatic source-search or deletion mechanism.
