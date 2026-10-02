/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files

import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider

internal object TestFileSystemProvider {
    private var installed = false

    @Synchronized
    fun install() {
        if (installed) {
            return
        }
        try {
            FileSystemProvider.installDefaultProvider(LinuxFileSystemProvider)
        } catch (e: Error) {
            // The java8 registry can outlive Robolectric's sandbox for this helper.
            if (e.message != "A provider has already been installed") {
                throw e
            }
        }
        installed = true
    }
}
