# Stream initial SD directory listings

The user requested rows from the initial SD-card listing before all entries are
read, with the current sort order also prioritizing work where possible. This
extends the earlier progressive metadata-loading change.

## RED evidence

- `f9b37066`, `Test: Reproduce SD cursor loading and sort-priority delays`:
  nine executed assertions failed, with no test errors. Six file-list cases
  cover initial cursor progress, loading snapshots, size-descending priority,
  an ignored sort hint, cancellation and failure retention. Three resolver
  cases cover external-storage child lookup without sibling enumeration and
  waiting for a complete snapshot before declaring a vault marker absent.
  Log: `build/task-verification/sd-stream-red.log`.
- `6f06b171`, `Test: Reproduce full-list waits in remote directory streams`:
  the executed assertion failed because opening the stream enumerated all
  entries and blocked on entry 17, before returning any of the first 16.
  Log: `build/task-verification/remote-directory-red.log`.
- Initial fixture compilation failures were diagnosed and repaired before
  recording these runtime failures; they are not counted as RED evidence.

## Implementation

The file-list reader consumes SAF cursor rows directly and publishes the rows
in `EXTRA_LOADING` snapshots before waiting for the provider's change notice.
Observers registered before querying cover both tree and canonical child URIs.
The cursor's own observer is attached before scanning, and the cursor stays open
during notification waits: the Android IPC cursor does not necessarily expose
the provider's notification URI. Extra notification URIs are observed when
available. Queries and waits support cancellation, and cursors and observers
are closed on completion, failure or cancellation. Generic directory streams
retain their complete-snapshot semantics for existing search and mutation code.

Incomplete snapshots upsert by document ID. A final snapshot replaces the
visible ID set, so removed or renamed entries do not persist. Request-local
metadata signatures reuse unchanged items across cumulative snapshots.
Only completed listings enter the shared file-list cache. Refreshes retain a
preceding completed listing, while a restarted initial read can still publish
new partial results. App mutations cancel a pending SAF wait and coalesce a
fresh read; existing generation and cache-revision checks reject stale results.

Sort settings are captured from the directory override or global setting.
SAF receives a sort hint, including directories-first where supported; rejected
hints fall back to a simpler hint and then to no hint. Permission and cancellation
errors are not retried as sort failures. Native metadata is collected in batches
of up to 16 items or 100 ms, then the existing app comparator prioritizes expensive
item classification. The adapter keeps sorting every displayed snapshot.

ExternalStorageProvider's documented document-ID format permits a direct child
probe, avoiding full sibling listings for missing vault markers. Other providers
retain the generic lookup. Missing markers in incomplete generic snapshots wait
for completion. Vault routing and classification remain before row publication.
Cache mutation epochs prevent stale row registration; an invalidated cursor is
closed and queried again rather than sending uncached rows into sibling scans.
A weak reverse index handles renamed document IDs without scanning all cached
paths for each row. Separate parent aliases retain separate index entries.

Progress keeps one pending main callback. A forced loading-snapshot boundary
coalesces the latest immutable list into that callback, so rows are not stranded
while waiting for a provider notification. Ordinary updates still check pending
state before copying a list.

The root/Shizuku transport opens a remote stream and requests bounded pages
instead of materializing the entire directory in one Binder response. The old
interface remains available for compatibility. The new transaction is appended,
preserving existing transaction IDs. For remote proxies, its actual Binder
`transact` result determines whether the method is unimplemented; errors do not
fall back to the old full-list method. Local interfaces keep direct method calls.

## Verification

The app, AIDL and test sources compile with the installed Android SDK and JDK 21.
All 67 unique affected tests passed across the combined and focused checks:

| Test scope | Cases |
| --- | ---: |
| `FileListLoadingTest` | 27 |
| `DocumentFileListLoadingTest` | 10 |
| `DocumentResolverLoadingTest` | 13 |
| `RemoteDirectoryStreamLoadingTest` | 10 |
| `DocumentDirectoryContentsTest` | 3 |
| `FileListAdapterProgressTest` | 1 |
| `FileListAdapterEncryptEligibilityTest` | 2 |
| `FileListRestoreStateTest.backgroundLoadRoutesCiphertextDescendantToVaultLauncher` | 1 |

The initial combined command used `:app:testDebugUnitTest` with `--tests` filters
for the eight scopes above and `--offline --no-daemon --console=plain`.
It passed 56 cases. Two test-fixture defects explained the other failures:
Robolectric SDK 35's `CursorWrapper` shadow did not forward `getNotificationUris`,
and a manually written Binder reply had not reset its read position. Both
fixtures were corrected without weakening the production behavior.

Focused verification then covered the remaining cases, avoiding an unchanged
broad rerun:

- The diagnostic run passed
  `*RemoteDirectoryStreamLoadingTest.doesNotFallBackForRemotePermissionFailure`.
  Log: `build/task-verification/sd-diagnostics.log`.
- The SAF class run passed nine cases. The remaining upsert test had expected
  provider enumeration order; it now explicitly selects ascending name order
  and verifies that order along with renamed metadata and removed IDs.
  Log: `build/task-verification/sd-cursor-green.log`.
- The final focused run passed
  `*DocumentFileListLoadingTest.loadingCursorPreviewIsUpsertedByDocumentIdOnCompletion`.
  Log: `build/task-verification/sd-upsert-green.log`.

The cursor tests exercise a blocked all-column read, incomplete and cumulative
snapshots, a paused main loop with 32 ready rows, path-specific size ordering,
ignored hints, mutation restart, cancellation and failure retention. Resolver
tests also exercise rejected sort expressions, permission errors without retries,
unrelated cache mutation, reverse-index rename cleanup, early canonical URI
notifications, custom notification URIs and cursor-only notifications.

Remote tests verify actual Binder false responses and failure replies, bounded
pages without omissions, source closure on EOF/error/explicit close/owner death,
single-iterator rules and a close racing with a blocked read. Existing adapter
and vault-routing tests remain valid.

Independent reviews identified and verified fixes for cumulative reclassification,
invalidated row caches, rejected sort expressions, dropped forced progress and
reverse-index reference lifetime. The final review found no remaining concrete
correctness, resource, cancellation, vault-routing or wire-compatibility defects.

## Coverage and limits

These are deterministic unit tests using blocked reads, content notifications
and controlled main-loop scheduling. Physical SD-card timing is not measured.
No emulator or APK build is needed for these checks.

A provider that blocks inside its initial query cannot expose rows before that
query returns. A provider that ignores sorting cannot reveal the globally first
item before unknown entries are read. The app displays known rows in the selected
order and forwards ordering hints where the provider accepts them. Arriving rows
can move existing rows while loading. Type/name collation and folders-first remain
governed by the app's comparator even if the provider uses a different comparator.

Primary references: [DocumentsProvider](https://developer.android.com/reference/android/provider/DocumentsProvider)
and [AOSP ExternalStorageProvider](https://android.googlesource.com/platform/frameworks/base/+/988b22c44f51/packages/ExternalStorageProvider/src/com/android/externalstorage/ExternalStorageProvider.java).

RED checkpoints remain in local history without pushing or squashing.
