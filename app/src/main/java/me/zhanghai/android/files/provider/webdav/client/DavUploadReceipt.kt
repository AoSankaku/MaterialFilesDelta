/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.webdav.client

import me.zhanghai.android.files.provider.webdav.StrongEntityTag
import okhttp3.Headers

/** Validated response metadata returned after a complete DAV upload. */
internal data class DavUploadReceipt(
    val sha256: String?,
    val strongEntityTag: StrongEntityTag?
) {
    companion object {
        fun parse(headers: Headers): DavUploadReceipt {
            val hashValues = headers.values(SHA256_HEADER)
            val sha256 = hashValues.singleOrNull()?.takeIf(SHA256_PATTERN::matches)?.lowercase()

            val etagValues = headers.values(ETAG_HEADER)
            val ocEtagValues = headers.values(OC_ETAG_HEADER)
            val standardTag = etagValues.singleOrNull()?.let(StrongEntityTag::parse)
            val ocTag = ocEtagValues.singleOrNull()?.let(StrongEntityTag::parse)
            val strongTag = when {
                etagValues.size > 1 || ocEtagValues.size > 1 -> null
                etagValues.isNotEmpty() && standardTag == null -> null
                ocEtagValues.isNotEmpty() && ocTag == null -> null
                standardTag != null && ocTag != null && standardTag != ocTag -> null
                else -> standardTag ?: ocTag
            }
            return DavUploadReceipt(sha256, strongTag)
        }

        private const val SHA256_HEADER = "X-Hash-SHA256"
        private const val ETAG_HEADER = "ETag"
        private const val OC_ETAG_HEADER = "OC-Etag"
        private val SHA256_PATTERN = Regex("[0-9a-fA-F]{64}")
    }
}
