# Vault task removal and notification lock

Unlocked Cryptomator sessions have an ongoing notification with a lock action. Removing the
app from recent tasks requests a lock for every unlocked vault, independently of its configured
background timeout. Process recreation never restores unlocked sessions.

File jobs acquire a process-memory operation guard before being queued. Background timeouts,
task removal and notification lock actions wait until all queued/running jobs finish. Cancellation
keeps the guard until the worker returns from its I/O and cleanup, rather than releasing it when
the Future first reports cancellation. Failed startup and canceled queued jobs release their guards.
Returning to the app does not cancel an already pending lock request.

The notification service uses a private `specialUse` foreground service, retains no credentials on
disk and stops after the last vault is locked. Its notification contains no vault names or paths.
The lock action uses an explicit immutable PendingIntent and a non-exported receiver. Opening the
notification reuses the launcher file list without clearing its activity or passing a vault path.

Automated verification covers session deadlines, multiple operations/vaults, cancellation while
cleanup is still running, queued/rejected jobs, wake-lock failure before worker submission, service
task removal and notification actions, and an encrypted streaming copy that completes before a
pending lock unmounts its destination.

Verified on 2026-11-18: 44 focused unit/Robolectric tests passed with no failures or skips,
including the encrypted streaming-copy checks. No device test was run for this change.

On-device follow-up should exercise recent-task removal during a large move, confirm the waiting
notification, and verify that the vault requires unlocking after completion. Android force-stop
ends the process and its in-memory keys; it cannot keep an interrupted operation running. Devices
that suppress service callbacks on task removal require device-specific verification.

Android 13 and later require notification permission for the lock action to appear in the notification
drawer. The app uses its existing notification-permission flow. Disabling notifications does not
disable session locking.

Platform references: [Service task removal](https://developer.android.com/reference/android/app/Service#onTaskRemoved(android.content.Intent))
and [notification permission](https://developer.android.com/develop/ui/views/notifications/notification-permission).
