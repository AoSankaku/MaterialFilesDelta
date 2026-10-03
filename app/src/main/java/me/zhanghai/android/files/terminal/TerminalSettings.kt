/*
 * Copyright (c) 2026.
 * All Rights Reserved.
 */

package me.zhanghai.android.files.terminal

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.preference.PreferenceManager
import me.zhanghai.android.files.R

data class TerminalHandler(val componentName: ComponentName, val label: String)

object TerminalSettings {
    private const val ACTION = Intent.ACTION_SEND
    private const val TYPE = "*/*"

    private val key = R.string.pref_key_terminal_component

    val CONFIGURATION: LiveData<ComponentName?> = ConfigurationLiveData()

    fun isConfigured(context: Context): Boolean = configuredComponent(context) != null

    fun configuredComponent(context: Context): ComponentName? {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        val flattenedComponent = preferences.getString(context.getString(key), null)
            ?: return null
        val handlers = availableHandlers(context)
        return findSelectedHandler(flattenedComponent, handlers)?.componentName
    }

    fun availableHandlers(context: Context): List<TerminalHandler> {
        val packageManager = context.packageManager
        val intent = Intent(ACTION).setType(TYPE)
        return packageManager.queryIntentActivities(intent, 0)
            .mapNotNull { resolveInfo ->
                val activityInfo = resolveInfo.activityInfo ?: return@mapNotNull null
                val permissionGranted = activityInfo.permission?.let {
                    context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
                } ?: true
                activityInfo.takeIf { isSupportedHandler(it, permissionGranted) }
            }
            .distinctBy { ComponentName(it.packageName, it.name) }
            .map {
                TerminalHandler(
                    ComponentName(it.packageName, it.name),
                    it.loadLabel(packageManager)?.toString().orEmpty().ifEmpty { it.name }
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    internal fun isSupportedHandler(
        activityInfo: ActivityInfo, permissionGranted: Boolean = true
    ): Boolean =
        activityInfo.name.endsWith(".TermHere") && activityInfo.exported && activityInfo.enabled &&
            activityInfo.applicationInfo?.enabled == true && permissionGranted

    internal fun findSelectedHandler(
        flattenedComponent: String?, handlers: List<TerminalHandler>
    ): TerminalHandler? {
        val componentName = flattenedComponent?.let(ComponentName::unflattenFromString)
            ?: return null
        return handlers.firstOrNull { it.componentName == componentName }
    }

    private class ConfigurationLiveData : MutableLiveData<ComponentName?>(),
        SharedPreferences.OnSharedPreferenceChangeListener {
        private val context get() = me.zhanghai.android.files.app.application
        private val preferences by lazy { PreferenceManager.getDefaultSharedPreferences(context) }
        private val preferenceKey by lazy { context.getString(key) }

        override fun onActive() {
            super.onActive()
            preferences.registerOnSharedPreferenceChangeListener(this)
            refresh()
        }

        override fun onInactive() {
            preferences.unregisterOnSharedPreferenceChangeListener(this)
            super.onInactive()
        }

        override fun onSharedPreferenceChanged(
            sharedPreferences: SharedPreferences?, changedKey: String?
        ) {
            if (changedKey == preferenceKey) {
                refresh()
            }
        }

        private fun refresh() {
            postValue(configuredComponent(context))
        }
    }
}
