# Back gestures and delayed startup

Journeys were derived from the reported Android crash and failed browsing-state reset.

- At a browsing root, the first completed back action warns; a second action within the confirmation interval exits. This protection must already exist while a pane is restoring.
- File pickers retain immediate cancellation.
- Swipes beginning inside Android's left/right system gesture insets cannot preview or navigate panes or open the drawer. Interior swipes and navigation without side gesture insets continue to work.
- A fresh pane or a pane whose browsing state was reset can finish restoring after its view is already STARTED without reading an absent trail.
- Updating the faulty APK allows the existing recovery screen's reset and retry operations to open the file list.

## RED evidence

Commands used the repository's offline Gradle wrapper with JDK 21 and `--no-daemon --console=plain`.

| Target | Actual result before the production fix | Checkpoint |
| --- | --- | --- |
| `:app:testDebugUnitTest --tests '*FileListStartupTest.alreadyStarted*'` | 2 executed, 1 failed with the reported `NullPointerException` at `BreadcrumbLiveData.kt:28`, because `trailData` was null. | `a35cd066` |
| `:app:testDebugUnitTest --tests '*FileListBackNavigationTest' --tests '*FilePaneGestureLayoutTest'` | Pending-restore back finished the activity on its first press; system-edge swipes invoked the pane classifier twice. | `ae0c7cca` |
| `:app:testDebugUnitTest --tests '*StartupRecoveryTest.recoveryRetryLaunchesPersistentLauncherBrowsingSession'` | The actual Android restart adapter emitted an intent that failed `Recovery retry must open the persistent launcher session`. | `7982ffbd` |

The initial combined back run also exposed fixture failures: the SDK 29 gesture tests had not initialized `AppProviderKt.application` or installed the default test filesystem independently of suite order. Detached views also reported zero window coordinates. The corrected fixture attaches the panes to a real Robolectric window and stubs only the platform's root insets. Assertions remain unchanged; production uses the actual root insets without a test-only fallback.

The unchanged delivered APK `MatFiles-master-598ab267.apk` was installed on a disposable, headless Android 36.1 emulator. A cold launch produced the exact reported stack. Relaunching, pressing **Reset browsing state and retry**, and waiting for startup produced the same `BreadcrumbLiveData.kt:28` exception again. Logs are retained under ignored `build/back-startup-device/`.

## GREEN evidence

| Guarantee | Actual passing target | Evidence |
| --- | --- | --- |
| Pending-restore back warns rather than finishing; a picker still cancels immediately. Timeout, reset, and transient callback priority remain intact. | `FileListBackNavigationTest`, `DoubleBackToExitOnBackPressedCallbackTest` | First back GREEN attempt: all 7 relevant tests passed; the 2 fragment tests passed again after the startup-order fix. |
| Both physical window edges are excluded, an offset pane's interior left edge still works, zero insets preserve swipes, and ignored/canceled streams do not commit pane changes. | `:app:testDebugUnitTest --tests '*FilePaneGestureLayoutTest'` | `build/back-gesture-green-insets.log`: 15 tests, no failures; checkpoint `cdd64aa4`. |
| Clipped, offset header/FAB/content regions and excluded controls still classify correctly. | `FilePaneGestureRegionsTest` | All 4 passed in the first back GREEN attempt; production classifier unchanged. |
| STARTED observers wait for an absent trail, recompute after root updates/initialization, and root/nested navigation is correct. Restored state, repairs, and asynchronous persistence remain intact. | `:app:testDebugUnitTest --tests '*FileListStartupTest' --tests '*FileListRestoreStateTest' --tests '*FileListBackNavigationTest' --tests '*FilePaneRecoveryTest' --tests '*FilePaneStatePersistenceTest'` | `build/back-startup-green.log`: 19 tests, no failures; checkpoint `9a5f2bb7`. |
| Recovery restart forwards MAIN/LAUNCHER into the persistent browsing session, preserving task restart flags and the existing recovery/reset behavior. | `:app:testDebugUnitTest --tests '*StartupRecoveryTest'` | `build/back-retry-green.log`: 16 tests, no failures; checkpoint `6f6a4cc5`. |

These targets establish 59 distinct passing tests, reusing unchanged earlier results instead of rerunning the entire suite. Independent review found no concrete defects in the cumulative production changes, including the recovery restart fix.

## Android device evidence

The final main-app debug APK is `MatFiles-master-6f6a4cc5.apk`, built from `master` at `6f6a4cc5` with `:app:assembleDebug`. SDK `apksigner verify --verbose` confirmed v1 and v2 signatures before the file was renamed. The filename is 28 characters. Only this final APK is exported; the earlier `9a5f2bb7` build was an intermediate device-check build.

The headless Android 36.1 emulator used isolated ADB port 5038 and emulator port 5556. No physical phone was connected. The following checks passed on the final APK:

| User behavior | Observed result | Evidence under `build/back-startup-device/` |
| --- | --- | --- |
| Interior swipe adds a pane and rightward interior swipe returns to the previous pane. | Exactly two panes; pane 2 opens Documents and pane 1 remains at the storage root. | `final-prepare.log`, `final-two-panes.xml`, `final-documents.xml`, `final-previous.xml` |
| Normal Retry after process death retains persisted browsing. | `1. 0` and `2. Documents` both return, and selecting pane 2 restores Documents. | `final-retry-resumed.log`, `final-retry-panes.xml`, `final-restored-documents.xml` |
| System back inside Documents navigates up. | Storage root is shown, activity remains open. | `final-nested-back.xml` |
| Root back with left/right system edge gestures. | First completed gesture keeps the activity; the second within the interval exits. | Assertions in `final-buttons.log` before the legacy-mode section |
| Root back with three-button navigation after configuration settles. | First key event keeps the activity; the second exits. | `final-buttons-legacy.log` and subsequent top-activity check |
| Reset browsing state and retry with the original gesture navigation. | File list opens with one fresh durable pane, without the previous NPE. | `final-reset-gesture.log`, `final-reset-success.xml`, `final-reset-panes.xml` |
| Uncaught application exceptions across final checks. | Zero; AndroidRuntime error output is empty. | `final-runtime.log`, `final-verification.json` |

The device harness waited for file-list loading and HOME/onStop completion before testing durable restoration. Initial attempts that swiped during loading or force-stopped before onStop were not accepted as persistence evidence. Transient UI-automation null-root results during process/Activity transitions were handled by waiting for the actual file-list view. Navigation-mode switching was also allowed to finish before the legacy-button assertions. An empty log-output collector was corrected after the button assertions passed; the empty AndroidRuntime log was independently confirmed. These were harness corrections, not app-code changes.

## Coverage and limits

Verification targets the affected lifecycle, restoration, back dispatch, and gesture behavior. No full-suite or numerical coverage run is justified for this localized fix. The device check uses an isolated emulator and dedicated ADB server; it does not claim verification on the user's physical phone.

The RED and GREEN checkpoint commits remain in local history and are not pushed or squashed.
