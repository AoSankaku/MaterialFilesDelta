/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.app

import android.app.Application
import android.os.Process
import kotlin.system.exitProcess

/** Installs crash reporting that never attempts to recover the crashed process. */
internal object StartupRecovery {
    @Volatile
    var shouldRecover: Boolean = false
        private set

    fun initializeGate(application: Application) {
        shouldRecover = safelyOrNull { RecoveryStore(application).readFailure() != null } ?: false
    }

    fun installUncaughtExceptionHandler(application: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(createUncaughtExceptionHandler(application, previous))
    }

    internal fun createUncaughtExceptionHandler(
        application: Application,
        previous: Thread.UncaughtExceptionHandler?
    ): Thread.UncaughtExceptionHandler = Thread.UncaughtExceptionHandler { thread, throwable ->
            try {
                RecoveryStore(application).recordFailure("uncaught-exception", throwable)
            } catch (_: Throwable) {
                // Diagnostics must never prevent Android's original crash handling.
            } finally {
                if (previous != null) {
                    previous.uncaughtException(thread, throwable)
                } else {
                    Process.killProcess(Process.myPid())
                    exitProcess(10)
                }
            }
        }

    fun recordRequiredFailure(application: Application, component: String, throwable: Throwable) {
        safely { RecoveryStore(application).recordFailure(component, throwable) }
        shouldRecover = true
    }

    fun recordRepair(application: Application, component: String, throwable: Throwable? = null) {
        safely { RecoveryStore(application).recordRepair(component, throwable) }
    }

    fun failure(context: android.content.Context): String? =
        safelyOrNull { RecoveryStore(context).readFailure() }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            // The recovery path cannot make optional/required initialization less available.
        }
    }

    private inline fun <T> safelyOrNull(block: () -> T): T? = try {
        block()
    } catch (_: Throwable) {
        null
    }
}
