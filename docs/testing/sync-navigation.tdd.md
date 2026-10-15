# Reuse Folder Sync screens

## Reproduction and RED

The user reports that pressing Back repeatedly returns through the same sync
and conflict screens. All four sync activities used the standard launch mode.
Drawer, list, detail, and ordinary notification routes created plain intents;
only the recovery notification requested reuse of an existing activity.

Checkpoint: `7eab04e3`, `Test: Reproduce duplicate folder sync navigation`.
Seven new Robolectric tests compiled and failed at runtime with the original
implementation. Failures covered missing routing flags and manifest launch
modes, legacy notification PendingIntent reuse, absent intent updates, and
failure to switch the displayed task or reject a missing conflict task ID.

Log: `build/task-verification/sync-navigation-red.log` (7 tests, 7 failures).

Independent review then found that replacing a task fragment leaves its
activity-owned dialogs open over the next task. Checkpoint `2863403a`,
`Test: Reproduce stale dialogs when switching sync tasks`, adds four cases:
same-task confirmations remain open (2 pass), while task replacement must
dismiss old detail/recovery dialogs (2 fail). Log:
`build/task-verification/sync-navigation-dialog-red.log`.

## Change

- Set the four sync activities to `singleTop` and use
  `REORDER_TO_FRONT | SINGLE_TOP` in their intent factories. Update drawer,
  create-task, and notification entrances to use those factories.
- Reuse existing task and conflict fragments for the same task ID, retaining
  form inputs and conflict choices. Update the activity's intent. Replace the
  fragment for a different task ID; a missing task ID means task creation in
  the task activity and finishes the conflict activity.
- Retain recovery activity handling and task-specific recovery notification
  identities. Give ordinary notification launches a stable action so an older
  action-less PendingIntent cannot retain the old launch flags.
- Keep existing startup recovery guards. Do not change sync operations,
  comparison approval, or file contents.
- Bind detail, conflict, and recovery dialogs to their fragment view lifecycle.
  Replacing the fragment dismisses its dialogs, so an old task's confirmation
  cannot remain over a different task. Same-task reentry retains dialogs.

## GREEN

Targeted checks pass (16 tests, zero failures/errors/skips):

| Tests | Evidence |
| --- | --- |
| New navigation tests (7) | Factory flags, four manifest modes, legacy PendingIntent migration; same/different/create task routes; preserved draft and conflict choice; missing conflict ID |
| New dialog lifecycle tests (4) | Same-task detail/recovery dialogs stay open; different-task dialogs close; neither task is deleted by switching |
| Existing recovery activity tests (2) | Same-task Fragment/ViewModel retained; different-task content replaced |
| Existing recovery notification test (1) | Task-specific recovery route and no manual sync controls |
| Existing conflict UI tests (2) | Choice required before preview; approval reaches manager execution, copies selected files, and next run is a no-op |

Log: `build/task-verification/sync-navigation-green.log`. Compilation is part of
the focused unit-test task. Execution uses JDK 21, offline Gradle, in-process
Kotlin, and `--no-daemon`. No full suite was run.

Independent review confirmed the dialog lifetime finding was resolved and found
no other concrete issues in the final change.

## Limits

Robolectric checks manifest metadata, actual route intents and PendingIntents,
and direct delivery to `onNewIntent`. It does not simulate Android's real
ActivityManager task stack or verify Back on the user's device. An already
accumulated stack is discarded by closing and reopening the app after updating.
The user's SD card and Nextcloud service were not accessed. The separate live
repeated-conflict investigation still awaits the latest sync log.
