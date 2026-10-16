# WebDAV folder loading

Journeys were derived from the user's report that Nextcloud folders take much
longer to open than in the browser or native client.

- Open folders with many subdirectories without serializing every vault probe.
- Keep vault roots and direct ciphertext descendants routed to the nearest vault
  launcher before publishing ordinary rows.
- Cancel obsolete listing work when a pane closes or navigates elsewhere.
- Display WebDAV folder rows without recursively scanning their contents just to
  calculate row descriptions. Explicit properties calculations remain available.

## RED evidence

Checkpoint `540fdbf8` added six executed regressions. Three failed for the
intended reasons: sibling vault probes and ancestor vault probes did not overlap,
and binding a WebDAV directory displayed a pending recursive total. The other
three passed, protecting cancellation, nearest-vault routing and detection of a
marker added before refresh.

Command: `:app:testDebugUnitTest --tests '*WebDavFileListPerformanceTest'`
with process-local JDK 21 and Android SDK settings,
`-Pkotlin.compiler.execution.strategy=in-process --offline --no-daemon --console=plain`.
Log: `build/task-verification/nextcloud-list-red.log`.

Independent review then identified an avoidable delay when opening a vault root:
the first concurrent group waited for unrelated ancestors. Checkpoint `53ec5d8b`
added and executed `openingVaultRootDoesNotWaitForUnneededAncestorChecks`, which
failed because ancestor requests were present. This test requires zero ancestor
probes, so a slow or unavailable ancestor cannot delay the known-root case.
Log: `build/task-verification/nextcloud-vault-fast-red.log`.

## Implementation

Only the WebDAV file-list path uses bounded concurrent I/O. Each group contains
at most four reads, and results retain input order. No vault classification cache
survives a listing. Existing request cancellation, generation and cache revision
checks continue to guard publication.

The requested folder is checked first and returns immediately when it is a
vault. Remaining ancestors are checked in groups, awaited nearest-first, and
unneeded jobs are canceled after a hit. Metadata callbacks deliver each ready
result in input order without waiting for the rest of its group.

WebDAV directory rows display their server-supplied last modification time in
both list and grid views. They do not enqueue the recursive directory totals
loader. Other providers retain their existing row descriptions and loading path.

## Verification

Checkpoint `d9889fd5` passed 63 targeted tests: the six initial new regressions,
four existing WebDAV directory tests, 28 general file-list loading tests, 12
Document/SAF loading tests, three adapter tests, one ciphertext-descendant
restoration test and nine vault-detection tests. There were no failures, errors
or skipped tests. Log: `build/task-verification/nextcloud-list-green.log`.

The command selected `*WebDavFileListPerformanceTest`,
`*WebDavDirectoryLoadingTest`, `*FileListLoadingTest`,
`*FileListAdapterEncryptEligibilityTest`, `*FileListAdapterProgressTest`,
`*FileListRestoreStateTest.backgroundLoadRoutesCiphertextDescendantToVaultLauncher`
and `*CryptomatorVaultTest` with the RED toolchain options above.

After the refinement, the final WebDAV run passed all 11 tests (seven new
performance/routing tests and four existing directory tests), with no failures,
errors or skipped tests. Command: `:app:testDebugUnitTest --tests
'*WebDavFileListPerformanceTest' --tests '*WebDavDirectoryLoadingTest'` with the
same toolchain options. Log:
`build/task-verification/nextcloud-list-final-green.log`. Non-WebDAV loader and
adapter code is unchanged since the broader 63-test GREEN run.

| Guarantee | Regression | Final result |
| --- | --- | --- |
| Four sibling checks overlap, stay bounded, retain sorted order and vault flags, and reuse listed metadata. | `siblingVaultChecksOverlapWithAtMostFourRequests` | PASS |
| Parent checks overlap after checking the requested folder. | `ancestorVaultChecksOverlapBeforeListing` | PASS |
| Closing stops queued groups and rejects obsolete cache publication. | `closingDuringChecksStopsQueuedSiblingsAndDiscardsResults` | PASS |
| Opening a vault root never probes irrelevant ancestors. | `openingVaultRootDoesNotWaitForUnneededAncestorChecks` | PASS |
| Ciphertext descendants route to the nearest vault without enumerating raw contents. | `ciphertextDescendantStillRoutesToNearestVaultWithoutListingIt` | PASS |
| Manual refresh detects a newly added marker. | `refreshDetectsMarkerAddedAfterOrdinaryListing` | PASS |
| Both list and grid row binding avoid recursive DAV reads and show the server timestamp. | `bindingWebDavFolderDoesNotStartRecursiveTotals` | PASS |
| Existing metadata reuse, shared ancestor checks, refresh and marker-file semantics remain valid. | `WebDavDirectoryLoadingTest` | PASS |

An independent reviewer checked the final helper refinement and confirmed the
known-root latency issue was resolved, with no new actionable findings. Active
HTTP cancellation still depends on interruption support; structured scope cleanup
and request tokens prevent canceled reads from starting another group or
publishing obsolete results.

## Limits

The concurrency regressions use a real in-process WebDAV server and latches,
checking that four requests start while their responses are withheld. They do
not assert wall-clock speed or a speedup ratio. The number of individual vault
marker requests is unchanged; the improvement overlaps their network waits and
removes automatic subtree scans from WebDAV row rendering.

No production Nextcloud server timing, numerical coverage percentage, full test
suite or emulator run is claimed. Remote image thumbnails retain their existing
behavior and setting.
