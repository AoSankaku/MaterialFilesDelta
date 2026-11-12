# Confirm legacy Japanese ZIP filename repair

The user requested a modal when ZIP entry names are garbled, especially Japanese
folders, with automatic repair available for browsing and extraction. This is
implemented as a per-open-archive decoding choice; the original ZIP is never
rewritten. The dialog offers **Repair automatically**, **Keep current names** and
**Cancel**, with a before/after example in Japanese and English.

## Scope and safeguards

When the configured encoding is UTF-8, complete ZIP central-directory metadata
is probed on Android 7.0/API 24 or later. Invalid UTF-8 names can produce a
Windows-31J suggestion only if strict decoding and exact encoding round-trip
succeed and the result contains Japanese characters. This includes Windows
extensions and Japanese characters containing a backslash byte in Shift_JIS.

Valid UTF-8, UTF-8 flags and CRC-verified Unicode path extra fields are respected.
Unflagged UTF-8 mixed with legacy names prevents an archive-wide suggestion.
Already lost character bytes cannot be reconstructed; a literal replacement
character in a valid UTF-8 name is left alone. Incomplete/non-ZIP inputs, Android
6.0, non-UTF-8 defaults and unavailable seekable channels retain the existing
reader/settings behavior without an automatic suggestion.

The normal bounded archive index pass happens before the optional metadata
probe, and names are not published until the user resolves a suggestion. The
probe has a 16 MiB read cap and entry/name limits. It does not decompress content,
does not own a supplied channel, and does not suppress cancellation or nested
password/user-action requests. Existing extraction traversal/symlink safeguards
remain in effect after the corrected names are decoded.

Both indexing and reopened streams receive the same selected encoding. The Java
charset stays Windows-31J; only native ZIP header decoding uses the CP932 alias.
The native option is limited to an explicit ZIP choice, preserving existing
global settings and RAR multivolume behavior. The upstream
[libarchive ZIP reader](https://github.com/libarchive/libarchive/blob/master/libarchive/archive_read_support_format_zip.c)
defines `hdrcharset` and gives the UTF-8 filename flag priority over that option.
This source inspection is not an Android native-runtime test.

The choice survives refresh and verified download-completion handoff. A restored
path containing old, lossy folder names returns to the affected archive root
after repair. Inline dialogs wait for a resumed screen, serialize requests and
retain distinct archive identities. Cancel stays at the current pane's error
page. Extraction uses the existing foreground/background user-action presentation
and retries the scan before creating any destination files.

## TDD evidence

The test journeys were derived from the user request; no separate plan was used.

- `0b68b37b`: compile-time RED. New tests reference the missing detector,
  confirmation request/dialog and extraction preparation APIs. Log:
  `build/zip-name-encoding-red.log` (ignored).
- `4b7e059c`: runtime RED. The queued-different-archives test lost the second
  dialog after completing the first request. Log:
  `build/zip-name-encoding-dialog-red.log` (ignored).
- GREEN: **27 new tests**, zero failures/errors, plus **30 existing regression
  tests**, zero failures/errors. Logs: `build/zip-name-encoding-green.log` and
  `build/zip-name-encoding-regression.log` (ignored). Both builds succeeded with
  the installed JDK 21 and Android SDK.

New behavior:

```powershell
.\gradlew.bat :app:testDebugUnitTest `
  --tests '*ZipFileNameEncodingDetectorTest' `
  --tests '*ArchiveNameEncodingPromptTest' `
  --tests '*ArchiveNameEncodingPreparationTest' `
  --offline --no-daemon --console=plain `
  '-Pkotlin.compiler.execution.strategy=in-process'
```

Existing regression coverage:

```powershell
.\gradlew.bat :app:testDebugUnitTest `
  --tests '*ArchivePasswordPromptTest' `
  --tests '*ArchiveExtractionFileNameTest' `
  --tests '*ArchiveExtractionPolicyTest' `
  --tests '*DownloadedZipHandoffTest' `
  --tests '*IncompleteZipFileSystemTest' `
  --tests '*ArchiveReaderSecurityTest' `
  --tests '*NestedArchiveNavigationTest' `
  --offline --no-daemon --console=plain `
  '-Pkotlin.compiler.execution.strategy=in-process'
```

| Guarantee | Evidence |
| --- | --- |
| Japanese folder/filename detection, UTF-8 and Unicode metadata controls, mixed/invalid input, old Android and optional-probe fallback | 14 `ZipFileNameEncodingDetectorTest` cases using real generated ZIP metadata |
| Repair/keep/cancel, nested targets, queued same/different archives, detached/stale requests, background intent parceling and refresh/handoff | 10 `ArchiveNameEncodingPromptTest` cases using Robolectric dialogs without visible UI |
| Scan retry precedes copy, cancellation returns without copy, unrelated errors remain errors | 3 `ArchiveNameEncodingPreparationTest` cases |
| Existing extraction names/security, passwords, nested navigation and download completion | 30 existing regression tests |

Independent review found and verified fixes for queued-dialog identity, canceled
failure rendering, immediate-completion job ownership and best-effort probe
acquisition. Native archive payload decoding and physical-device rendering were
not executed on this Windows host. No visible browser/emulator, full application
test suite or new library dependency was required.
