# Keep the archive location when opening fails

The user reported being moved to the home/root location when an archive could
not be opened. Missing entries or volumes were eligible for the same automatic
path recovery as deleted ordinary folders. An archive root has no parent inside
its virtual filesystem, so that recovery could immediately select the fallback
storage location and discard the browsing context.

Archive failures now stay on their existing error page. The fragment does not
start ordinary-folder recovery for an archive path, and `recoverPanePath` returns
no replacement for archive paths as a second guard. The existing retry and manual
back navigation remain available. Ordinary missing-folder recovery is unchanged.
Verified download-completion handoff uses its existing independent path; a failed
archive does not acquire a filename-only recovery fallback.

## TDD evidence

The journey was derived from the user's report; no separate plan was used.
Checkpoint `18d45c6d` records runtime RED: the ordinary-archive and nested-archive
tests expected no replacement but received the fallback directory. The ordinary
folder and cancellation controls passed. Log:
`build/archive-pane-recovery-red.log` (ignored).

With the fix, the following command compiled the app and tests and passed all
**10 tests, zero failures or errors** (`BUILD SUCCESSFUL`):

```powershell
.\gradlew.bat :app:testDebugUnitTest `
  --tests '*ArchivePanePathRecoveryTest' `
  --tests '*PanePathRecoveryTest' `
  --offline --no-daemon --console=plain `
  '-Pkotlin.compiler.execution.strategy=in-process'
```

Execution used the installed JDK 21 and Android SDK. Final log:
`build/archive-pane-recovery-green.log` (ignored).

| Guarantee | Evidence |
| --- | --- |
| ZIP, 7Z, `.crdownload` and `.part` archive errors cannot select a fallback directory | `ArchivePanePathRecoveryTest.archiveErrorsDoNotReplaceThePaneWithTheFallbackDirectory` |
| Nested archives keep their containing-archive navigation context | `ArchivePanePathRecoveryTest.nestedArchiveErrorsKeepTheContainingArchiveAndItsNavigationContext` |
| Manual back still reaches the archive's containing folder | Both archive regression tests |
| Ordinary folders still recover and cancellation is preserved | Remaining 2 archive controls and 6 existing `PanePathRecoveryTest` cases |

Tests exercise real archive path construction and the recovery policy without
filesystem decoding or visible UI. No full application suite, physical-device
run, APK assembly or coverage instrumentation was needed for this narrow fix.
