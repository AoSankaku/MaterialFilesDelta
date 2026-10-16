# Extended folder sync intervals

## User journeys and design

Add a 72-hour preset and a Custom option to Check interval, both when creating
a task and when editing an existing task. Preserve None (manual sync only)
and the existing 15-minute default. A custom interval uses whole hours and
minutes (0 through 59); blank components mean zero and the total must be at
least 15 minutes. Zero remains available only through None.

Store exact minutes in the existing task model and repository. Accept valid
durations through Int.MAX_VALUE minutes without overflowing during parsing
or the scheduler's conversion to milliseconds. Custom summaries show the
actual hours and minutes in Japanese and English, including English plurals.
The shared background job and the due-task policy remain unchanged.

The creation form uses inline fields with stable view IDs so an unsaved
custom interval survives activity recreation. The existing task uses a
lifecycle-bound dialog; invalid input keeps it open and cancel makes no
change. Editing the interval while scanning updates the latest locked record
and preserves concurrent progress updates.

## RED

Checkpoint 15bcde37 (`Test: Specify extended folder sync intervals`) contains
seven focused checks that compile and execute. Six fail for the intended
missing behavior: the English/Japanese editors lack 72 hours and Custom,
the creation form lacks Custom, and the manager rejects intervals above
1440 minutes. The due-task boundary check passes as a control: existing
long arithmetic already handles the full interval.

Log: `build/task-verification/sync-custom-interval-red.log`.

The command is `./gradlew.bat :app:testDebugUnitTest` with the following
`--tests` selectors and flags
`-Pkotlin.compiler.execution.strategy=in-process --offline --no-daemon --console=plain`:

```text
me.zhanghai.android.files.sync.SyncConflictUiTest.extendedInterval*
me.zhanghai.android.files.sync.SyncConflictUiTest.customInterval*
me.zhanghai.android.files.sync.SyncManagerNotificationControlsTest.extendedIntervals*
me.zhanghai.android.files.sync.SyncSchedulePolicyTest.extendedIntervals*
```

## Verification scope

Additional tests cover parser boundaries and invalid input, exact localized
labels, task-list summaries, creation validation and recreation, existing
task validation and cancellation, persistence after reopening the database,
and preserving live progress. Related tests retain None, defaults, existing
positive intervals, and scheduler rollback.

All 28 selected checks pass across the feature batch and the focused dialog
rerun. Resource and Kotlin compilation pass. The initial batch
(`build/task-verification/sync-custom-interval-green.log`) passed 26 checks;
the two custom editor tests needed the paused main looper to deliver Dialog's
onShow callback before pressing its positive button. That callback installs
the validation listener. After adding the missing test wait, both methods
pass in `build/task-verification/sync-custom-interval-dialog-green.log`.
No production change was needed for that fixture correction.

The batch uses the same Gradle command and common flags as RED, with these
selectors (each prefixed by `me.zhanghai.android.files.sync.`):

```text
SyncIntervalsTest
SyncIntervalLabelTest
SyncSchedulePolicyTest
SyncConflictUiTest.extendedInterval*
SyncConflictUiTest.customInterval*
SyncConflictUiTest.manualOnly*
SyncConflictUiTest.creatingManualOnly*
SyncConflictUiTest.taskDetailInterval*
SyncConflictUiTest.taskDetailProgressUpdatePreservesScrolledSelectablePaths
SyncManagerNotificationControlsTest.extendedIntervals*
SyncManagerNotificationControlsTest.taskInterval*
SyncManagerNotificationControlsTest.manualOnly*
```

The focused rerun selects `SyncConflictUiTest.customIntervalEditor*` only.
An independent read-only review found no required issue with validation,
overflow, preset mapping, localization, restoration, lifecycle, or updating
the latest task record.

Checks use JUnit/Robolectric with SDK 35 and local DAV fixtures. No physical
device or live Nextcloud access is required for interval configuration. No
numeric coverage report is configured; evidence is limited to the explicit
guarantees above. No full suite is run.
