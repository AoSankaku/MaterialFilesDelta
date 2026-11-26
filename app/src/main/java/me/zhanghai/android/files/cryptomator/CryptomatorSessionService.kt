/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.content.ContextCompat
import androidx.core.app.ServiceCompat
import androidx.core.app.NotificationManagerCompat
import me.zhanghai.android.files.app.NotificationIds

/** Keeps unlocked vaults visible in system notifications and provides a manual lock action. */
class CryptomatorSessionService : Service() {
    private var foreground = false
    private var notificationChannelReady = false
    private var stopping = false

    override fun onCreate() {
        super.onCreate()
        synchronized(CryptomatorSessionService::class.java) {
            instance = this
        }
        try {
            CryptomatorSessionNotification.createChannel(this)
            notificationChannelReady = true
        } catch (_: IllegalStateException) {
            handleForegroundFailure(CryptomatorSessions.forApplication(application), null)
        } catch (_: SecurityException) {
            handleForegroundFailure(CryptomatorSessions.forApplication(application), null)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(CryptomatorSessionService::class.java) {
            instance = this
        }
        stopping = false
        if (!notificationChannelReady) {
            stopSelfResult(startId)
            stopping = true
            return START_NOT_STICKY
        }
        refresh(startId)
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        CryptomatorSessions.forApplication(application).onTaskRemoved()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val wasExpectedStop = stopping
        stopping = true
        removeForegroundNotification()
        val sessions = CryptomatorSessions.forApplication(application)
        val shouldRequestLock = !wasExpectedStop && sessions.getUnlockedSessionCount() > 0
        synchronized(CryptomatorSessionService::class.java) {
            if (instance === this) instance = null
        }
        if (shouldRequestLock) requestSafeLock(sessions)
        super.onDestroy()
    }

    private fun refresh(startId: Int? = null) {
        val sessions = CryptomatorSessions.forApplication(application)
        val count = sessions.getUnlockedSessionCount()
        val active = count > 0
        try {
            val notification = CryptomatorSessionNotification.create(this, sessions.isLockPending(), count)
            // A service launched with startForegroundService must enter foreground promptly, even
            // if the last session was locked while Android was delivering its start request.
            if (!foreground) {
                startForeground(NotificationIds.CRYPTOMATOR_SESSIONS, notification)
                foreground = true
            } else if (active) {
                startForeground(NotificationIds.CRYPTOMATOR_SESSIONS, notification)
            }
        } catch (_: IllegalStateException) {
            handleForegroundFailure(sessions, startId)
            return
        } catch (_: SecurityException) {
            handleForegroundFailure(sessions, startId)
            return
        }
        if (!active) {
            stopping = true
            removeForegroundNotification()
            if (startId != null) stopSelfResult(startId) else stopSelf()
        }
    }

    private fun handleForegroundFailure(sessions: CryptomatorSessions, startId: Int?) {
        stopping = true
        removeForegroundNotification()
        if (sessions.getUnlockedSessionCount() > 0) {
            requestSafeLock(sessions)
        }
        if (startId != null) stopSelfResult(startId) else stopSelf()
    }

    private fun removeForegroundNotification() {
        if (!foreground) return
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: IllegalStateException) {
        } catch (_: SecurityException) {
        } finally {
            foreground = false
        }
    }

    companion object {
        @Volatile private var instance: CryptomatorSessionService? = null
        // Locking reports its new state synchronously. Suppress a nested retry if startup itself
        // failed while a file operation is active and locking is deferred.
        private var handlingStartFailure = false

        @JvmStatic
        fun update(application: Application) {
            val sessions = CryptomatorSessions.forApplication(application)
            val service = synchronized(CryptomatorSessionService::class.java) {
                if (handlingStartFailure) return
                if (sessions.getUnlockedSessionCount() > 0 && instance?.stopping == true) {
                    instance = null
                }
                instance
            }
            if (sessions.getUnlockedSessionCount() == 0) {
                if (service != null) service.refresh() else
                    application.stopService(Intent(application, CryptomatorSessionService::class.java))
                NotificationManagerCompat.from(application).cancel(NotificationIds.CRYPTOMATOR_SESSIONS)
                return
            }
            if (service != null && !service.stopping) {
                service.refresh()
                return
            }
            // A failed notification service start already requested a deferred lock. The running
            // file operation owns the process until completion, when that lock will be completed.
            if (sessions.isLockPending()) return
            try {
                ContextCompat.startForegroundService(
                    application, Intent(application, CryptomatorSessionService::class.java)
                )
            } catch (_: IllegalStateException) {
                handleStartFailure(sessions)
            } catch (_: SecurityException) {
                handleStartFailure(sessions)
            }
        }

        private fun handleStartFailure(sessions: CryptomatorSessions) {
            requestSafeLock(sessions)
        }

        private fun requestSafeLock(sessions: CryptomatorSessions) {
            synchronized(CryptomatorSessionService::class.java) {
                if (handlingStartFailure) return
                handlingStartFailure = true
            }
            try {
                sessions.lockActiveForSafety()
            } finally {
                synchronized(CryptomatorSessionService::class.java) {
                    handlingStartFailure = false
                }
            }
        }
    }
}
