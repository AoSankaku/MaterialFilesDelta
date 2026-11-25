/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.file

import android.os.Build
import android.os.Parcelable
import androidx.annotation.WorkerThread
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.cryptomator.CryptomatorCreateActivity
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.cryptomator.isSolidExplorerFolderLocation
import me.zhanghai.android.files.filelist.getCollationKeyForFileName
import me.zhanghai.android.files.filelist.name
import me.zhanghai.android.files.provider.common.AndroidFileTypeDetector
import me.zhanghai.android.files.provider.common.isHidden
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.common.readSymbolicLinkByteString
import me.zhanghai.android.files.util.ParcelableParceler
import java.io.IOException
import java.text.CollationKey
import java.text.Collator

@Parcelize
data class FileItem(
    val path: @WriteWith<ParcelableParceler> Path,
    val nameCollationKey: @WriteWith<ParcelableParceler> CollationKey,
    val attributesNoFollowLinks: @WriteWith<ParcelableParceler> BasicFileAttributes,
    val symbolicLinkTarget: String?,
    private val symbolicLinkTargetAttributes: @WriteWith<ParcelableParceler> BasicFileAttributes?,
    val isHidden: Boolean,
    val mimeType: MimeType,
    val isCryptomatorVault: Boolean = false,
    val isVaultLauncher: Boolean = false,
    @IgnoredOnParcel val canEncrypt: Boolean = false
) : Parcelable {
    val attributes: BasicFileAttributes
        get() = symbolicLinkTargetAttributes ?: attributesNoFollowLinks

    val isSolidExplorerFolder: Boolean
        get() = Build.VERSION.SDK_INT >= 26 && attributesNoFollowLinks.isDirectory &&
            !isCryptomatorVault && path.isSolidExplorerFolderLocation

    val isSymbolicLinkBroken: Boolean
        get() {
            check(attributesNoFollowLinks.isSymbolicLink) { "Not a symbolic link" }
            return symbolicLinkTargetAttributes == null
        }
}

@WorkerThread
@Throws(IOException::class)
fun Path.loadFileItem(): FileItem {
    return loadFileItemMetadata().loadFileItem()
}

/** Metadata read once before file-list entries receive their more expensive vault checks. */
internal data class FileItemMetadata(
    val path: Path,
    val nameCollationKey: CollationKey,
    val attributesNoFollowLinks: BasicFileAttributes,
    val symbolicLinkTarget: String?,
    private val symbolicLinkTargetAttributes: BasicFileAttributes?,
    val isHidden: Boolean,
    val mimeType: MimeType
) {
    fun toSortFileItem(): FileItem = FileItem(
        path, nameCollationKey, attributesNoFollowLinks, symbolicLinkTarget,
        symbolicLinkTargetAttributes, isHidden, mimeType
    )

    @WorkerThread
    @Throws(IOException::class)
    fun loadFileItem(): FileItem {
        if (!attributesNoFollowLinks.isSymbolicLink) {
            val isCryptomatorVault = attributesNoFollowLinks.isDirectory &&
                CryptomatorVault.isVaultRoot(path, attributesNoFollowLinks)
            val canEncrypt = attributesNoFollowLinks.isDirectory && !isCryptomatorVault &&
                CryptomatorCreateActivity.isSupported(path) &&
                path.parent?.let { CryptomatorCreateActivity.isSupported(it) } == true
            return FileItem(
                path, nameCollationKey, attributesNoFollowLinks, null, null, isHidden, mimeType,
                isCryptomatorVault, canEncrypt = canEncrypt
            )
        }
        val isCryptomatorContent = symbolicLinkTargetAttributes != null &&
            CryptomatorVault.findContainingVault(path) != null
        return FileItem(
            path, nameCollationKey, attributesNoFollowLinks, symbolicLinkTarget,
            symbolicLinkTargetAttributes, isHidden, mimeType, isCryptomatorContent
        )
    }
}

@WorkerThread
@Throws(IOException::class)
internal fun Path.loadFileItemMetadata(): FileItemMetadata {
    val nameCollationKey = Collator.getInstance().getCollationKeyForFileName(name)
    val attributes = readAttributes(BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    val isHidden = isHidden
    if (!attributes.isSymbolicLink) {
        val mimeType = AndroidFileTypeDetector.getMimeType(this, attributes).asMimeType()
        return FileItemMetadata(this, nameCollationKey, attributes, null, null, isHidden, mimeType)
    }
    val symbolicLinkTarget = readSymbolicLinkByteString().toString()
    val symbolicLinkTargetAttributes = try {
        readAttributes(BasicFileAttributes::class.java)
    } catch (e: IOException) {
        e.printStackTrace()
        null
    }
    val mimeType = AndroidFileTypeDetector.getMimeType(
        this, symbolicLinkTargetAttributes ?: attributes
    ).asMimeType()
    return FileItemMetadata(
        this, nameCollationKey, attributes, symbolicLinkTarget, symbolicLinkTargetAttributes,
        isHidden, mimeType
    )
}
