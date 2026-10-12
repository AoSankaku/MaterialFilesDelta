# WebDAV sync scan performance

This benchmark measures repeated, unchanged synchronization through the real
WebDAV client and scanner against an in-process HTTP DAV fixture. It does not
measure the user's Nextcloud server, Wi-Fi, or SD card.

The fixture has 24 small unchanged files under `a/b` on each side. Digests are
warmed before timing. Each measured one-way run includes the initial scan and
final verification, and must preserve its baseline, perform no operations, and
make no content GET requests. A 5 ms delay per PROPFIND makes request latency
measurable. Two runs use the same input shape. The regression gate bounds
PROPFIND counts rather than machine-dependent elapsed time.

Run from the repository root in PowerShell with the normal Android toolchain:

```powershell
$env:SYNC_SCAN_BENCHMARK_LABEL = 'current'
$env:SYNC_SCAN_BENCHMARK_DELAY_MS = '5'
.\gradlew.bat --offline --no-daemon --console=plain :app:testDebugUnitTest --tests me.zhanghai.android.files.sync.SyncScanPerformanceTest
```

Measurements are appended to `app/build/sync-scan-benchmark.csv` as
`variant,iteration,delay_ms,elapsed_ms,depth0_requests,depth1_requests`.

| Variant | Run | Elapsed | Depth 0 | Depth 1 | Content GETs |
| --- | ---: | ---: | ---: | ---: | ---: |
| Before batching | 1 | 4037 ms | 608 | 12 | 0 |
| Before batching | 2 | 3960 ms | 608 | 12 | 0 |
| Batched, with directory guards | 1 | 2827 ms | 144 | 36 | 0 |
| Batched, with directory guards | 2 | 2798 ms | 144 | 36 | 0 |

Metadata requests fell from 620 to 180 per run (about 71%). Average measured
time fell from 3998.5 ms to 2812.5 ms (about 30%). The fixed request budget is
200 for this fixture; it allows the directory entry/exit and ancestor checks.
These results describe this metadata-only fixture, not a general speed-up for
large changed files or the user's hardware.

The hypothesis is that fresh, complete directory snapshots can replace repeated
per-file root/ancestor/attribute requests during read-only scans. Snapshot
validation must reject missing or duplicate self responses, failed members,
invalid names, and differences in directory identity, child names, or metadata.
Entry and exit validation remain mandatory. Generic listing caches are not made
persistent, and the copy/delete safety checks and full verification of changed
content remain required.
Missing snapshot modification times without a reusable strong ETag force a
fresh per-file metadata query and uncached content hashing. Strong version
tags and upload hashes are covered by [the separate content-readback
measurement](NEXTCLOUD_VERIFICATION.md).

To verify correctness separately, run the scanner, runner, and snapshot tests.
Changes during discovery/checking, unexpected new entries, malformed listings,
permission errors, digest-cache reuse, and same-size/same-timestamp edits during
copy or final verification are part of that gate.

```powershell
.\gradlew.bat --offline --no-daemon --console=plain :app:testDebugUnitTest --tests me.zhanghai.android.files.sync.SyncScannerTest --tests me.zhanghai.android.files.sync.SyncRunnerTest --tests me.zhanghai.android.files.sync.SyncDavScanSnapshotTest --tests me.zhanghai.android.files.filelist.WebDavDirectoryLoadingTest
```
