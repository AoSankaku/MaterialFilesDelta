/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 */
package me.zhanghai.android.files.ui

import android.content.Context
import de.psdev.licensesdialog.licenses.License

/** LicensesDialog does not bundle an AGPL license resolver, so register this bundled text. */
class GnuAfferoGeneralPublicLicense30 : License() {
    override fun getName(): String = NAME

    override fun readSummaryTextFromResources(context: Context): String =
        "GNU Affero General Public License, version 3.0."

    override fun readFullTextFromResources(context: Context): String =
        context.assets.open("licenses/AGPL-3.0.txt").bufferedReader(Charsets.UTF_8).use { it.readText() }

    override fun getVersion(): String = "3.0"

    override fun getUrl(): String = "https://www.gnu.org/licenses/agpl-3.0.html"

    companion object {
        const val NAME = "GNU Affero General Public License 3.0"
    }
}
