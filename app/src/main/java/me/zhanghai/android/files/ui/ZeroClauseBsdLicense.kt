/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.ui

import android.content.Context
import de.psdev.licensesdialog.licenses.License

class ZeroClauseBsdLicense : License() {
    override fun getName(): String = "BSD Zero Clause License"
    override fun readSummaryTextFromResources(context: Context): String = "BSD Zero Clause License."
    override fun readFullTextFromResources(context: Context): String =
        context.assets.open("licenses/XZ-for-Java.txt").bufferedReader().use { it.readText() }
    override fun getVersion(): String = ""
    override fun getUrl(): String = "https://tukaani.org/xz/java.html"
}
