# Folder sync

Open **Folder sync** from the navigation drawer and add a task. Select two folders using the
normal folder browser. Local folders, saved WebDAV/Nextcloud and SFTP connections
can be combined, including two local folders. Other remote providers, archives,
detected Cryptomator vaults, symlinks and overlapping folders are excluded.

## Direction and background use

- **One-way** copies left to right; swap the folder selections to reverse it.
  Existing destination-only files are preserved. Once a path is synchronized,
  later source deletions propagate; independently editing a tracked destination
  produces a conflict.
- **Two-way** merges additions and changes from either side. Different contents
  at the same path on the initial run, conflicting edits, and deletion versus
  modification pause the task for manual resolution. No clock-based winner is
  selected. Renames are represented as a copy and deletion.

The overview shows a compact task list and counts for successful, failed,
attention-required and active tasks. Tap a task to view its folders, status,
progress, last run and settings. **Add sync task** opens a separate form.
Task details contain manual sync, pause/resume, conflict and deletion review,
logging and removal actions. Notification and battery/background settings are
available as full-width buttons in the overview's global settings section.

**Sync now** starts a user-initiated run with a visible notification. Background
sync is optional and initially disabled. Permit both sync notification channels
to schedule it. Each task's background sync and mobile-data policy can follow
the global default, explicitly enable the option, or explicitly disable it.
Selecting **Use global setting** clears that task's override. Changing a default
only affects tasks that inherit it; an explicit background-on task can run while
the global default is off. Disabling effective background use cancels scheduled
work for the affected task, while manual sync remains available.

The mobile-data restriction applies to remote two-way synchronization, including
manual runs. One-way and entirely local tasks are exempt. Individual tasks can
also be paused or disabled; changing an override does not resolve a conflict,
approve deletion, or resume a paused task.

The scheduler checks due tasks every 15 minutes; tasks can use longer intervals.
Android may delay or interrupt work because of battery restrictions, Doze,
connectivity and job quotas. The battery settings button opens system settings.
This is periodic checking, not a permanent real-time watcher. Scheduled jobs
survive reboot; Android force-stop prevents work until the app is reopened.
See [Android periodic scheduling](https://developer.android.com/reference/android/app/job/JobInfo.Builder#setPeriodic(long))
and [foreground service time limits](https://developer.android.com/develop/background-work/services/fgs/timeout).

## Progress, logs and safety

Both manual and scheduled runs show the same progress in the task-list cards,
task details, and notifications. During transfers, all three show
transferred/total bytes, a transfer percentage and a
byte-based progress bar, including progress within a single large file. Expand
the notification to see completed/total operations. Runs with only empty files,
directory creation or deletion use operation counts and an operation-based bar.
Scanning first collects both directory inventories to determine the total size
and item count, with an indeterminate "counting items" stage. Content checking
then shows the percentage across both folders, checked/total bytes and items,
and the folder currently being checked. The percentage uses file sizes and does
not reset when checking switches from left to right. Validated digest-cache hits
count as checked content without rereading the file. Empty files and folders use
item counts, and 100% is shown only after every item has been checked. The final
folder check after transfer has its own clearly labeled progress. The task list,
details and notifications use the same scan progress; reopening the app retains
the current run's totals. The progress notification disappears when the run ends.

The task list, details, and notifications also show approximate time remaining
for the current scan, transfer, or final verification. Estimates use recent
progress and a monotonic clock, and start after a short observation period.
While total work is being discovered or a usable processing rate has not yet
been measured, the UI shows that it is calculating instead. Changing from the
left folder to the right does not restart
a scan estimate. Transfer estimates cover the transfer phase; a final folder
check follows it. Connection speed, cache hits, and the mix of large files and
small metadata operations can change the estimate. Estimates update with work
progress, rather than counting down while a connection is stalled. Reopening a
screen retains the active estimate; restarting or resuming a run measures again.

For WebDAV/Nextcloud, scanning uses fresh folder listings to collect file
metadata together. Each folder is checked again before and after its captured
contents are processed; unexpected changes or incomplete listings stop the scan.
Unchanged files can reuse validated digests, while changed files still undergo
content verification. The initial scan and final verification use the same path.

Strong WebDAV ETags bind cached SHA-256 digests to a server file version, size,
and file identity. An unchanged version can reuse its digest even when the
server omits modification times. Changed, disappearing, weak, malformed, or
duplicate ETags cannot reuse a digest saved with a strong ETag. Servers without
strong ETags retain the existing modification-time cache behavior; unknown
modification times require content hashing.

For saved Nextcloud connections, synchronization asks the server to compute
SHA-256 while uploading a staging file. A matching computed hash and a fresh,
matching strong ETag can replace the staging file's content readback. Missing
or unusable response headers fall back to content verification. A valid but
incorrect hash stops the operation before publishing and preserves recovery
data. Source, backup, published destination, and changed-file final checks still
hash contents. Ordinary browser uploads keep their existing behavior. Canonical
Nextcloud DAV paths saved as WebDAV connections also support this optimization.
See [the verification and readback measurements](NEXTCLOUD_VERIFICATION.md).

The global network bandwidth limit defaults to 80 Mbps (about 10 MB/s); set it
to 0 in the overview's bandwidth setting for unlimited throughput. The limit
includes remote content verification as well as copying. First runs and runs
with large changed files can read substantial content from both storage sides.
A slow SD card, Android's document-provider queries, missing modification times,
or network/server latency can each limit performance. A dashboard's folder view
does not perform this full content comparison. See [the focused WebDAV scan
benchmark](SYNC_PERFORMANCE.md) for the reproducible metadata-only measurement.

Tasks show state, completed/total operations, transferred bytes, last run time,
and whether logging is enabled. Content hashing detects changes without relying on server clocks;
reading remote file contents can consume substantial bandwidth.

Optional logs keep the latest 500 events per task. Turning logging off stops new
entries and retains existing history; logs can be viewed or cleared. Configuration
and history stay in device-local app storage and are excluded from Android
backup. Removing a task removes its configuration/history, without removing
either folder's files.

### Resolving changed files

**Resolve changed files** opens a comparison screen with the two folder locations,
file/folder type, size, and changes relative to the last synchronized version.
Files with different contents are identified even when their sizes are equal.
Open either version to inspect it. A conflicting folder can be expanded to show
its differing descendants.

Each file shows its selectable SHA-256 from the comparison. Images, audio, and
videos open in the app; comparison image previews cannot delete the source.
The audio player supports play/pause, seeking, and playback speed, with controls
that stay visible. Playback stops when the app goes into the background.

**Inspect media** checks one side at a time. It reads the complete file to verify
that its current SHA-256 matches the comparison, then attempts a bounded image
decode or a short VLC audio/video decode. The result distinguishes successful
sample decoding, decoder-reported corruption, decode failure, unreadable files,
unsupported formats or sizes, and timeout. A successful sample does not verify
every frame or audio block; a decode failure can also mean an unsupported format.
If the file changes, refresh the comparison before selecting a version. Checks
can be cancelled and are cancelled when leaving the screen for the background.

Choose left or right for each conflict, or use the folder buttons to choose all
conflicts beneath that folder. **All conflicts: left/right** fills every choice;
individual choices can still be changed afterward. Selecting a conflicting
folder makes its whole subtree match the chosen side, including deletions.
Other files continue to follow the task's ordinary synchronization rules.

**Make the entire right folder match left** and its reverse reconcile the entire
pair, including nonconflicting files. Destination-only files are deleted in this
mode, unlike ordinary one-way synchronization. File/folder type differences are
resolved by removing the reviewed target entries before creating the chosen type.

**Review changes** lists every copy, overwrite, folder creation and deletion.
Nothing is applied until **Apply and sync**. Choices are valid for this run only;
they do not configure an automatic winner for future conflicts. Sync reads both
folders again without reusing comparison digests and rejects the approval if
the compared contents changed. Conflicts created by an older app version may
need **Refresh comparison** once to capture both versions.

The complete plan is checked before modifying files. Deletion review is required
for at least 10 entries, at least 3 files comprising 25% of managed files, or a
previously synchronized side becoming empty when the plan includes deletions.
Every affected side and relative path is displayed. Approval grants that exact
plan once; any changed plan invalidates it. Conflicts and deletion reviews stay
paused during scheduled runs.

Unavailable roots, inaccessible listings and network errors stop synchronization
instead of being treated as deletions. Copies stage and verify data before
replacing an existing destination and retain a backup until verification succeeds.
Local commits use an atomic no-replace rename; unsupported kernels/filesystems
fail safely. Deletes affect verified individual files and empty directories,
never recursively remove directories. Successful operations checkpoint their
history so subsequent runs can resume. A process interruption pauses its active
task for manual resumption.

## Recovery and limits

Inspect conflicting files and choose the versions to keep in the comparison
screen, or make their contents agree manually and retry. Check
connections and permissions before retrying errors. `.materialfiles-sync-*` names
are reserved for sibling stages and backups. A leftover stage/backup pauses
future work. Open **Recover files** in the task to compare the original, stage,
backup and source, then restore a version, continue the interrupted operation,
or keep the original and clean up temporary files. Recovery records are saved
independently of optional logs. Older temporary files without records can also
be inspected; choose their original filename explicitly before making changes.
See [in-app recovery](SYNC_RECOVERY.md) for the procedure and safety limits.
Synchronization does not provide historical versions or an app recycle bin.

SAF pairs within the same granted tree can be used. Different SAF grants, or a
SAF folder paired with a direct local path, are conservatively rejected because
physical overlap cannot reliably be excluded. Use direct local paths, folders
within one SAF grant, or a SAF folder with a saved remote connection instead.
Roots must already exist and remain accessible.

Vault detection checks accessible ancestor markers and the granted/saved storage
boundary. A grant or server account rooted directly inside a ciphertext subtree
may hide its parent vault markers. Do not select raw vault subtrees as sync roots;
such inaccessible parent metadata cannot be certified by the file provider.

## Device verification with disposable folders

1. Pair two local folders, add files/directories on both sides, and compare after
   two-way sync. Test one-way copying and retained destination-only extras.
2. Edit a file differently on both sides, or delete a parent while adding a child
   on the other side. Confirm that neither version is overwritten.
3. Trigger deletion review, inspect every path, then change the folder contents
   before approving. Confirm that stale approval does not run a different plan.
4. Repeat with SFTP and Nextcloud/WebDAV, including a Nextcloud subdirectory.
   Disconnect/revoke access during a run and inspect originals and recovery data.
5. Enable background use, close the app and wait for Android scheduling. Test
   pause during a transfer, rotation, notification revocation, reboot and battery
   restrictions.

Automated tests cover planning, WebDAV-provider execution, persistent history,
cancellation, upload failure cleanup and task scheduling policies. Real Android
provider execution has also been checked in an isolated Android 16 (API 36) x86_64
emulator with disposable local folders and loopback SFTP/WebDAV servers in a
WSL2 virtual machine. See [the device verification report](SYNC_DEVICE_VERIFICATION.md)
and [the reproducible test tools](../tools/sync-device-test/README.md).

Linux ancestor vault-marker checks use direct no-follow metadata calls so normal
shared-storage sync does not request root access for ancestors above the storage
volume. Permission and I/O errors still stop validation. WebDAV uploads close
their responses and release blocked writers on request failure or early rejection.

SAF, real Nextcloud authentication/deployments, other Android versions and
physical-device power/reboot behavior still need their own environments and test
accounts. Forced JobScheduler runs verify background execution, not natural
scheduling latency or long-term battery restrictions.
