/*
 * Copyright (c) 2026 Material Files contributors.
 */

package me.zhanghai.android.files.file

import java.util.Locale
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.runner.RunWith
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MimeTypeConversionExtensionsTest {
    @Test
    fun identifiesCommonTextDocumentsFromMimeTypeOrFileName() {
        assertTrue(MimeType.TEXT_PLAIN.isEditableTextFileName("notes.txt"))
        assertTrue("text/markdown".asMimeType().isEditableTextFileName("NOTES.MD"))
        assertTrue("application/json".asMimeType().isEditableTextFileName("settings.json"))
        assertTrue("application/xml".asMimeType().isEditableTextFileName("document.xml"))
        assertTrue("application/yaml".asMimeType().isEditableTextFileName("settings.yaml"))
        assertTrue("application/octet-stream".asMimeType().isEditableTextFileName("notes.txt"))
        assertFalse("image/png".asMimeType().isEditableTextFileName("photo.txt"))
        assertFalse("application/vnd.android.package-archive".asMimeType()
            .isEditableTextFileName("package.apk"))
        assertFalse(MimeType.TEXT_PLAIN.isEditableTextFileName("package.apk"))
        assertFalse(MimeType.TEXT_PLAIN.isEditableTextFileName("archive.zip"))
        assertFalse(MimeType.TEXT_PLAIN.isEditableTextFileName("photo.png"))
        assertFalse("application/pdf".asMimeType().isEditableTextFileName("document.pdf"))
    }

    @Test
    fun recognizesUppercaseIniExtensionUnderTurkishLocale() {
        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertTrue("application/octet-stream".asMimeType().isEditableTextFileName("SETTINGS.INI"))
        } finally {
            Locale.setDefault(previousLocale)
        }
    }
}
