# Reference dates for folder sync intervals

## User journeys and semantics

The user requested global and per-task interval reference starts and explicitly
chose a date plus time. The global default remains the previous elapsed-time
behavior. Each task can inherit the global reference, explicitly retain elapsed
time since the previous sync, or set its own reference date and time.

With an anchor, scheduled slots are anchor + N * interval, measured as elapsed
minutes. A manual run consumes any older slot without shifting this grid.
Future anchors never start an automatic run early. Missed slots coalesce into
one check; the same slot cannot run twice. Device clock rollback cannot make a
previously consumed slot due again. Android may delay background execution;
this feature does not request exact alarms or bypass background consent.

Keep the existing status, manual-only, notification, background, recovery and
network protections. Recheck current schedule settings under the enqueue lock
so a stale due decision cannot start after the reference changes. Already
accepted runs finish. Configuration updates preserve live progress and roll
back if scheduling fails.

Global timestamps use SQLite's existing 64-bit INTEGER option storage. Task
JSON adds optional reference/override fields; no existing table or history is
replaced. Missing fields inherit the global default, preserving legacy behavior
until a reference is selected. An explicit relative override remains distinct
from inheritance after reopening the database.

The UI edits dates and times in the device's local timezone at minute precision.
The reference is an absolute instant thereafter; changing timezone changes its
display, while intervals continue to measure elapsed time. Both Japanese and
English controls are available in the defaults, creation and detail screens.
Date and time share one lifecycle-bound dialog; cancel or screen replacement
must not save anything. Unsaved creation drafts survive activity recreation.

## RED

Checkpoint 3e8e7fc5 (`Test: Specify anchored folder sync schedules`) records
valid compile-time RED: the new policy tests directly exercise missing
scheduleAnchor fields, resolver, isDue and global-policy argument. Production
compiles; the missing feature APIs are the compile failures. Evidence:
`build/task-verification/sync-anchor-red.log`.

Command: `./gradlew.bat :app:testDebugUnitTest --tests
me.zhanghai.android.files.sync.SyncScheduleAnchorTest
-Pkotlin.compiler.execution.strategy=in-process --offline --no-daemon
--console=plain` using the configured JDK 21 and Android SDK.

## Verification intent

| Guarantee | Target |
| --- | --- |
| Reference grid, 72 hours, manual runs, missed slots, clock rollback and overflow | SyncScheduleAnchorTest |
| 64-bit global option, clear/reset, explicit relative versus inheritance and legacy JSON | SyncRepositoryTest.scheduleAnchor* and legacyTaskConfiguration* |
| Accepted run lifetime, live state, failed scheduling rollback, validation and stale enqueue | SyncManagerNotificationControlsTest.scheduleAnchor* |
| Manual execution remains available before a future anchor | SyncManagerNotificationControlsTest.scheduleAnchorFuture* |
| Global/task dates, relative reset, inheritance and localized summaries | SyncConflictUiTest.scheduleAnchorGlobal* |
| Draft restoration, atomic creation and dialog lifecycle | SyncConflictUiTest.scheduleAnchorCreation* and scheduleAnchorPicker* |

Verification uses targeted JUnit/Robolectric SDK 35 tests and local DAV fixtures,
with related interval and schedule guards. No full suite or physical-device test
is required. No numeric coverage report is configured; evidence is limited to
these explicit guarantees.

## GREEN

All 42 selected tests pass with no failures, errors or skips. Resource and
Kotlin compilation pass. Evidence: `build/task-verification/sync-anchor-green.log`
and `build/task-verification/sync-anchor-green-results/TEST-*.xml`.

The same Gradle unit-test task and common RED flags are used with these
selectors, each prefixed with `me.zhanghai.android.files.sync.`:

```text
SyncScheduleAnchorTest
SyncSchedulePolicyTest
SyncRepositoryTest.scheduleAnchor*
SyncRepositoryTest.legacyTaskConfiguration*
SyncRepositoryTest.taskOverrides*
SyncManagerNotificationControlsTest.scheduleAnchor*
SyncManagerNotificationControlsTest.taskInterval*
SyncManagerNotificationControlsTest.manualOnly*
SyncConflictUiTest.scheduleAnchor*
SyncConflictUiTest.customInterval*
SyncConflictUiTest.extendedInterval*
SyncConflictUiTest.manualOnly*
SyncConflictUiTest.creatingManualOnly*
SyncConflictUiTest.taskDetailInterval*
SyncConflictUiTest.taskDetailProgressUpdatePreservesScrolledSelectablePaths
```

The five new UI methods include Japanese/English settings, creation restoration,
screen-replacement dismissal, and rejection of a nonexistent local time at a
daylight-saving transition. The seven policy methods cover bounds and schedule
arithmetic; four repository methods cover persistence and compatibility; nine
manager methods and sixteen total UI methods also retain related interval guards.

An independent read-only review found no required issues with schedule
arithmetic, enqueue races, persistence, run lifetime or UI lifecycle.
