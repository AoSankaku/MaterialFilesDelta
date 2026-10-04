# Sync device verification — 2026-10-05 (JST)

The implemented sync feature was executed against generated data in disposable
virtual environments. The final results passed: 18 distinct Android test methods,
4 focused WebDAV upload lifecycle unit tests, and independent byte/hash audits of
52 distinct folder trees (58 side-manifest comparisons, including repeated
interruption-audit records). No hash mismatches or failed captures remained.

## Environment

- Dedicated headless `MaterialFilesSyncTest` AVD, Android 16 / API 36, x86_64,
  installed 36.1 Google Play system image; writable AVD data inside the ignored
  workspace build directory. Separate emulator 5556 and ADB server 5038.
- Local folders under the emulator's shared Documents storage. Ordinary local
  sync used the default root strategy; the private ext4 native/symlink test
  temporarily disabled root routing and restored the setting afterward.
- WSL2 Ubuntu virtual machine, Python 3.12.3, Paramiko 4.0.0 SFTP server and
  WsgiDAV 4.3.4 / Cheroot 11.0.0 WebDAV server, bound only to VM loopback.
- Fresh UUID-owned server shares, generated test password and ephemeral SSH key.
  No host SSH service, host credentials or existing user data used as sync targets.
- Verification started from `07672d2e`, with the fixes and test tools included in
  the commit containing this report. No remote push is part of this verification.

## Results

| Pair | Foreground one-way | Foreground two-way | Background one-way | Background two-way |
| --- | --- | --- | --- | --- |
| Two emulator Documents folders | Passed | Passed | Passed | Passed |
| Emulator Documents ↔ VM SFTP | Passed, local → server | Passed, both directions | Passed, local → server | Passed, both directions |
| Emulator Documents ↔ VM WebDAV | Passed, local → server | Passed, both directions | Passed, local → server | Passed, both directions |

The six core scenarios included Unicode names, empty files and nested empty
directories, 256 KiB binary content, repeated no-op runs, additions, edits and
tracked deletions. One-way runs retained destination-only files. Two-way runs
propagated independent additions/edits/deletions from both sides. Conflicting
edits stopped the complete plan with both trees unchanged.

Each provider/mode combination also checked ten-file deletion review, stale
approval invalidation with no mutation, and successful execution only after
approval of the refreshed exact plan. Cancellation during a real staged transfer
retained the previous destination and recovery data. Creating an outside
replacement after deletion capture retained that replacement and the captured
original. These cancellation/race cases passed for all three providers.

The actual JNI `renameat2(RENAME_NOREPLACE)` collision check retained both source
and existing destination. Symlink roots/children and ancestor/child vault markers
were rejected by the intended scanner checks without changing either tree.
Manual sync launched from `SyncActivity` completed through the actual foreground
service and persisted its completion log.

## Background and interruption

Background use initially remained off, with no sync job scheduled. Explicit
opt-in scheduled the real JobService. A first ungated preparation exposed Android
starting the periodic job immediately: instrumentation teardown killed its
process during scanning. On restart, all three tasks persisted as
`PAUSED/interrupted`; independent seed comparisons confirmed neither side
changed, no recovery file existed, and all three `INTERRUPTED` logs persisted.

For the final six-case background matrix, the dedicated emulator temporarily
simulated an unplugged 1% battery to hold `BATTERY_NOT_LOW` during preparation.
After instrumentation fully exited, the host audit required all six records to
be fresh `IDLE`, uninitialized, with zero last-run time. It launched the app,
sent it to HOME, and forced its actual JobScheduler job (`0x73790004`). No
instrumentation was active during the sync execution.

All six tasks reached `COMPLETE` and persisted completion logs. A separate
instrumentation invocation after app restart checked exact side-specific
contents and progress: one-way completed 1/1 operation and retained the right
side's extra file; two-way completed 2/2 operations and merged both files. Test
task/storage configuration was removed, background opt-in returned to off, and
the pending job was absent. The emulator battery override was reset.

Forced jobs bypass timing/battery constraints. This verifies execution and
persistence, not natural scheduling latency or physical-device battery behavior.

## Corrections made

1. **Linux root detection:** ancestor vault-marker metadata previously went
   through the provider's automatic root routing above a storage volume.
   Linux validation now uses direct no-follow marker metadata and retains raw
   vault scope, canonical path and symlink checks. Only `ENOENT` means absence;
   permission/I/O failures still stop validation. Real public-folder sync passed.
2. **WebDAV upload lifecycle:** PUT responses were not closed, and a request
   failing before pipe consumption could leave a large producer blocked.
   Responses now close on success/error; failures, early rejection and interrupted
   closure release/cancel the upload while retaining the meaningful error.
   Four focused unit cases verify successful cleanup/idempotent close, HTTP-error
   cleanup, early connection failure and early final rejection.
3. **Test preparation:** provider-safe directory creation, fresh per-invocation
   fixture names, mixed local/remote pairs, strict side manifests and guarded
   background phases avoid counting setup failures or prematurely run jobs as
   successful synchronization.

Before the upload correction, a continuous DAV scenario produced an HTML/status
protocol exception. Independent HTTP probes completed 420 requests, including
empty/chunked PUT, updates, MOVE, DELETE and missing-resource PROPFIND, with
consistent framing. After correction, actual DAV sync/safety scenarios passed
through a response-only transparent diagnostic proxy (8,374 correctly framed
responses) and direct server connections. The original protocol exception did
not recur; the probes do not establish its exact underlying transport cause.

## Independent audit and reproduction

The host read shared-storage files through an emulator ADB-shell tar stream and
hashed their actual bytes. It obtained server-side manifests directly from the
VM filesystem, outside the Android file providers. Sizes, SHA-256 values, names,
directories and retained recovery files matched the device-side manifests for
all 52 distinct trees. Missing captures fail the audit.

See [test tools and commands](../tools/sync-device-test/README.md). Concise logs,
device/server manifests, task state/log evidence, transport framing summary and
`verification-summary.json` are retained under the ignored
`build/sync-device-verification/` directory. Dependencies are pinned in the test
tools' `uv.lock`. Compilation and both APK assemblies passed; unchanged unrelated
tests were not rerun.

The task-owned servers, diagnostic proxy, emulator and dedicated ADB server were
stopped after preserving evidence. Unrelated running emulators/services were not
stopped. Disposable fixture/runtime disks may be removed only after validating
their exact owned absolute paths.

Not covered by this run: SAF grants, a real Nextcloud deployment/login,
other Android versions/ABIs at runtime, physical-device power policy, reboot,
long-duration scheduling or an exhaustive network-fault matrix. The four native
ABIs compiled; runtime JNI verification was x86_64 only.
