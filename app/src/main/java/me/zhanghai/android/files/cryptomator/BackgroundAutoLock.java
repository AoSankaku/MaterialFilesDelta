package me.zhanghai.android.files.cryptomator;

import android.os.Handler;

import java.util.Objects;
import java.util.function.LongSupplier;

/** Runs the vault lock after the app has remained in the background for a bounded delay. */
final class BackgroundAutoLock {
    static final long MAX_DELAY_MILLIS = 300_000L;
    private static final long NO_DEADLINE = -1L;

    private final Handler handler;
    private final LongSupplier elapsedClock;
    private final Runnable onLock;
    private final Runnable timerCheck = this::checkTimer;
    private long deadline = NO_DEADLINE;

    BackgroundAutoLock(Handler handler, LongSupplier elapsedClock, Runnable onLock) {
        this.handler = Objects.requireNonNull(handler, "handler");
        this.elapsedClock = Objects.requireNonNull(elapsedClock, "elapsedClock");
        this.onLock = Objects.requireNonNull(onLock, "onLock");
    }

    void leaveApp(long timeoutMillis) {
        leaveAppAt(elapsedClock.getAsLong(), timeoutMillis);
    }

    void leaveAppAt(long backgroundAt, long timeoutMillis) {
        if (timeoutMillis < 0 || timeoutMillis > MAX_DELAY_MILLIS || backgroundAt < 0) {
            throw new IllegalArgumentException("Unsupported background deadline");
        }
        cancel();
        deadline = backgroundAt > Long.MAX_VALUE - timeoutMillis
                ? Long.MAX_VALUE : backgroundAt + timeoutMillis;
        long remaining = deadline - elapsedClock.getAsLong();
        if (remaining <= 0) {
            expireIfDue();
        } else {
            handler.postDelayed(timerCheck, remaining);
        }
    }

    /** A background settings change may shorten a deadline, but must never extend it. */
    void shortenDeadline(long timeoutMillis) {
        if (timeoutMillis < 0 || timeoutMillis > MAX_DELAY_MILLIS) {
            throw new IllegalArgumentException("Unsupported background timeout");
        }
        if (deadline == NO_DEADLINE) return;
        long now = elapsedClock.getAsLong();
        long candidate = timeoutMillis == 0 ? now
                : now > Long.MAX_VALUE - timeoutMillis ? Long.MAX_VALUE : now + timeoutMillis;
        if (candidate < deadline) {
            deadline = candidate;
            handler.removeCallbacks(timerCheck);
            handler.postDelayed(timerCheck, Math.max(0L, deadline - now));
            expireIfDue();
        }
    }

    /** Cancels the deadline on return, or locks first if the elapsed-time deadline has passed. */
    void returnToApp() {
        if (deadline == NO_DEADLINE) {
            return;
        }
        if (elapsedClock.getAsLong() >= deadline) {
            expireIfDue();
        } else {
            cancel();
        }
    }

    /** Checks elapsed time independently of Handler uptime, which may pause during device sleep. */
    boolean expireIfDue() {
        if (deadline == NO_DEADLINE || elapsedClock.getAsLong() < deadline) {
            return false;
        }
        deadline = NO_DEADLINE;
        handler.removeCallbacks(timerCheck);
        onLock.run();
        return true;
    }

    void cancel() {
        handler.removeCallbacks(timerCheck);
        deadline = NO_DEADLINE;
    }

    private void checkTimer() {
        if (expireIfDue()) {
            return;
        }
        if (deadline != NO_DEADLINE) {
            long remaining = deadline - elapsedClock.getAsLong();
            handler.postDelayed(timerCheck, Math.max(1L, remaining));
        }
    }
}
