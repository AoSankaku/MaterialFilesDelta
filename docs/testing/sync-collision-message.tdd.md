# Explain Nextcloud filename collisions on the error screen

## Defect

The user's log reports AmbiguousSyncPathException on the left folder. Two
physical SD-card filenames look identical but differ in Unicode representation.
The user confirmed both files exist. Nextcloud treats these names as one name.
The existing collision guard correctly prevents an ambiguous sync, but the
runner returned a generic io_error detail. Task screens and notifications then
gave connection/folder-access advice instead of the actual reason.

## RED

Checkpoint `69d41e5c` (`Test: Reproduce missing filename collision error
explanations`) adds or strengthens focused tests. Seven selected tests compile
and fail at runtime: the runner and manager persist io_error, English/Japanese
task help is hidden, English/Japanese notifications give connection advice,
and log text lacks the visual-name explanation and concrete rename example.

Log: `build/task-verification/sync-collision-message-red.log`.
The final-scan collision assertion was also added before the fix; its full
method name is selected in the GREEN run rather than the initial RED command.

## Change

- Allowlist ambiguous_unicode_name as a dedicated task error detail and
  preserve it through direct/wrapped runner failures and manager persistence.
- Show a specific filename-collision status in the task list and task detail.
  Show the explanation in the task's normal help text, without opening logs.
- Give the attention notification a specific summary and an expanded body.
- Explain in Japanese and English why visually identical names, including
  separately stored voiced marks, collide on Nextcloud. Advise keeping both
  files/folders and renaming one, with an example suffix.
- Keep collision detection, transfers, approvals, and file contents unchanged.
  Preserve generic messages for ordinary I/O errors and precedence for recovery.
  Persist/display no raw exception messages, URLs, credentials, or new paths.

## GREEN

Sixteen targeted tests pass without failures, errors, or skips. They cover initial
and final-scan collision handling, real manager execution and persisted detail,
Japanese/English detail and list screens, Japanese/English notifications and
ordinary-error fallback, diagnostic privacy/formatting, protected recovery
notifications, and the existing scan-progress scroll regression.

Log: `build/task-verification/sync-collision-message-green.log`. Resource and
Kotlin compilation are part of the check. Execution uses JDK 21, offline Gradle,
in-process Kotlin, and --no-daemon. No full suite was run.

Independent read-only review found no required issue in reason propagation,
cancellation/recovery precedence, localization, or diagnostic privacy.

## Limits

Older FAILURE logs immediately use the new explanation when formatted. An old
task record already saved as io_error retains its generic card until another
run records the dedicated reason. No database migration or inference from old
logs is performed. Verification uses Robolectric and local DAV fixtures; the
user's SD card, Nextcloud instance, and physical device were not accessed.
