# Launcher reentry after root Back

## Report and cause

`MatFiles-master-37b9fb5f.apk` includes the earlier breadcrumb initialization and
double-Back fixes. The reported failure is a separate startup task problem:
after leaving storage root `0`, tapping the launcher icon returns to Home without
an exception or recovery screen.

The launcher supplies `MAIN`, `LAUNCHER`, and flags `0x10200000` (`NEW_TASK` and
`RESET_TASK_IF_NEEDED`). `StartupActivity` copied those task flags when launching
`FileListActivity`. On the isolated Android 36.1 device, Android returned start
result code 3 for the forwarded activity, retaining the startup gate as the top
activity. The gate then called `finish()`, leaving no file-list activity.
Starting the gate with an unflagged `adb shell am start` did create FileList.
The earlier device checks used that unflagged path and missed this behavior.

The fix consumes `NEW_TASK`, `CLEAR_TASK`, and `RESET_TASK_IF_NEEDED` at the gate:
the caller has already opened/cleared the task, and FileList continues within it.
Action, categories, data, extras, URI grants, other flags, and the original Intent
are preserved. Flag masking uses APIs available at minSdk 23.

## RED and GREEN

- RED checkpoint: `ec89a451`, `Test: Reproduce launcher task reuse after back exit`.
- `StartupRecoveryTest`: 17 tests, 3 expected assertion failures with the original
  forwarding implementation. Real launcher flags, recovery task clearing, and
  preserving content/grants while consuming task flags are covered.
- GREEN checkpoint: `3a407fbb`, `Fix: Open file lists inside the launcher startup task`.
- All 17 startup tests pass with the final API-23-compatible mask. The related
  `FileListBackNavigationTest` (2) and `DoubleBackToExitOnBackPressedCallbackTest`
  (5) also passed: 24 distinct relevant tests in total.
- Independent review found an API-26-only `Intent.removeFlags()` call during
  implementation. It was replaced by integer masking before the deliverable
  build. The reviewer found no remaining concrete issue in the final change.

Targeted verification:

```powershell
.\gradlew.bat --offline --no-daemon --console=plain :app:testDebugUnitTest `
  --tests 'me.zhanghai.android.files.app.StartupRecoveryTest' `
  --tests 'me.zhanghai.android.files.filelist.FileListBackNavigationTest' `
  --tests 'me.zhanghai.android.files.ui.DoubleBackToExitOnBackPressedCallbackTest'
.\gradlew.bat --offline --no-daemon --console=plain :app:assembleDebug
```

## Device reproduction

The disposable `MaterialFilesSyncTest` AVD uses Android 36.1 / x86_64, with a
hidden emulator on port 5556 and isolated ADB on 5038. Existing app data was
preserved across installation of the old and fixed APKs; no user device was used.

1. Old APK: open with an unflagged explicit launcher Intent and wait for root `0`
   to finish loading. First Back stays in FileList; second Back exits.
2. Reopen with the real launcher flags: Home remains on top; no uncaught app
   exception is recorded. The same failure was verified by actually tapping
   Material Files in the launcher's app drawer.
3. Fixed APK: use the actual launcher icon for initial entry and every reentry.
   Keep an inactive Documents pane and an active root `0` pane, then check the
   pane menu after each restart. Wait for content to load before Back assertions.

The flagged command used to isolate the failure was:

```powershell
adb -P 5038 -s emulator-5556 shell am start -W `
  -a android.intent.action.MAIN -c android.intent.category.LAUNCHER `
  -f 0x10200000 -n me.zhanghai.android.files/.app.StartupActivity
```

Detailed ignored logs are under `build/root-back-*`; UI snapshots use
`/data/local/tmp` so they do not change the observed shared-storage directory.
The test harness retries a null UI root during activity transitions and captures
both stdout and stderr from UIAutomator.

## Final APK acceptance

`MatFiles-master-3a407fbb.apk` was built at the GREEN checkpoint and its v1/v2
signatures verified. The following checks passed on the isolated device:

- Two consecutive root Back exits and real-icon reentries in the live process.
- Cold process restart by real icon, then another root exit and real-icon reentry.
- Left-edge first Back stayed in FileList, right-edge confirmed Back exited, and
  the actual launcher icon reopened the app.
- Three-button navigation first Back stayed, second Back exited, and the actual
  launcher icon reopened the app. The original gesture navigation was restored.
- Both saved panes (`1. Documents` and `2. 0`) survived all five exit/reentry
  cycles and the cold process restart.
- Recovery Retry restored both saved panes. Recovery Reset started one fresh
  root pane. Both use the startup gate and opened FileList successfully.
- No uncaught main-app exception appeared in AndroidRuntime logs after installation
  of the fixed APK.

The main APK is also exported to `%USERPROFILE%\Downloads\localsend-export`;
the repository and export copies are checked for identical SHA-256 hashes.
The documentation commit does not alter the application built at `3a407fbb`.
