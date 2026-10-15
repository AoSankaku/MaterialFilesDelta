# Edit an existing task's sync interval

## Behavior

Task creation already stores an interval per task, but the detail screen has
no interval editor. Add a schedule button with the same seven choices used
when creating a task: 15, 30, 60, 120, 360, 720, and 1440 minutes.

Changing the interval is allowed while scanning or transferring. It changes
only the selected task's interval, leaving the current run, status, progress,
last-run time, comparison, approvals, and other tasks unchanged. Canceling the
choice dialog leaves the interval unchanged. The new interval persists and
is used for future scheduled checks.

## Design

Use SyncManager's existing lock and mutateLocked path to read and update the
latest record. This prevents a UI snapshot from overwriting newer progress.
Normal progress and terminal updates also read the latest record, preserving
the changed task setting.

SyncScheduler keeps one shared 15-minute JobScheduler job. SyncSchedulePolicy
evaluates each task's current interval against its last run. Changing an
interval neither changes the shared job's enable condition nor requires a
cancel, replacement, immediate run, or new job. Keep the existing job and all
active runs intact. No database schema change is needed.

The detail dialog uses its fragment view lifecycle, and the setting remains
editable independently of whether the task or background sync is enabled.
The new labels and explanation are provided in Japanese and English.

## RED

Checkpoint `bba96cf1` (`Test: Reproduce missing per-task sync interval editing`)
adds five tests that compile and fail at runtime before the change: two UI
tests cannot find the interval editor, two manager tests cannot find the
update API, and the boundary test receives missing-method failures instead of
the required validation errors. Log:
`build/task-verification/sync-task-interval-red.log` (5 tests, 5 failures).

The API is initially called through a reflection helper so the tests compile
against the implementation without an interval setter. The helper unwraps
invocation failures, preserving the API's actual validation errors.

## GREEN

Ten targeted tests pass, with zero failures, errors, or skips:

- Two UI tests check editing during both scanning and transfer, current-value
  selection, progress updates while the dialog is open, persisted summaries,
  task isolation, and cancellation with scheduled execution disabled.
- Three manager tests check the active scheduled Run's identity and uncanceled
  state, all existing record fields, the other task and shared job count,
  future due-time behavior, persistence after repository reopen, missing IDs,
  invalid intervals, and the allowed minimum/maximum.
- Four existing schedule-policy tests cover per-task intervals and eligibility.
- The existing scan-progress scroll regression still passes with the added
  interval controls.

Log: `build/task-verification/sync-task-interval-green.log`. The targeted task
also compiles Android resources and Kotlin source. Execution uses JDK 21,
offline Gradle, in-process Kotlin, and `--no-daemon`; no full suite was run.

Independent review found no actionable issue in the scoped change.

The active-run test uses the existing controlled Run fixture. Physical-device
testing and access to the user's SD card or Nextcloud server were not performed.
