# Foreground protection for sync recovery

## Report and reproduced gap

The user waited for a recovery-screen action, left the phone idle until its
screen turned off, and saw a DNS read failure after waking it. This report
concerns recovery actions rather than ordinary **Sync now**.

Manual synchronization already uses `SyncForegroundService`, which displays a
foreground notification and holds `WakeWifiLock`. Recovery inventory, comparison
and application went directly through the serialized sync executor. An executor
keeps work off the UI thread but does not provide that service's process and
screen-off execution protection. The recovery ViewModel did not cancel work
merely because its screen stopped collecting state.

The missing service request was reproduced. It is consistent with a sleep-time
interruption risk, but it does not prove the historical cause of the phone's DNS
failure. No server, DNS, VPN or battery settings were changed.

## RED checkpoint

- `7156b305`, `Test: Reproduce missing foreground protection during recovery`.
- `SyncManagerNotificationControlsTest.recoveryInventoryReadRequestsForegroundService`
  compiled and ran against the local WebDAV fixture. It failed at the assertion
  that recovery should request the foreground service: no service Intent existed.
- Log: `build/task-verification/recovery-foreground-red.log`.
- An earlier setup failure initialized local-filesystem settings off the main
  thread. It was corrected before the runtime assertion above and was not used
  as RED evidence.

## Core implementation and GREEN verification

Recovery uses its own opaque, single-use service request while retaining the
manager's task reservation. Work starts only after service acceptance and
foreground/lock setup. Its lease covers the final inventory and saved-state
update, not just the file-changing action. The UI reuses that checked inventory
instead of starting another automatic read after service release.

Queued cancellation withdraws only its own request. Started inspection can be
interrupted; a started mutation continues safely after UI cancellation. Service
stopping is distinct: it sets a persistent stop flag so an interrupt consumed by
a library cannot permit further mutation. Mandatory recovery records remain for
unfinished work. Request completion and stopping are scoped to their owners and
service instance, preserving other manual and recovery requests.

`compileDebugKotlin` passed, followed by 12 passing targeted tests with no
failures or errors:

- `SyncForegroundRequestsTest`: 2 ticket ownership/coexistence cases.
- `SyncManagerNotificationControlsTest`: 6 recovery cases, including no WebDAV
  I/O before service acceptance, notification and lock setup before execution,
  locks/ticket/reservation remaining active at the final inventory callback, two
  existing legacy recovery operations, queued reservations, retired cancellation,
  and interrupting a started inspection.
- `SyncNotificationsTest`: 1 recovery notification case with the correct task
  destination and no ordinary manual-sync controls.
- `SyncRecoveryMutationCallbacksTest`: 1 case where the thread interrupt is
  explicitly consumed before the real mutation callback checks cancellation;
  the persistent service-stop signal still rejects that checkpoint.
- `SyncStartupRecoveryTest`: 2 service startup/gate cases.

Log: `build/task-verification/recovery-foreground-tests.log`.

Independent review found the original mutation callback checked only the thread
interrupt. It now uses the same persistent stop check as the worker and transfer
context. Review also found notification navigation and redraw issues requiring
follow-up tests: returning to an existing recovery screen, waiting when another
screen owns the task, and switching back to a remaining manual-sync notification.
Those are addressed after this core GREEN checkpoint, before APK delivery.

## Notification and waiting follow-up

- Core GREEN checkpoint: `031a71f6`.
- Follow-up RED checkpoint: `3cc06842`,
  `Test: Reproduce recovery notification and busy-state regressions`.
- Five compiled runtime assertions failed as expected: missing notification reuse
  flags, unchanged Activity Intent, unchanged fragment for a different task,
  active-owner waiting classified as a read failure, and a retired recovery
  notification remaining while a manual ticket was still active.
  Log: `build/task-verification/recovery-reuse-red-4.log`.
- The follow-up run passed 6 tests: both Activity routing cases, notification
  reuse flags, busy-state classification, immediate manual-notification redraw,
  and an Activity lifecycle case. That lifecycle case proves retiring the owner
  while the screen is STOPPED starts no new service; re-entry starts exactly one.
  Log: `build/task-verification/recovery-reuse-green-3.log`.
- An additional targeted regression run passed 10 cases. Its one outdated
  assertion expected two exception objects because the old UI automatically
  reloaded after a failed apply. The corrected test now checks preservation of
  the original exception with no redundant reload, and passed when rerun alone.
  Logs: `build/task-verification/recovery-core-regressions.log` and
  `build/task-verification/recovery-apply-failure-green.log`.

The notification brings an existing recovery Activity forward. A same-task
Intent preserves its fragment and ViewModel; a different task replaces the
fragment. Busy-state snapshots include both normal sync and recovery reservations
and are updated after release. Only a STARTED recovery view observes those
snapshots to initiate its pending read. Duplicate collectors are constrained by
the ViewModel's existing in-progress guard.

Independent review confirmed these routing and redraw fixes. It also identified
a shared lock-helper startup rollback defect, which is verified and repaired
separately before final delivery.

## Lock startup rollback

- Notification/waiting GREEN checkpoint: `39d474cd`.
- Rollback RED checkpoint: `26ecef94`,
  `Test: Reproduce leaked wake lock after Wi-Fi lock failure`.
- `WakeWifiLockTest.failedWifiAcquireReleasesTheAlreadyAcquiredCpuLock` compiled
  and failed because a real Robolectric CPU WakeLock remained held after an
  injected Wi-Fi acquisition failure.
  Log: `build/task-verification/wake-wifi-rollback-red.log`.
- The shared helper now rolls back the acquired CPU lock before propagating that
  failure. The service stores its lock object before requesting acquisition.
- The focused GREEN test passed and checks the original failure's identity,
  `isAcquired=false`, CPU rollback, successful retry, and idempotent repeated
  acquisition/release. Log: `build/task-verification/wake-wifi-rollback-green.log`.
- A secondary rollback-failure injection could not mock Android's final
  `PowerManager.WakeLock` in this setup. That probe was removed; preservation of
  a rollback failure as a suppressed exception was checked in source. No runtime
  coverage for that secondary failure path is claimed.

Independent review's concrete findings have been addressed. `git diff --check`
passed after the final changes. Verification remains limited to the affected
compile, service, UI and lock cases; no full regression suite was run.

## Android contract and limits

The implementation follows Android's recommendation to hold a needed wake lock
in a visible foreground service, using the existing `dataSync` service appropriate
for backup, restoration and file transfer. It retains timeout handling and does
not keep the display lit or request a battery-optimization exemption.

- [Wake lock best practices](https://developer.android.com/develop/background-work/background-tasks/awake/wakelock/best-practices)
- [Foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types)
- [Foreground service timeouts](https://developer.android.com/develop/background-work/services/fgs/timeout)
- [Doze and App Standby](https://developer.android.com/training/monitoring-device-state/doze-standby)

These protections do not guarantee network availability or override all device
and VPN power policies. The original phone's sleep/network sequence has not been
reproduced. Lifecycle and lock checks use Robolectric, not the phone's real power
policy. Targeted tests establish the service and ownership behavior;
no line or branch coverage percentage is claimed.
