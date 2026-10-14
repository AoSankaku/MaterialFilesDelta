# Dismiss reviewed sync conflict notifications

The user reported that **Sync paused. Review files changed on both sides.**
remained after reviewing changes. The journey was derived from that report:
displaying the current comparison dismisses its task's warning, while conflict
resolution and deletion approval still require their existing explicit actions.

## RED evidence

- `3cfbdfd6`, `Test: Reproduce lingering sync review notifications`.
  Four focused Robolectric cases compiled and executed: three failed because
  viewing a comparison, retiring a run, and accepting a restart retained or
  reposted the warning. The rejected-start guard passed.
  Log: `build/task-verification/sync-review-notification-red.log`.
- `d3d756d7`, `Test: Cover sync review dismissal before run retirement`.
  The strengthened lifecycle case compiled and failed at the assertion that
  displaying the comparison immediately dismisses an active run's warning.
  Independent review identified that waiting for retirement also fails when
  the screen stops before retirement. The final test exercises terminal
  notification calls with the screen stopped.
  Log: `build/task-verification/sync-review-notification-stopped-red.log`.

## Implementation and GREEN evidence

The screen dismisses only a successfully loaded, current comparison. The manager
validates the task's status and comparison fingerprint under its lock, and
records the viewed fingerprint on an active Run. All terminal notification calls
use that same lock and suppress only that Run's reviewed comparison, including
after the screen stops. A new Run starts without the acknowledgement. Accepted
starts also clear their task's old attention notification.

```powershell
.\gradlew.bat :app:testDebugUnitTest `
  --tests '*SyncConflictUiTest.view*' `
  --tests '*SyncConflictUiTest.currentConflictShowsBothVersionsAndRequiresAChoiceBeforePreview' `
  --tests '*SyncConflictUiTest.japaneseScreenSupportsMirrorAndRetainsChoicesAcrossRotation' `
  --tests '*SyncManagerNotificationControlsTest.acceptedManualRunClearsItsOldWarningBeforeTheWorkerStarts' `
  --tests '*SyncManagerNotificationControlsTest.rejectedManualRunKeepsItsReviewWarning' `
  --tests '*SyncManagerNotificationControlsTest.conflictResolutionPreviewRejectsStaleApprovalAndConsumesTheExactApprovalOnce' `
  --tests '*SyncManagerNotificationControlsTest.manualRunConflictPersistsComparisonAndPublishesItsReviewFingerprint' `
  --tests '*SyncManagerNotificationControlsTest.cancelledRunPublishesResumeOnlyAfterActualFinallyAndOldCompletionKeepsSameIdResume' `
  --tests '*SyncNotificationsTest' `
  '-Pkotlin.compiler.execution.strategy=in-process' --offline --no-daemon --console=plain
```

The command passed with 28 tests, zero failures and zero errors:
4 conflict-screen cases, 5 manager cases and 19 notification cases.
Production and test compilation passed as prerequisites.
Log: `build/task-verification/sync-review-notification-green.log`.

| Guarantee | Test | Result |
|---|---|---|
| Viewing the current comparison removes only its warning and preserves conflict/approval state; a later error remains visible | `SyncConflictUiTest.viewingConflictClearsOnlyItsWarningWithoutApprovingChanges` | PASS |
| Terminal calls cannot repost the viewed warning with the screen stopped; a new Run or a different comparison can still notify | `SyncConflictUiTest.viewedConflictWarningStaysDismissedAfterTheScreenStopsAndItsRunRetires` | PASS |
| Accepted conflict, deletion-review and error restarts clear their old warning before the worker starts, preserving another task's warning | `SyncManagerNotificationControlsTest.acceptedManualRunClearsItsOldWarningBeforeTheWorkerStarts` | PASS |
| Missing or stale deletion approval retains the review state and its warning | `SyncManagerNotificationControlsTest.rejectedManualRunKeepsItsReviewWarning` | PASS |

Independent re-review found no additional concrete issues. `git diff --check`
passed. Verification used targeted Robolectric tests; no full suite, physical
device notification-drawer test or coverage-percentage measurement was run.
