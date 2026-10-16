# Manual-only interval for folder sync

## User journeys and design

Derived from the user's request to add `None (manual sync only)` to Check
interval. Offer it in both task creation and the existing task's interval editor,
with Japanese and English labels and summaries. Keep the existing 15-minute
default and the positions of all positive intervals.

Persist manual-only as intervalMinutes = 0 in the existing task JSON. Exclude
it from due-task selection, shared job eligibility, and the final scheduled
enqueue check. Explicit background consent cannot override None. Manual runs
and all normal approval/recovery protections remain available.

As with positive interval changes, already accepted runs continue. Keep the
platform job while it owns an accepted scheduled run: canceling that job would
stop the run through SyncJobService.onStopJob. Reconcile the shared schedule
after retirement. Remove the job when no scheduled work remains, and recreate
it when a positive interval is restored. Roll back the interval if rescheduling
fails. Update the latest locked record to preserve progress and approvals.

## RED

Checkpoint 81f89d15 (`Test: Specify manual-only sync intervals`) contains six
new tests that compile and fail at runtime:

- English/Japanese detail editors and the creation spinner omit None.
- Both manager flows reject zero as an invalid interval.
- Direct schedule policy treats zero as immediately due, including explicit
  background consent, never-run tasks, and completed/error tasks.

Log: `build/task-verification/sync-manual-interval-red.log`. An earlier fixture
used SCANNING before asking the scheduler to start it; that fixture failure was
corrected to IDLE before recording the final six-failure RED evidence.

The command was `./gradlew.bat :app:testDebugUnitTest` with these `--tests`
selectors and the flags `-Pkotlin.compiler.execution.strategy=in-process
--offline --no-daemon --console=plain`:

```text
me.zhanghai.android.files.sync.SyncSchedulePolicyTest.manualOnly*
me.zhanghai.android.files.sync.SyncManagerNotificationControlsTest.manualOnly*
me.zhanghai.android.files.sync.SyncConflictUiTest.manualOnly*
me.zhanghai.android.files.sync.SyncConflictUiTest.creatingManualOnly*
```

## GREEN and regression classification

All nineteen selected guarantees pass across the relevant runs. Resource and
Kotlin compilation pass. Sixteen feature/related checks pass in
`build/task-verification/sync-manual-interval-green.log`. Two additional checks
for scheduler rollback and existing progress-scroll stability pass in
`build/task-verification/sync-manual-interval-guards.log`.

The first batch also included the existing SDK 28 keyboard/form test together
with SDK 35 tests. That method failed on Windows path representation:
`\left-folder` versus `file:///left-folder`. The unchanged baseline 7d1ad109
passes that method alone, as does the current code alone. TestFileSystemProvider
documents that its java8 provider registry can outlive Robolectric's sandbox;
the mixed-SDK result is consistent with a provider from another sandbox failing
the isLinuxPath check and falling back to the URI display. No path-rendering
production or test code was changed for this feature.

Isolated-current evidence:
`build/task-verification/sync-manual-interval-keyboard-isolated.log`.
Baseline evidence:
`build/task-verification/sync-manual-interval-keyboard-baseline.log`.
The SDK 35 feature checks and SDK 28 keyboard test are verified separately.

All checks use the Gradle unit-test task and common flags recorded above. The
related selectors add `SyncSchedulePolicyTest`, the manager's `taskInterval*`
and `taskToggleReconcilesSharedScheduleAndCancelsOnlyItsScheduledRun`, the UI's
`taskDetailInterval*`, the rollback guard, the existing progress-scroll guard,
and the keyboard/form method. No full suite was run. An independent read-only
review found no required issue with scheduling, run lifetime, persistence,
rollback, manual execution, or UI mappings.

| Guarantee | Test target | Type |
| --- | --- | --- |
| None never becomes due, including explicit background overrides | SyncSchedulePolicyTest | Unit |
| Setting survives reopen, rejects a stale scheduled enqueue, and manual sync completes | SyncManagerNotificationControlsTest.manualOnlyIntervalPersistsAndStillAllowsManualSync | Integration |
| Current automatic sync completes and its last shared job is removed | SyncManagerNotificationControlsTest.manualOnlyIntervalLetsTheCurrentScheduledSyncFinishThenRemovesTheJob | Integration |
| Scheduler failure preserves the previous manual-only setting | SyncManagerNotificationControlsTest.manualOnlyIntervalIsRestoredIfRestartingTheSchedulerFails | Integration |
| None is selectable while scanning and appears in detail/list summaries in both languages | SyncConflictUiTest.manualOnly* | UI |
| Creation keeps the 15-minute default and saves the selected zero interval | SyncConflictUiTest.creatingManualOnly* | UI/integration |
| Positive intervals, task isolation, cancellation, and progress scrolling remain intact | Existing interval, toggle, and scroll targets | Regression |

## Coverage scope and limits

Checks use Robolectric, the real repository/manager, JobScheduler shadows, and
local DAV fixtures. No physical-device test or live Nextcloud access is used.
No numeric coverage report is configured; coverage claims are limited to the
explicit guarantees above. No full suite is run.
