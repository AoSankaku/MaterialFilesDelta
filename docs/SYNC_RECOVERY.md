# In-app sync recovery

When a task shows **Recovery needed**, open its details and select **Recover
files**. Sync now and Resume also open recovery while the task needs attention.
Keep both roots accessible, including the SD card and remote connection.

Recovery inspection and file-changing actions run through the same notification
service used for manual synchronization. The service acquires CPU and Wi-Fi
locks before starting recovery work and holds them through the final inventory
check and saved-state update. The screen can turn off during the operation; it
does not need to stay lit. Recovery remains a user-requested operation even when
scheduled background synchronization is disabled. The notification opens the
task's recovery screen.

Cancelling a queued request withdraws only that request. Cancelling a running
inspection stops its reads. Leaving the screen does not interrupt a started
file-changing action: it finishes safely and retains recovery records if needed.
If Android stops or times out the service, its recovery requests stop and
unfinished transactions retain their recovery records. Locks are released when
the service finishes. These protections do not override all device, network or
VPN power policies; a read can still fail and report its actual cause.

The screen lists recovery items as they are found. Listing reads folder metadata
without downloading file contents or computing hashes. It shows the current side,
folder and number of entries searched. A failed or cancelled search retains items
already found and displays the failing side, path and reason; it does not mark the
inventory complete or resume sync.

Select **Compare files** on an item to compare the current destination,
source, stage and backup. Each card puts the normal filename, content comparison
and available action results first. Version summaries show readable sizes and
whether their contents match the current destination. Full paths, temporary UUID
filenames, recorded phases and complete SHA-256 values remain under **Details**.
Missing versions and unreadable versions have separate states.
Comparison shows the current file and bytes checked, and can be cancelled while
it is reading. Hashes come from complete reads without the normal scan cache. Directory hashes
cover their contents and names. A comparison can therefore take time for large
files or remote folders.

Images, audio, video and text can be previewed within the app. Temporary filenames
do not retain their extension, so a legacy item can ask which preview type to use.
Text previews are bounded and read-only. Media inspection checks samples; a
successful sample does not certify that every part of a media file is intact.

For temporary files created by an older app version, the original filename may
not be recorded. Stage and backup hashes and previews are still available.
Choose a candidate or enter the original filename in the same folder before
selecting an action. The app does not guess an association from similar names
or file sizes. Choosing a preview type does not associate a filename.
An unmapped legacy stage/backup can be compared and previewed on its own side
even when the other side is unavailable. Mapping a target and applying changes
still validates both roots and rechecks all approved versions.

Available actions depend on the actual versions:

- **Restore stage / Restore backup / Restore captured copy** puts the selected version at the original
  path. File restoration stages a new copy and verifies it before replacing the
  original. The confirmation identifies the original being replaced and temporary
  files being removed.
- **Continue** follows the recorded operation and its expected contents. An
  unfinished copy may replace the current destination with the verified stage;
  an unfinished deletion may remove the destination. When publishing is already
  complete or only cleanup remains, it preserves the destination's current
  presence or absence and finishes temporary-file cleanup. A partial stage,
  changed source or conflicting destination prevents continuation.
- **Keep current file** preserves the destination that exists now, including a
  version edited after the interruption, and removes reviewed temporary versions.
  It does not publish a stage or restore an older backup. When the destination is
  absent, the label describes removing temporary versions or clearing just the
  record; it does not promise to restore a missing file. An unfinished verified
  deletion can be completed through Continue after checking that its source still
  justifies deletion.

For a published copy or a pending cleanup with a present destination, Continue
and Keep current file can leave the same resulting files. Continue requires the
stored operation proofs to match; Keep current file expresses a fresh choice to
retain the currently reviewed destination. Each button explains its result
before the confirmation. Confirmations summarize retained, replaced or removed
versions; their exact paths and hashes are available in **Details** without
applying the operation.

The app checks the comparison again immediately before applying an action. If
anything changes, refresh and review the new versions. If a version cannot be
read, the app reports the read failure rather than claiming its contents changed.
Recovery inspection retries transient DNS, connection, routing and timeout errors
up to twice, after two and ten seconds, using fresh reads each time. Cancellation,
HTTP failures, certificate failures and changed-file checks are not retried.
These retries apply only to inspection; they never replay a file-changing action.
An exhausted retry leaves the files and recovery records available for another
attempt. A working server or ordinary directory view does not by itself verify
the additional requests made during recovery.

After applying an action, the screen uses the final inventory already checked by
the protected worker. It does not start a second automatic inventory request
after releasing the service. If that final check fails, old comparisons are
invalidated and **Reload** is available for an explicit new attempt.

Cleanup captures a
temporary file under a private name, verifies the captured bytes and then deletes
it; changed or unverified data remains available for recovery. Neither cleanup
nor delete continuation recursively removes non-empty directories. A complete
directory version can be restored to a missing original path; replacing an
existing directory requires resolving its contents first.

Recovery saves its root bindings, original and temporary paths, expected versions
and transaction phases before changing files. These mandatory records remain
when optional logging is disabled and survive application restart. Phase labels
describe progress; the current files and hashes decide which actions are safe.
Keep the task until recovery is complete, so its associations remain available.

After all items are resolved, the task stays paused. Select **Sync now** explicitly
to scan both roots and review any new conflicts or deletions. Recovery invalidates
old scan caches and approvals and retains the last sync baseline; it does not
silently approve a new synchronization plan.
