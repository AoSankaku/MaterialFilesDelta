/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.terminal

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import me.zhanghai.android.files.R
import me.zhanghai.android.files.util.startActivitySafe

object Terminal {
    fun open(path: String, context: Context) {
        val componentName = TerminalSettings.configuredComponent(context)
        if (componentName == null) {
            Toast.makeText(context, R.string.terminal_not_configured, Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent()
            .setComponent(componentName)
            .setAction(Intent.ACTION_SEND)
            .setType("*/*")
            .putExtra(Intent.EXTRA_STREAM, Uri.parse(path))
        try {
            context.startActivitySafe(intent)
        } catch (e: SecurityException) {
            Toast.makeText(context, R.string.terminal_not_configured, Toast.LENGTH_SHORT).show()
        }
    }
}
