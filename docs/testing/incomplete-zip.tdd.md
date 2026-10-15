# Browse completed entries in an incomplete ZIP

The user requested access to ZIP contents while the download is still in
progress. The implemented scope is a contiguous ZIP prefix using unencrypted
STORED or DEFLATED entries. A completed archive keeps the existing native reader.

`ArchiveReader` probes the local ZIP signature and end record through a seekable
channel. If the outer ZIP has no complete central directory, the recovery reader
walks its local records. Only entries whose decompression, declared size and CRC
finish successfully enter the directory index. An unfinished last entry is
excluded; CRC failures, cancellation, other I/O errors and resource-limit failures
remain errors. Opening a recovered entry applies the same checks and budgets.

The existing archive refresh operation reindexes a growing file. Newly completed
entries appear after refresh. No automatic download monitoring was added.

## Test evidence

The initial test compilation identified the absent recovery API and independent
fixture errors involving Kotlin byte XOR. Those fixture errors were repaired;
that compilation is not counted as a clean RED result.

The first combined verification passed the recovery and archive-file-system
tests together with `ArchiveReaderSecurityTest` and `ArchiveReaderSevenZTest`.
Log: `build/task-verification/partial-zip-green.log`.

Independent review then identified an embedded-EOCD ambiguity: a complete ZIP
stored inside an incomplete outer ZIP was mistaken for the outer end record.
The new regression executed and failed its intended assertion; the completed
ZIP64 control test passed. Log:
`build/task-verification/partial-zip-nested-red.log`.

The detector was tightened to validate central-directory offsets, size and
signature against the candidate end record, including ZIP64 footer placement.
It does not trust a matching signature inside an entry's payload.

Validation commands use JDK 21, the installed Android SDK, and
`--offline --no-daemon --console=plain`:

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests '*IncompleteZipArchiveTest' --tests '*IncompleteZipFileSystemTest' --tests '*ArchiveReaderSecurityTest' --tests '*ArchiveReaderSevenZTest' --offline --no-daemon --console=plain
.\gradlew.bat :app:testDebugUnitTest --tests '*IncompleteZipArchiveTest.detectsOuterZip*' --tests '*IncompleteZipArchiveTest.recognizesCompletedZip64*' --offline --no-daemon --console=plain
.\gradlew.bat :app:testDebugUnitTest --tests '*IncompleteZipArchiveTest' --tests '*IncompleteZipFileSystemTest' --offline --no-daemon --console=plain
```

After the detector fix, the final command compiled the app and tests and passed
all 17 new tests (15 recovery-reader tests and two archive-file-system tests),
with no failures, errors or skipped tests. Log:
`build/task-verification/partial-zip-final.log`. The previously passing eight
security and 7Z tests did not need an unchanged rerun. Independent review
confirmed that the embedded-EOCD defect was resolved and found no further
meaningful issues.

The tests cover intact local records without the central directory, STORED and
DEFLATED payload truncation, a partial next header, corrupt CRC, no intact entries,
entry reading and input closure, per-entry and shared expansion budgets,
oversized metadata, interrupted/failed reads, channel position restoration,
maximum-length comments, API 23 charset handling, embedded ZIPs and completed
ZIP64. File-system tests cover actual mounting/listing/reading through the archive
provider and refresh of the same archive root after more bytes arrive.

## Limits and workflow

The missing central directory cannot establish final archive membership, Unix
attributes or overall integrity. Recovery exposes verified local entries only.
Encrypted and other compression methods, self-extracting prefixes, random sparse
download chunks and stream-only providers are outside this recovery path.
This path may decompress preceding records to find and verify entry boundaries;
it is not a random-access substitute for a completed ZIP's central directory.

Tests are generated in memory; no full suite, physical download, emulator or APK
build was needed. No numerical coverage run was performed. Existing archive
hardening edits were present before this task and are preserved; feature changes
are left uncommitted to avoid including those unrelated edits.

Primary references: [libarchive ZIP readers](https://github.com/libarchive/libarchive/wiki/FormatZip)
and [Android ZipInputStream](https://developer.android.com/reference/java/util/zip/ZipInputStream).
