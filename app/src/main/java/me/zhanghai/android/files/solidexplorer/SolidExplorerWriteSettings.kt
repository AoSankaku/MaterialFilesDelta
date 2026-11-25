package me.zhanghai.android.files.solidexplorer

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException

/** The device's explicit opt-in is kept outside settings exports and Android backups. */
internal class SolidExplorerWriteSettings(path: File) {
    private val file = AtomicFile(path)

    @Volatile
    var isAllowed: Boolean = readAllowed()
        private set

    @Synchronized
    fun setAllowed(allowed: Boolean) {
        if (allowed == isAllowed) return
        val output = file.startWrite()
        try {
            output.write(if (allowed) 1 else 0)
            file.finishWrite(output)
        } catch (error: IOException) {
            file.failWrite(output)
            throw error
        }
        if (readAllowed() != allowed) throw IOException("Could not save Solid Explorer write setting")
        isAllowed = allowed
    }

    fun checkAllowed() {
        if (!isAllowed) throw SolidExplorerWritesDisabledException()
    }

    /** Serialize publication of a new entry with a change to the setting. */
    @Synchronized
    fun <T> withWriteAccess(block: () -> T): T {
        checkAllowed()
        return block()
    }

    private fun readAllowed(): Boolean = try {
        file.openRead().use { it.read() == 1 && it.read() == -1 }
    } catch (_: IOException) {
        false
    }

    companion object {
        private var instance: SolidExplorerWriteSettings? = null

        @Synchronized
        fun get(context: Context): SolidExplorerWriteSettings =
            instance ?: SolidExplorerWriteSettings(context.noBackupFilesDir.resolve("solid-explorer-write"))
                .also { instance = it }
    }
}

internal class SolidExplorerWritesDisabledException : IOException("Solid Explorer writes are disabled")
