package me.zhanghai.android.files.cryptomator

import java8.nio.file.Path
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath

/** Includes archive entries whose backing file belongs to an unlocked vault. */
val Path.isCryptomatorContentPath: Boolean
    get() {
        var source = this
        while (source.isArchivePath) source = source.archiveFile
        return source.isCryptomatorPath
    }
