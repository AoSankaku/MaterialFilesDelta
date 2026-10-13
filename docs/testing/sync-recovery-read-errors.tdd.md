# Sync recovery read failures and retries

## Report and cause

Recovery reported `Recovery comparison changed; review it again` while a reload
reported a DNS read failure. Ordinary Nextcloud browsing on the same phone still
worked. That observation does not establish whether recovery's additional reads
succeeded; both paths use the same WebDAV client for the same server authority.

Two defects were reproduced without contacting the user's server:

1. A failed version read became an unreadable comparison. Applying an already
   reviewed action then reported a changed comparison instead of the read error.
2. The WebDAV I/O exception conversion used `cause` inside the new exception's
   `apply` block. That referred to its own null cause, losing the original I/O
   exception and its nested DNS cause. An explicit outer receiver preserves it.

The recovery engine now distinguishes failed reads from successful reads whose
contents changed. Inspection retries only recognized transient network causes,
with an initial attempt and two retries after 2 and 10 seconds. Each attempt
revalidates roots and creates a fresh inventory/comparison cache. File-changing
operations and journal transitions are outside the retry boundary.

## RED checkpoints

- `0995a074`, `Test: Reproduce recovery DNS errors reported as changed files`:
  the engine test compiled and ran, expecting `SyncRecoveryReadException` but
  receiving `SyncRecoveryException` with the changed-comparison message.
  Log: `build/task-verification/recovery-read-red.log`.
- `94d00c5c`, `Test: Reproduce lost WebDAV I/O exception causes`:
  the converter test compiled and ran, expecting the original I/O exception as
  the cause but receiving null. Paths and reason remained correct.
  Log: `build/task-verification/dav-exception-red.log`.

## GREEN verification

The focused offline run passed 9 tests with no failures or errors:

- WebDAV converter: 1 test preserves the original exception and paths.
- Retry helper: 5 tests cover bounded attempts/delays, fresh successful results,
  non-retryable HTTP/TLS/recovery/cancellation/interruption failures, interruption
  during waiting, and callback cancellation before the next read.
- Recovery engine: 3 tests cover persistent wrapped DNS failure with its cause
  and exactly three reads, zero file mutations or journal changes on that failure,
  transient failure followed by fresh validation and one restoration, and refusal
  to mutate when the successfully read stage actually changed.

```powershell
.\gradlew.bat :app:testDebugUnitTest `
  --tests 'me.zhanghai.android.files.provider.webdav.DavExceptionExtensionsTest' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryReadRetryTest' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryEngineTest.failedRevalidationReportsUnderlyingReadFailureWithoutAnyMutation' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryEngineTest.transientReadFailureRetriesFreshComparisonBeforeApplyingOnce' `
  --tests 'me.zhanghai.android.files.sync.SyncRecoveryEngineTest.changedLegacyStageInvalidatesPinnedComparisonBeforeAnyMutation' `
  '-Pkotlin.compiler.execution.strategy=in-process' --offline --no-daemon --console=plain
```

Log: `build/task-verification/recovery-dns-green.log`.
`git diff --check` also passed. Independent review found no concrete safety issue
in the production retry boundaries; incorrect integration fixture expectations
were corrected before the passing run. The test server and substituted clients
are restored/closed in `finally` blocks.

## Limits

The integration tests use a local WebDAV fixture with injected I/O/DNS failures.
They prove the exception handling and retry behavior, not the historical cause
of DNS failure on the user's phone. No user files, server configuration, DNS
configuration or task roots were modified. Coverage here records tested
scenarios; no line or branch coverage percentage was measured. No full suite or
real-device recovery run was performed for this change.
