# Folder sync detail UI and independent result status

## User journeys and design

The user requested a comprehensive cleanup of the folder sync controls and
identified the task detail/settings screen as the priority. Keep every existing
operation while making the current result and next action easier to find.

Group detail content into result/actions, folders, scheduling, and advanced
settings. Show one primary action at a time: Pause during a run, otherwise Sync,
Resume, conflict/deletion review, or recovery as appropriate. Logs remain close
to the result. Existing background/network/log settings, cache clearing and
task removal remain reachable in an advanced disclosure with saved state.
Confirmation, approval, recovery, notification and busy-state protections are
unchanged. Interval and reference editing remain available during a scan.

Separate the recorded execution result from whether scheduling is enabled,
both in detail and in the task list. Disabling an inactive task must retain
COMPLETE, ERROR or PAUSED with its timestamp, counters and details. Disabling
an active scan/transfer still cancels it; reenabling an ordinary paused task
retains the existing behavior that makes it eligible for future scheduling.
No scheduler, interval, reference or persistence schema is changed.

Older versions replaced inactive results with PAUSED on disable. When the
record has a previous run but no reason identifying that pause, show that the
previous result is unavailable. Optional/pruned logs and the initialized flag
are not evidence for inventing a successful result.

Use native controls, readable text and status icons rather than color alone.
Setting rows wrap, expose their purpose and value, and have accessible touch
targets. A 320dp viewport at 200% font scale must not truncate control labels.
Progress updates preserve both disclosure state and selectable-path scroll
position. Avoid layout-change animations during background updates.

## RED

Checkpoint a2d179e1 (`Test: Preserve sync results when scheduling is disabled`)
records three runtime failures after successful compilation:

- The manager replaces COMPLETE with PAUSED when disabling an inactive task.
- English and Japanese detail views show scheduling-off text in place of the
  completed execution result.

An initial English expectation used a different wording; it was corrected to
the actual existing localized status resource before the final RED run and
checkpoint. The final failures are the intended result-loss defects.

Evidence: `build/task-verification/sync-ui-red.log` and
`build/task-verification/sync-ui-red-results/TEST-*.xml`.

Command: `./gradlew.bat :app:testDebugUnitTest`, selecting
`SyncManagerNotificationControlsTest.disablingAnInactiveTask*` and
`SyncConflictUiTest.disabledSchedulingDoesNot*` with the package prefix
`me.zhanghai.android.files.sync.` and flags
`-Pkotlin.compiler.execution.strategy=in-process --offline --no-daemon --console=plain`.

## Verification intent

| Guarantee | Test |
| --- | --- |
| Disable preserves stored outcomes and timestamp; scheduling stays blocked | disablingAnInactiveTaskPreservesItsLastSyncResult |
| Disabled detail results remain readable in Japanese and English | disabledSchedulingDoesNotReplaceTheLastSyncStatus* |
| List outcomes, schedule status and accessibility descriptions remain distinct | taskListSeparatesResultsAndScheduling* |
| Exactly one primary action for idle, active, paused and review states | taskDetailShowsOnePrimaryActionForEveryRunState |
| All advanced controls remain reachable and expanded state survives updates/recreation | advancedTaskSettingsStayExpandedAcrossProgressAndRecreation |
| Control labels and touch targets fit a narrow viewport at 200% font scale | taskDetailControlsWrapAtLargeFontScale |
| Recovery remains available from the primary action | recoveryRequiredTaskRoutesItsPrimaryActionToRecoveryScreen |
| Existing settings, approval guards and scroll behavior remain intact | Related interval, reference, navigation and manager guards |

Checks use targeted SDK 35 Robolectric tests and local fixtures, not the full
suite. Layout geometry checks do not claim physical-device visual verification.
No numeric coverage report is configured; coverage claims refer to the explicit
user journeys above. Existing unrelated work is excluded from the committed
change and from the deliverable APK.

## GREEN

All 53 selected guarantees pass across the initial batch and focused rerun.
Compilation passes. The initial batch passed 48 tests and failed five old
assertions that expected interval values to be repeated in the folder-mode
summary. Those values now appear in their dedicated editable scheduling row.
After moving the assertions to that row, all five pass without production
changes. This preserves the saved-value and visible-value checks while allowing
the intended removal of duplicated information.

Evidence: `build/task-verification/sync-ui-green.log`,
`sync-ui-initial-results/TEST-*.xml`,
`sync-ui-schedule-rows-green.log`, and
`sync-ui-schedule-rows-results/TEST-*.xml` under the same directory.

The batch uses the common Gradle task and flags above, with these selectors
prefixed by `me.zhanghai.android.files.sync.`:

```text
SyncConflictUiTest.disabledSchedulingDoesNot*
SyncConflictUiTest.taskListSeparates*
SyncConflictUiTest.taskDetailShowsOnePrimary*
SyncConflictUiTest.advancedTaskSettings*
SyncConflictUiTest.taskDetailControlsWrap*
SyncConflictUiTest.recoveryRequiredTaskRoutes*
SyncConflictUiTest.taskDetailProgressUpdatePreservesScrolledSelectablePaths
SyncConflictUiTest.taskDetailInterval*
SyncConflictUiTest.manualOnly*
SyncConflictUiTest.creatingManualOnly*
SyncConflictUiTest.customInterval*
SyncConflictUiTest.extendedInterval*
SyncConflictUiTest.scheduleAnchor*
SyncConflictUiTest.syncNavigationFactories*
SyncConflictUiTest.sameTaskIntent*
SyncConflictUiTest.differentTaskAndCreateIntents*
SyncManagerNotificationControlsTest.disablingAnInactiveTask*
SyncManagerNotificationControlsTest.taskToggle*
SyncManagerNotificationControlsTest.disablingAndReenablingPreservesAttention*
SyncManagerNotificationControlsTest.taskInterval*
SyncManagerNotificationControlsTest.manualOnly*
SyncManagerNotificationControlsTest.scheduleAnchor*
SyncSchedulePolicyTest
SyncScheduleAnchorTest
```

The focused rerun selects `taskDetailIntervalCanChange*`,
`manualOnlyIntervalIsSelectable*` and `extendedIntervalPreset*` from
`SyncConflictUiTest`. An independent read-only review found no required issue
with action routing, retained settings, guards, state preservation or layout.
