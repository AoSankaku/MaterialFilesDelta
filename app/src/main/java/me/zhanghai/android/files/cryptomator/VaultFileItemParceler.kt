package me.zhanghai.android.files.cryptomator

import android.os.Parcel
import kotlinx.parcelize.Parceler
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.filelist.getCollationKeyForFileName
import me.zhanghai.android.files.filelist.name
import me.zhanghai.android.files.util.readParcelable
import java.text.Collator
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Job dialogs retain decrypted metadata in memory; saved state contains only a safe fallback. */
object VaultFileItemParceler : Parceler<FileItem> {
    private val items = ConcurrentHashMap<String, FileItem>()

    override fun create(parcel: Parcel): FileItem {
        val token = parcel.readString()
        val fallback = checkNotNull(parcel.readParcelable<FileItem>())
        return token?.let(items::get)?.takeUnless { it.path.isLockedCryptomatorPath } ?: fallback
    }

    override fun FileItem.write(parcel: Parcel, flags: Int) {
        if (!path.isCryptomatorPath) {
            parcel.writeString(null)
            parcel.writeParcelable(this, flags)
            return
        }
        val token = UUID.randomUUID().toString()
        items[token] = this
        val root = path.physicalVaultLocation
        parcel.writeString(token)
        parcel.writeParcelable(copy(path = root,
            nameCollationKey = Collator.getInstance().getCollationKeyForFileName(root.name)), flags)
    }

    fun clearLocked() {
        items.entries.removeAll { it.value.path.isLockedCryptomatorPath }
    }
}
