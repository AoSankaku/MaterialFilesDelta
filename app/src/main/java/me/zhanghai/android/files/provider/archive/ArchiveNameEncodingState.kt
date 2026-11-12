/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive

import java.nio.charset.Charset
import java8.nio.file.Path

/** A user's filename-encoding choice for one archive. */
class ArchiveNameEncodingPolicy private constructor(
    val hasDecision: Boolean,
    val charsetName: String?
) {
    override fun equals(other: Any?): Boolean = other is ArchiveNameEncodingPolicy &&
        hasDecision == other.hasDecision && charsetName == other.charsetName

    override fun hashCode(): Int = 31 * hasDecision.hashCode() + (charsetName?.hashCode() ?: 0)

    override fun toString(): String =
        "ArchiveNameEncodingPolicy(hasDecision=$hasDecision, charsetName=$charsetName)"

    internal fun explicitCharset(): Charset? = charsetName?.let(Charset::forName)

    companion object {
        val AUTOMATIC = ArchiveNameEncodingPolicy(hasDecision = false, charsetName = null)
        val APP_DEFAULT = ArchiveNameEncodingPolicy(hasDecision = true, charsetName = null)

        fun explicit(charsetName: String): ArchiveNameEncodingPolicy {
            // Canonical names avoid ambiguous aliases (for example, Java calls this windows-31j
            // even though libarchive's compatible name for it is CP932).
            return ArchiveNameEncodingPolicy(
                hasDecision = true,
                charsetName = Charset.forName(charsetName).name()
            )
        }
    }
}

/** The effective encoding and policy revision currently held by an archive filesystem. */
data class ArchiveNameEncodingState(
    val policy: ArchiveNameEncodingPolicy,
    val effectiveCharsetName: String,
    val revision: Long,
    val nameMappingRevision: Long
)

/** A reversible encoding change, valid only until the archive receives another choice. */
class ArchiveNameEncodingChange internal constructor(
    val root: Path,
    val previousPolicy: ArchiveNameEncodingPolicy,
    val newPolicy: ArchiveNameEncodingPolicy,
    val appliedRevision: Long,
    private val owner: ArchiveFileSystem
) {
    fun undo(restoreAutomaticDetection: Boolean = true): Boolean =
        owner.undoFileNameEncodingChange(this, restoreAutomaticDetection)
}
