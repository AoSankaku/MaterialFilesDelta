# Retry interrupted readback before publishing a staged copy

## Report and diagnosis

The supplied run e3c8a778 planned 44 copies with zero conflicts. It completed
ten overwrites, including the previously failing Unicode path, then stopped on
`12 Liekki.mp3` with `SyncRecoveryException -> ProtocolException`. The recovery
screen showed phase STAGED, identical source/stage SHA-256 and size, the old
destination still present, and no backup. The user's latest installed APK did
not yet include the subsequent choice-memory/cache fix.

This is a later execution failure after choices were applied. At STAGED the
runner still checks roots, source, destination, and staged content before
capturing the destination. An already-open HTTP GET body's read failure can
propagate ProtocolException directly through hashFile. The current log does not
identify which GET failed or the underlying server/network fault.

## RED

Checkpoint 9c71ad24 (`Test: Reproduce sync recovery after a truncated verification
read`) adds an optional truncated-GET hook to the local DAV fixture and focused
tests. A response advertises its complete Content-Length, sends only a prefix,
then closes the connection after STAGED, with backing files unchanged.

Five selected tests compile and four fail at runtime:

- One interrupted destination read gives the exact reported exception chain and
  PAUSED/recovery_required instead of completing after a fresh verification.
- A persistent interrupted read stops after one attempt instead of three.
- The retry policy does not recognize ProtocolException/EOF/connection resets.
- The policy retries a stale-plan wrapper with a nested network cause.

The changed-destination preservation control passes before the fix.
Log: `build/task-verification/sync-verified-stage-retry-red.log`.

## Change

Reuse the existing bounded read retry around the post-STAGED validation block.
Each attempt revalidates both roots, the source, destination, and staged copy,
including the final destination check. The upload, journal phase transitions,
destination capture, publication, and cleanup remain outside the retry boundary.
No execution plan or approval is renewed by a retry.

Recognize interrupted HTTP framing/body reads, EOF, and socket failures as
retryable read failures. Cancellation, non-timeout interruption, TLS, HTTP status
errors, stale plans, callback failures, and recovery failures veto retry even
when they wrap a transient network cause. Keep the existing two waits of two
and ten seconds, for at most three read attempts. On exhaustion, preserve the
verified stage and original destination for explicit recovery as before.

## GREEN

Twenty-two targeted tests pass without failures, errors, or skips. Kotlin
compilation passes as part of the check. Coverage includes a successful retry
with one upload and one capture/publication sequence, exhaustion after three
reads with both versions preserved, target mutation rejection, and restarting
source verification after the target's response was interrupted.

Policy tests cover bounded delays, eventual success, cancellation before another
read, thread interruption, and error-cause exclusions. Existing focused checks
cover recovery comparison retries before a single apply, journal callback
failure before writes, exact deletion approval, stale content despite matching
metadata, cancellation, checkpointed partial progress, and strict review caches.

Log: `build/task-verification/sync-verified-stage-retry-green.log`. Execution uses
JDK 21, offline Gradle, in-process Kotlin, and --no-daemon. No full suite was run.
An independent read-only review found no required issue with retry boundaries,
freshness, cancellation, error classification, or preservation after exhaustion.

## Limits

This recovers a transient verification read failure; a persistent server or
network fault still stops after bounded retries. It does not replay uploads or
file mutations, retry an entire sync, skip content checks, or resume a partial
HTTP body. Existing recovery items still require the user's reviewed recovery
action; updating the APK alone does not publish or discard those files.

Tests use Robolectric and a local DAV server. The user's SD card, Nextcloud
instance, and physical device were not accessed.
