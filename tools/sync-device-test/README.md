# Disposable Android sync verification

These tests use the application's real Linux, SFTP and WebDAV providers and
`SyncRunner`. SFTP and WebDAV pairs have a shared-storage local source and a
server-backed destination. One-way tests retain destination-only files; two-way
tests propagate changes in both directions. All data is generated test data.

Requirements: Windows PowerShell 7, an installed Android SDK/emulator with the
Android 36.1 Google Play x86_64 image, a readable base AVD configuration, WSL2
Ubuntu with Python 3.11+ and `uv`, and the project's usual Java/Gradle toolchain.
The Python host scripts need only the standard library. The server dependencies
are pinned by `pyproject.toml` and `uv.lock`.

## Isolation

Use a fresh UUID for each complete run. `start-emulator.ps1` copies only base AVD
settings into `build/sync-device-verification/avds/MaterialFilesSyncTest.avd` and
starts a hidden, headless emulator. Its writable disk and ADB keys stay below the
test work directory; it uses its own ADB server port 5038 and emulator port 5556.
The scripts refuse a device whose AVD name differs from `MaterialFilesSyncTest`.
Check for existing instances and reuse the matching test instance. Choose other
unused ports if these are occupied by an unrelated process.

The WSL VM serves **loopback only**. Its generated password, virtual environment,
cache and PID live at `/var/tmp/material-files-sync-runtime-<UUID>`. The fixture
root is `/tmp/material-files-sync-device-<UUID>` with separate SFTP and DAV
shares. These servers do not use a host SSH service, host credentials or existing
user folders. The emulator reaches Windows/WSL loopback at `10.0.2.2`. No
Nextcloud mobile app is required for these generic WebDAV tests.

## Run

Build `:app:assembleDebug` and `:app:assembleDebugAndroidTest` with the configured
Gradle/JDK. Set up a session JSON under the ignored `build` directory:

```json
{
  "runId": "<fresh UUID>",
  "runtimeRoot": "/var/tmp/material-files-sync-runtime-<fresh UUID>",
  "serverRoot": "/tmp/material-files-sync-device-<fresh UUID>",
  "sftpPort": 24561,
  "davPort": 24562
}
```

Start the emulator with `start-emulator.ps1 -SdkRoot <sdk> -BaseAvdConfig <config>
-WorkDirectory <absolute build/sync-device-verification> -EmulatorHome <absolute
build/sync-device-verification/android-home>`. Wait for `sys.boot_completed=1`.
Install both APKs on this exact device using `adb -P 5038 -s emulator-5556 install
-r`; grant notifications and shared-storage access:

```powershell
& $adb -P 5038 -s emulator-5556 shell pm grant me.zhanghai.android.files android.permission.POST_NOTIFICATIONS
& $adb -P 5038 -s emulator-5556 shell appops set me.zhanghai.android.files MANAGE_EXTERNAL_STORAGE allow
```

Launch `start-servers.sh` in WSL with arguments in this order: runtime root,
server root, Linux `/mnt/c/.../tools/sync-device-test` project path, SFTP port,
DAV port. On Windows, use `Start-Process -WindowStyle Hidden` and redirect logs.
Wait for its `READY` JSON. `bootstrap-runtime.sh` generates the credential and
installs dependencies with `uv`; no credential goes into the session JSON.

Run the six core methods together using the host Python helper:

```powershell
python tools/sync-device-test/run-device-tests.py --adb $adb --session build/sync-device-verification/session.json --methods testLocalOneWay,testLocalTwoWay,testSftpOneWay,testSftpTwoWay,testDavOneWay,testDavTwoWay --output build/sync-device-verification/core-tests.log
```

Each core scenario checks initial copies, empty directories/files, Unicode names,
256 KiB binary content, repeated no-op runs, edits/additions/deletions, conflicts,
mass-deletion review, stale approval and refreshed approval. Then run the native
no-replace/symlink test, the cancellation and delete-race methods, and the manual
foreground service method. See `SyncDeviceIntegrationTest.kt` for exact method
names. Each invocation uses a fresh random subdirectory within the session's
owned roots. Fixtures are deliberately retained, including recovery stages and
backups in safety tests, and the audit compares the latest record for each test.

Background verification has three **separate processes**:

1. Run `testPrepareBackground` with the helper. This verifies the initial opt-out,
   creates six new tasks (one-way and two-way for all three providers), explicitly
   opts in, and persists their IDs/expected
   contents. The helper temporarily simulates an unplugged battery at 1% on this
   disposable emulator, holding the job's battery constraint so it cannot start
   during preparation. Let instrumentation finish.
2. Run `audit-device-tests.py` with the same `--adb`, `--session`,
   `--output-dir build/sync-device-verification/audit` and `--background`. It starts
   the app, sends it to HOME, forces its real JobScheduler job, and checks the
   actual SQLite task states and completion logs without instrumentation active.
   It requires all tasks still to be fresh/idle before forcing the job. Forcing
   bypasses timing/battery constraints; it does not test natural scheduling latency.
3. Run `testVerifyBackground`. It checks the independently seeded expected trees
   and persisted logs after app restart, removes only test-owned task/storage
   configuration, and restores the previous background option.

Restore the emulator battery with `adb -P 5038 -s emulator-5556 shell dumpsys
battery reset`. If an earlier ungated prepare phase was interrupted, run
`testResetInterruptedBackgroundPreservesFiles` first: it checks paused states,
exact unchanged seeded contents and retained logs before cleaning only those
task IDs. Use this method only for that specific interrupted prepare phase.

Finally run `audit-device-tests.py` without `--background`. It reads emulator
files through an ADB-shell tar stream, hashes the bytes on the host, and obtains
server-side SHA-256 manifests directly from the WSL filesystem. Both are compared
with the latest device-side manifests. Missing or failed captures fail the audit.
The helper writes concise JSON evidence under the specified output directory.

## Stop and retain evidence

Stop only the server whose command line matches the exact session UUID:

```text
wsl -d Ubuntu --exec python3 /mnt/c/.../tools/sync-device-test/stop-servers.py <UUID>
adb -P 5038 -s emulator-5556 emu kill
adb -P 5038 kill-server
```

These commands retain fixture data for inspection. Do not terminate another
emulator or globally shut down WSL. Before deleting large fixture/runtime/AVD
directories, resolve and validate the exact absolute paths, retain the report and
manifest evidence, and delete only the owned test directories. Deliverable APK
names must include the actual package name, branch and latest HEAD hash.

An emulator run does not certify physical-device power policies, other Android
versions, SAF grants, a real Nextcloud deployment, reboot recovery or arbitrary
network faults. Those require additional environments and test accounts.
