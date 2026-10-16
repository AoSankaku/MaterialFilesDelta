# Grouped sync log viewer

## Intended behavior

Opening a task's log selects its most recent retained execution, with the result,
failure reason and target path visible immediately. Ordinary file/phase events
are collapsed until requested. Previous executions remain individually
selectable; copying the selected execution and copying all retained history are
separate actions. Clearing all history still requires confirmation.

Use insertion order from the repository rather than sorting by wall-clock time.
Group explicit run IDs even when entries are interleaved. Entries without a run
ID may be legacy executions or current standalone actions; split them at start
events and explicit-run boundaries and do not attribute them to a named run.
Retained partial history must never imply a successful or still-running sync.

Severity has an icon, a localized text label and themed color. An ordinary user
pause differs from recovery, conflict or failure. Detail expansion and selected
execution survive recreation; refresh preserves selection when retained. The
viewer uses recycled event rows, wrapping labels and accessible native controls.
Existing sanitized diagnostic formatting, retention and copy-size limits remain.
No synchronization engine, scheduling or database schema change is required.

## RED

Checkpoint d814b405 (`Test: Reproduce mixed and noisy sync log history`) adds two
runtime regression tests in English/Japanese. Both compiled and executed, then
failed because `old-problem.txt` from an earlier execution appeared alongside
the latest failure. The same tests require routine file operations to remain
collapsed in the initial view.

Evidence: `build/task-verification/sync-log-red.log` and
`build/task-verification/sync-log-red-results/TEST-*.xml`.

Command: `./gradlew.bat :app:testDebugUnitTest --tests
me.zhanghai.android.files.sync.SyncConflictUiTest.syncLogOpensTheLatest*`
with `-Pkotlin.compiler.execution.strategy=in-process --offline --no-daemon
--console=plain`.

## Verification intent

- `SyncLogHistoryTest`: independent run grouping, insertion-order clock changes,
  interleaved runs, omission entries, legacy/standalone boundaries, duplicate
  timestamps, partial/malformed history and severity mapping.
- `SyncConflictUiTest.syncLog*`: newest summary in JA/EN; explicit error label
  and color; routine detail disclosure; previous-run selection and recreation;
  selected/all-history clipboard scopes and length bounds; refresh selection;
  cancel/confirm clear and empty state; repeated navigation; JA 320dp/200% text;
  Material 2 warning/information rows in light and dark configurations.
- `SyncLogSupportTest`: existing localized formatting and secret sanitization.

Only focused checks are required; physical-device rendering is not established
by Robolectric layout assertions. No numeric coverage claim is made because the
project has no scoped coverage setup.

## GREEN

The focused Gradle invocation compiled successfully and passed **29 tests**, with
zero failures, errors or skips: 7 grouping/severity, 8 formatter/diagnostic,
10 log UI and 4 existing task-detail guards. The UI guards cover independent
scheduled/result status, the single primary action and advanced-control state.

Selectors (all prefixed `me.zhanghai.android.files.sync.`):

- `SyncLogHistoryTest`
- `SyncLogSupportTest`
- `SyncConflictUiTest.syncLog*`
- `SyncConflictUiTest.disabledSchedulingDoesNot*`
- `SyncConflictUiTest.taskDetailShowsOnePrimary*`
- `SyncConflictUiTest.advancedTaskSettings*`

Use the same Gradle flags as RED. Evidence:
`build/task-verification/sync-log-green.log` and
`build/task-verification/sync-log-green-results/TEST-*.xml`.

An initial compile attempt caught two invalid non-transitive Material
`colorPrimary` references; these use AppCompat's attribute now. Independent
review also identified restored-selection loss, loading/clear races, Material 2
attribute compatibility and misleading empty-state text. These were corrected
before the successful batch. The host theme is inherited and Material 3-only
colors have Material 2 fallbacks. A final resource adjustment applies the
existing menu icon tint pattern so Refresh is visible in light themes.

No database, retention, scheduling or sync engine changes are included.
