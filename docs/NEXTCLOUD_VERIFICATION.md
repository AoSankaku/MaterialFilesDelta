# Nextcloud version cache and upload verification

This change uses strong `DAV:getetag` values to bind a previously verified
SHA-256 digest to the same file version. The tag is an opaque, case-sensitive
version identifier, not a content hash. Size and file identity must also match.
A legacy cache row without a tag is read and upgraded when a strong tag first
appears. The nullable SQLite cache-column migration preserves existing tasks,
baselines, settings, and logs; cache failure does not disable synchronization.

Nextcloud's `X-Hash: sha256` upload extension asks the server to calculate a
hash from the uploaded stream. Only a single valid `X-Hash-SHA256` response is
used. Stored `OC-Checksum` properties are not proof of server calculation.
The upload receipt is exposed only after successful stream closure. An incorrect
computed hash stops before publishing, even if no usable ETag was returned.

Skipping a stage GET also requires a single strong response `ETag` or
`OC-Etag`, agreement if both appear, and fresh stage metadata with the same tag,
expected size, and regular-file type. Missing, weak, malformed, conflicting, or
duplicate values fall back to a full content readback. Normal browser PUTs and
generic WebDAV synchronization do not request this extension. Opt-in requires
a saved Nextcloud root, or a saved WebDAV root containing canonical
`remote.php/dav/files/<user>` or `remote.php/webdav` path segments, with matching
authority and stage-path containment. Installation subdirectory prefixes are
supported.

Source revalidation, existing-target checks, backup checks before deletion,
published-target verification, and changed-file final verification continue
to hash contents. WebDAV hash completion uses fresh metadata and bypasses the
one-shot directory cache used by the browser.

The protocol is documented in [Nextcloud's WebDAV API](https://docs.nextcloud.com/server/stable/developer_manual/client_apis/WebDAV/basic.html).
That document distinguishes computed upload hashes from checksums merely stored
by clients. Strong tag comparison follows [RFC 9110](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.8.3).

## Reproducible measurement

The tests use the real application WebDAV provider against a disposable,
in-process HTTP DAV server under Robolectric API 35 on Windows. They do not
measure a production Nextcloud deployment, Wi-Fi, or an SD card. No artificial
request delay is added. Content GET counts and bytes are the performance gates;
elapsed time is diagnostic and depends on the host and JVM warm-up.

The cache case warms four 256 KiB files with epoch modification times, then
performs two unchanged scans using the previously produced cache. Each scan
must return identical SHA-256 entries. The upload case transfers a 1 MiB file
to an empty destination in two independent runs. Each run must complete with
the expected SHA-256 baseline and exact target bytes. Its counts include only
destination GETs; source reads and the PUT itself are excluded.

Baseline measurements were taken on `398709f0`, before production edits. The
new request-count assertions deliberately failed there after content correctness
checks passed. The upload baseline was repeated to obtain two full rows before
asserting its counts.

Run from the repository root in PowerShell with the normal Android toolchain:

```powershell
$env:NEXTCLOUD_VERIFICATION_BENCHMARK_LABEL = 'current'
.\gradlew.bat --offline --no-daemon --console=plain :app:testDebugUnitTest --tests me.zhanghai.android.files.sync.NextcloudVerificationPerformanceTest
```

Rows append to `app/build/nextcloud-verification-benchmark.csv` as
`variant,case,iteration,elapsed_ms,content_gets,bytes,stage_gets`.

| Case | Variant | Run | Content GETs | Readback bytes | Stage GETs |
| --- | --- | ---: | ---: | ---: | ---: |
| Unchanged cache scan | Before | 1 / 2 | 4 / 4 | 1 MiB / 1 MiB | 0 / 0 |
| Unchanged cache scan | Strong ETag | 1 / 2 | 0 / 0 | 0 / 0 | 0 / 0 |
| Upload destination | Before | 1 / 2 | 3 / 3 | 3 MiB / 3 MiB | 1 / 1 |
| Upload destination | Computed SHA-256 + strong ETag | 1 / 2 | 2 / 2 | 2 MiB / 2 MiB | 0 / 0 |

Measured elapsed times were 67/62 ms before and 33/28 ms after for cache scans.
Upload runs were 815/406 ms before and 568/505 ms after. The noisier upload
timings do not establish a reliable wall-clock speed-up; the destination
readback byte count fell by one third in both runs.

The cache result applies specifically to unchanged files whose modification
time is unavailable. Servers already supplying usable modification times may
have avoided these GETs with the previous cache. The upload optimization can
remove one full destination readback per successful upload; retained checks
still consume bandwidth. These are byte-count reductions, not a claimed
percentage improvement in overall synchronization time.

## Correctness checks

Focused tests cover tag changes with identical size/time, missing and weak tags,
duplicate properties and headers, legacy database migration, changes during
discovery/hashing/directory exit, and UI-cache reseeding during a hash. Upload
tests cover unsupported response headers, mismatched hashes without ETags,
stage mutation, retained backup reads, and a final target mutation even when
the server reuses its tag. Protocol tests cover receipt timing and failure.

```powershell
.\gradlew.bat --offline --no-daemon --console=plain :app:testDebugUnitTest --tests '*SyncEntityTagCacheTest' --tests '*SyncDigestCacheTest' --tests '*SyncRepositoryTest' --tests '*SyncDavScanSnapshotTest' --tests '*SyncScannerTest' --tests '*SyncServerHashUploadTest' --tests '*SyncRunnerTest' --tests '*DavResourceCompatTest' --tests '*NextcloudUploadHashEligibilityTest' --tests '*WebDavDirectoryLoadingTest'
```

The existing Windows symlink privilege skips in runner tests are unrelated to
the WebDAV extension. Actual server response support depends on the Nextcloud
version and any proxy preserving the response headers. Unsupported servers
retain the full stage readback.

Verification on 2026-10-12: 124 distinct targeted tests passed across the cache,
repository, scanner, snapshot, runner, browser, eligibility, receipt, upload,
and measurement checks. Two existing runner tests were skipped for Windows
symlink privileges. No full-suite or production-server speed measurement is
claimed.
