# Keep folders-first directory loading stable

The user reported that SD-card loading showed files before later-discovered
folders, which were then inserted above the visible files. The previous loader
sorted each batch of 16 entries independently; sorting each displayed snapshot
could not prevent those insertions. Journeys were derived from this report.

When directories-first is enabled, lightweight metadata is now collected for
the complete listing and sorted before expensive item classification begins.
Classification still publishes incremental, sorted prefixes. SAF sort hints
remain in use, but providers that ignore them also receive application ordering.
Incomplete SAF snapshots populate resolver caches without publishing rows until
a complete snapshot establishes the order. Directories-first disabled retains
the existing cursor/metadata batching and incomplete-snapshot previews.

## RED evidence

- `a5728df7`, `Test: Reproduce folder insertion during SD directory loading`:
  both new SAF tests executed and failed their intended assertions: files were
  visible before later folders were discovered, and an incomplete snapshot was
  published before its first folder could be known.
  Log: `build/task-verification/directory-order-red.log`.
- `030c1ee0`, `Test: Reproduce folder insertion in native directory streams`:
  the native regression executed and failed because a file-only prefix was
  visible while enumeration was blocked before the later folder.
  Log: `build/task-verification/directory-order-native-red.log`.
- A native fixture initially selected Kotlin's `Iterable` overload for a mocked
  `Path`; it was fixed before recording runtime RED. That setup failure is not
  counted as evidence of the application bug.

RED commands used `:app:testDebugUnitTest` with
`--tests '*DocumentFileListLoadingTest.directoriesFirst*'` and then
`--tests '*FileListLoadingTest.nativeDirectoriesFirst*'`, respectively, with
`--offline --no-daemon --console=plain`.

## GREEN evidence

With installed JDK 21 and Android SDK:

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests 'me.zhanghai.android.files.filelist.FileListLoadingTest' --tests 'me.zhanghai.android.files.filelist.DocumentFileListLoadingTest' --tests '*DocumentResolverLoadingTest' --tests '*FileListAdapterProgressTest' --tests '*FileListRestoreStateTest.backgroundLoadRoutesCiphertextDescendantToVaultLauncher' --offline --no-daemon --console=plain
```

All 55 tests passed, without failures, errors or skipped tests. App and test
sources compiled. Log: `build/task-verification/directory-order-green.log`.

| Guarantee | Test | Result |
| --- | --- | --- |
| A file-only native batch waits for a later folder before publication. | `FileListLoadingTest.nativeDirectoriesFirstWaitsForEnumerationAndPublishesFoldersFirst` | PASS |
| An unsorted SAF cursor waits for full enumeration, then streams sorted folders while the last folder's vault check remains blocked. Its visible prefix stays unchanged on completion. | `DocumentFileListLoadingTest.directoriesFirstWaitsForCursorOrderThenStreamsSortedClassification` | PASS |
| An incomplete SAF snapshot cannot publish an unstable prefix before a later, earlier-sorting folder arrives. | `DocumentFileListLoadingTest.directoriesFirstWaitsForCompleteSnapshotBeforePublishingRows` | PASS |
| Existing streaming with directories-first disabled, cancellation, cache/revision handling, refresh retention, resolver fallbacks, adapter filtering and vault routing remain valid. | Remaining 52 targeted tests | PASS |

The existing enumeration-progress fixtures explicitly disable directories-first
because their earlier-preview contract applies to that mode. Their original
progress assertions remain intact. The new regressions explicitly enable it.

Independent review found no additional correctness or regression issues.
RED checkpoints remain in local history; no commits were pushed.

## Coverage and limits

Verification uses deterministic blocked cursors, blocked directory iteration,
blocked vault checks and a controlled main looper. No physical SD-card benchmark,
numerical coverage run, full suite, emulator startup or APK build was needed.
The initial directories-first display now waits for lightweight enumeration;
it still appears before all expensive item checks finish. A SAF provider that
does not finish its snapshot cannot establish a stable initial order.
