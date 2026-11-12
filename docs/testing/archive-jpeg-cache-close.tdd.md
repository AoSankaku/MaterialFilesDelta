# Close archive image streams exactly once

The user reported that opening a JPEG in a completed, unencrypted ZIP returned
to the file list. The reported entry name was `�T���l.jpg`.

The image cache nested `use` on the archive input and on an expanded-size wrapper
whose `close()` delegates to that same input. Both successful and failed copies
therefore closed the archive input twice. For completed ZIPs, the reader's
closeable releases a native libarchive handle on each call, without an
idempotence guard. This provides a plausible native crash path before image
decoding or the atomic cache rename; the user's crash was not captured on a
physical device.

The outer `use` now owns the input exclusively. The wrapper still enforces the
expanded-size limit during copying, and failure or cancellation still removes
the temporary output. No filename conversion or archive encoding preference was
changed. Listing and opening entries use the same configured filename decoding
and compare the resulting names.

## TDD evidence

The journey comes from the user report; no separate plan was used. Checkpoint
`72e71199` records actual runtime RED. Of 17 targeted tests, three failed because
the archive stream closed twice instead of once: successful JPEG extraction,
read failure and expanded-size rejection. The reported filename's cache and
parcelled viewer-startup controls already passed. Log:
`build/archive-jpeg-close-red.log` (ignored).

After the ownership fix, this command compiled the application and tests and
passed **24 tests, zero failures or errors** (`BUILD SUCCESSFUL`):

```powershell
.\gradlew.bat :app:testDebugUnitTest `
  --tests '*ImageViewerFileCacheTest' `
  --tests '*OpenFileIntentTest' `
  --tests '*ImageViewerArchivePasswordTest' `
  --tests '*ArchiveReaderSecurityTest' `
  --offline --no-daemon --console=plain `
  '-Pkotlin.compiler.execution.strategy=in-process'
```

Execution used the installed JDK 21 and Android SDK. Final log:
`build/archive-jpeg-close-green.log` (ignored).

| Guarantee | Evidence |
| --- | --- |
| A successful cache copy closes the decoder once, including memoized reuse | `successfulJpegCopyClosesTheArchiveDecoderExactlyOnce` |
| Read and size-limit failures close once and discard partial output | `failedJpegCopyClosesTheArchiveDecoderExactlyOnceAndRemovesPartialOutput`, `oversizedArchiveEntryIsNotPersistedInTheImageCache` |
| The reported replacement characters survive cache naming and Android intent parceling | `supportsTheReportedReplacementCharactersInCachedJpegNames`, `reportedArchiveJpegNameSurvivesParcelingAndDoesNotFinishTheViewerOnStartup` |
| Cancellation cleanup, cache isolation, vault rejection and password behavior remain covered | Remaining cache tests and `ImageViewerArchivePasswordTest` |
| Archive expanded-size and metadata limits remain covered | `ArchiveReaderSecurityTest` |

The close-count tests use in-memory input streams; the startup test exercises
the actual activity without rendering an image. They do not execute native ZIP
decoding or reconstruct the original bytes behind a garbled legacy filename.
No visible UI, physical-device run or full application test suite was used.
