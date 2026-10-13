# Display directory contents while loading

Journeys were derived from the user's report that large directories, especially
on SD cards, remain blank while rows are being loaded. Loaded rows should become
usable before the full read finishes, with subsequent rows added during loading.
An explicit refresh should retain an existing nonempty listing until it completes.

## RED evidence

- `f7490fe4`, `Test: Reproduce delayed directory listing and lost partial rows`:
  three executed assertions failed. A 128-entry stream blocked after 64 entries
  still exposed no rows; a two-entry stream with 150 ms of controlled clock time
  exposed no first row; an iterator failure discarded its already-read entries.
  Log: `build/task-verification/progressive-red.log`.
- `eb873988`, `Test: Reproduce stalled updates after first partial directory list`:
  a two-stage blocked stream, with 300 ms of controlled time between stages,
  proved the initial implementation suppressed later nonempty progress. The later
  snapshot did not grow. Log: `build/task-verification/progressive-growth-red.log`.
- Tests advance Robolectric's clock and use latches instead of timing real sleeps.
  An initial null dereference in the first test was replaced with an explicit
  assertion before the final RED evidence above.

RED commands used `:app:testDebugUnitTest` with filters for the three initial
regressions, then `*FileListLoadingTest.laterProgressSnapshotIncludesMoreLoadedItems`,
with `--offline --no-daemon --console=plain`.

## Implementation

`FileListLiveData` publishes an immutable `Loading` snapshot after 16 items or
100 ms, whichever comes first, and subsequent snapshots at 250 ms intervals.
At most one progress callback is pending; that check precedes copying the list.
Empty progress is omitted. Existing asynchronous sorting and hidden-file filtering
prepare each snapshot for display; the UI continues to indicate loading.

Partial callbacks check the request generation, closure, cancellation token,
cache revision and non-cacheable dirty state on the main thread. A request-local
cancellation token also stops enumeration when a provider consumes an interrupt.
Only a completed `Success` enters the shared cache. Initial failures retain the
loaded prefix, while refresh failures retain the preceding nonempty listing.

Vault and raw-vault routing checks still precede enumeration and progress. The
growth fix allows a current `Loading` snapshot to replace the preceding prefix;
the worker's captured preceding listing independently protects refresh contents.

## GREEN evidence

With JDK 21 and the installed Android SDK:

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests '*FileListLoadingTest' --tests '*FileListAdapterProgressTest' --tests '*FileListRestoreStateTest.backgroundLoadRoutesCiphertextDescendantToVaultLauncher' --offline --no-daemon --console=plain
```

The app and test sources compiled, and all 28 targeted tests passed: 26 loader
tests, one adapter test and one vault-routing test. There were no failures, errors
or skipped tests. Log: `build/task-verification/progressive-green.log`.

| Guarantee | Test | Result |
| --- | --- | --- |
| Rows arrive while enumeration is blocked; snapshots stay immutable; partial results are not cached. | `FileListLoadingTest.initialDirectoryPublishesPartialSnapshotBeforeReadCompletes` | PASS |
| Slow reads expose rows before the initial count threshold. | `FileListLoadingTest.slowDirectoryPublishesBeforeFirstSmallBatchCompletes` | PASS |
| Subsequent snapshots grow before the full read finishes. | `FileListLoadingTest.laterProgressSnapshotIncludesMoreLoadedItems` | PASS |
| Iterator failure retains already-read entries. | `FileListLoadingTest.directoryIteratorFailureRetainsItemsAlreadyRead` | PASS |
| Reload, close and cache invalidation reject queued old progress. | `FileListLoadingTest.reloadRejectsQueuedPartialDirectorySnapshot`, `closeRejectsQueuedPartialDirectorySnapshot`, `cacheRevisionChangeRejectsQueuedPartialDirectorySnapshot` | PASS |
| A refresh retains the preceding completed listing until the new read finishes. | `FileListLoadingTest.reloadKeepsPreviousCompleteSnapshotUntilNewDirectoryReadFinishes` | PASS |
| Growing snapshots display rows with sorting and hidden-file filtering. | `FileListAdapterProgressTest.growingSnapshotsDisplayRowsWithSortingAndHiddenFiltering` | PASS |
| Ciphertext descendants remain routed to the vault launcher without enumeration. | `FileListRestoreStateTest.backgroundLoadRoutesCiphertextDescendantToVaultLauncher` | PASS |
| Existing cache reuse, dirty-read restart, observation, cancellation, search and manual-refresh behavior remain valid. | Remaining `FileListLoadingTest` cases | PASS |

An independent reviewer checked the final change and surrounding call paths and
found no additional correctness, concurrency, cache or vault-routing defects.

## Coverage and limits

This is targeted behavior verification, without a numerical coverage run, full
suite, emulator startup or APK build. Actual SD-card latency was not measured.
For Document/SAF paths, the existing provider still finishes its Cursor query and
path materialization before returning a directory stream, including its existing
`EXTRA_LOADING` wait. The improvement removes the subsequent all-entry metadata
and vault-detection wait before the UI receives rows; it does not change that
provider query. Sorting newly arrived entries can move rows while loading.

RED and GREEN checkpoints remain in local history without pushing or squashing.
