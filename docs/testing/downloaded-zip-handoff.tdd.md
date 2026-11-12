# Follow a completed browser ZIP download

The user's requested journey is to browse a downloading ZIP and automatically
continue in the completed file without losing the current directory or list
position. This document records the implementation and targeted TDD evidence;
there was no separate plan file.

## Behavior

- Recognize `name.zip.crdownload`, `name.zip.part`, and Firefox-style
  `name.<8 ASCII letters/digits/_/->.zip.part` names, including names with multiple
  extensions. Other partial downloads are not treated as ZIP archives.
- While the archive pane is resumed, check about once per second on IO. Stop
  checking when its view stops or the user leaves the archive. Recent-files mode
  does not query the archive source.
- Capture the temporary file's provider key while it exists. Follow only a unique
  regular, non-symlink sibling with the same key, sufficient size, and a complete
  ZIP structure, after the temporary name has definitely disappeared.
- Verify the same captured download again after preparing the new archive caches,
  so a replacement file or restarted download cannot use an old verification.
- Rebase the current path, nested archive paths, backward/forward history and
  selection. Preserve historical layout states and the visible file's pixel
  offset even if the completed archive adds entries before it.
- Prepare archive indexes/password transfer on IO and retain the prepared target
  paths strongly through publication. Invalidate old and completed directory
  caches and retain remapped rows while the completed listing loads.
- Briefly defer missing-source recovery across a rename visibility gap. Process
  the latest failure if handoff cannot be established, including after resuming.

## Identity and format limits

The file key must remain stable across rename. Linux device/inode identities and
SMB servers with nonzero file IDs provide this evidence. Providers with missing
or path-dependent identities are left unchanged rather than guessing from a
filename, timestamp, or sampled prefix. The original identity must have been
captured before the temporary file disappeared. No browser database, download
history, private app storage, background service, or file mutation is required.

Unknown, denied, or interrupted metadata access is not proof that a source has
disappeared. Ambiguous candidates, symbolic links, non-ZIPs, truncated central
records, and inconsistent directory counts do not trigger handoff. Existing
incomplete-ZIP recovery limits remain unchanged; completion validation does not
inflate entries or replace the reader's content/CRC checks.

## RED

Checkpoint `511cebc3` adds the initial filename, identity, positive-completion,
foreground-monitor and navigation-state specifications. The focused test task
failed compilation because `DownloadZipNames`, `DownloadedZipHandoff`,
`IncompleteZipArchive.isComplete`, `monitorArchiveDownloads` and the path-rebase
APIs did not exist. This is compile-time RED for new APIs, not a claim that those
tests ran before implementation. Log: `build/download-zip-red.log` (ignored).

## Verification

Commands use the installed JDK 21 and Android SDK, offline Gradle,
`--no-daemon --console=plain`, and
`'-Pkotlin.compiler.execution.strategy=in-process'`.

```powershell
.\gradlew.bat :app:testDebugUnitTest `
  --tests '*DownloadedZipHandoffTest' `
  --tests '*IncompleteZipArchiveTest' `
  --tests '*ArchiveDownloadNavigationTest' `
  --tests '*ArchiveDownloadMonitorTest' `
  --tests '*ArchiveDownloadScrollTest' `
  --offline --no-daemon --console=plain `
  '-Pkotlin.compiler.execution.strategy=in-process'
```

The initial GREEN attempt compiled the app and tests, then exposed test-fixture
issues: a missing Robolectric broadcast permission and a Mockito vararg matcher.
These were corrected before retrying. Real filesystem/symlink operations were
replaced with an in-memory provider fixture for portable Windows execution.

Independent review additionally identified and drove fixes for main-thread
archive-lock waits, reused temporary filenames, deferred-error lifecycle gaps,
weakly retained prepared filesystems, invalid central-directory signatures, and
identity changes while asynchronous preparation was running.

## GREEN and regression results

The focused command above passed **38 tests, zero failures or errors**, including
the new monitor/navigation/scroll tests and extended incomplete-ZIP tests. Log:
`build/download-zip-green.log` (ignored). The real RecyclerView scroll test inserts
five completed entries before the visible file and confirms that its row moves
from index 20 to 25 while retaining the same -11 pixel offset.

The following related existing tests were then run without rerunning the focused
group:

```powershell
.\gradlew.bat :app:testDebugUnitTest `
  --tests '*IncompleteZipFileSystemTest' `
  --tests '*ArchiveReaderSecurityTest' `
  --tests '*ArchiveReaderSevenZTest' `
  --tests '*NestedArchiveNavigationTest' `
  --tests '*TrailDataSnapshotTest' `
  --tests '*FileListRestoreStateTest' `
  --tests '*RarArchiveRecognitionTest' `
  --offline --no-daemon --console=plain `
  '-Pkotlin.compiler.execution.strategy=in-process'
```

Result: **21 tests, zero failures or errors**. Log:
`build/download-zip-regression.log` (ignored). Both commands included app/test
compilation and completed with `BUILD SUCCESSFUL`; **59 tests passed in total**.
The final independent review found no remaining actionable issues in the fixes.

| Guarantee | Evidence |
| --- | --- |
| Naming, exact identity, completed ZIP, symlink/ambiguity/unknown rejection | `DownloadedZipHandoffTest` (7 tests) |
| Positive completion, malformed central records, ZIP64 and existing prefix recovery | `IncompleteZipArchiveTest` (18 tests) |
| Automatic worker checks, navigation cancellation and resumed lifecycle | `ArchiveDownloadMonitorTest` (4 tests) |
| Trail/history/selection/search/cache preservation, filename reuse and revalidation | `ArchiveDownloadNavigationTest` (8 tests) |
| Same visible file and pixel offset after entry insertion | `ArchiveDownloadScrollTest` (1 test) |
| Existing archive security, filesystem, formats and navigation | Related regression group (21 tests) |

No visible browser, emulator, physical browser download, or APK build was started.
The tests exercise a deterministic in-memory file provider, real lifecycle
observers and a real RecyclerView. Full browser/device integration and numerical
coverage instrumentation were not run; the full application suite was not needed
for this focused change.
