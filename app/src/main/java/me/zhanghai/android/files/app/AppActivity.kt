/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.app

import android.os.Build
import android.os.Bundle
import android.view.Window
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import me.zhanghai.android.files.R

/** Marks the narrowly scoped AppActivity instances redirected to startup recovery. */
internal interface RecoveryRedirectedActivity {
    val isRecoveryRedirected: Boolean
}

abstract class AppActivity : AppCompatActivity(), RecoveryRedirectedActivity {
    private var isDelegateCreated = false

    final override var isRecoveryRedirected: Boolean = false
        private set

    override fun getDelegate(): AppCompatDelegate {
        val delegate = super.getDelegate()

        if (!isDelegateCreated) {
            isDelegateCreated = true
            if (!StartupRecovery.shouldRecover) {
                NightModeHelper.apply(this)
            }
        }
        return delegate
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (StartupRecovery.shouldRecover) {
            isRecoveryRedirected = true
            setTheme(R.style.Theme_MaterialFiles)
            super.onCreate(null)
            startActivity(android.content.Intent(this, RecoveryActivity::class.java))
            finish()
            return
        }
        CustomThemeHelper.apply(this)

        super.onCreate(savedInstanceState)
        supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : FragmentManager.FragmentLifecycleCallbacks() {
                // DialogFragment shows its window in onStart. This earlier callback also covers
                // dialogs built with onCreateDialog, which have no Fragment view lifecycle.
                @Suppress("OVERRIDE_DEPRECATION")
                override fun onFragmentActivityCreated(
                    fm: FragmentManager, fragment: Fragment, savedInstanceState: Bundle?
                ) {
                    val dialogWindow = (fragment as? DialogFragment)?.dialog?.window ?: return
                    if (window.isSecure || dialogWindow.isSecure ||
                        CryptomatorSessions.hasUnlockedSessions(application)) {
                        protectSensitiveWindows()
                    }
                }
            }, true
        )
        protectUnlockedVault()
    }

    override fun onSupportNavigateUp(): Boolean {
        if (!super.onSupportNavigateUp()) {
            finish()
        }
        return true
    }

    override fun onStart() {
        super.onStart()
        if (!isRecoveryRedirected) {
            protectUnlockedVault()
        }
    }

    private fun protectUnlockedVault() {
        if (CryptomatorSessions.hasUnlockedSessions(application)) {
            protectSensitiveWindows()
        }
    }

    private fun protectSensitiveWindows() {
        window.protectSensitiveContent()
        protectDialogWindows(supportFragmentManager)
    }

    private fun protectDialogWindows(manager: FragmentManager) {
        for (fragment in manager.fragments) {
            (fragment as? DialogFragment)?.dialog?.window?.protectSensitiveContent()
            protectDialogWindows(fragment.childFragmentManager)
        }
    }

    private val Window.isSecure: Boolean
        get() = attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    private fun Window.protectSensitiveContent() {
        addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 31) setHideOverlayWindows(true)
    }
}
