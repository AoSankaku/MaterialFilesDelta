/*
 * Copyright (c) 2024 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.common

import java.time.Instant
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileTime
import kotlin.reflect.KClass

val KClass<FileTime>.EPOCH: FileTime
    get() = FileTime.from(Instant.EPOCH)

/** The NIO compatibility value for unavailable metadata is also a valid timestamp. */
internal val BasicFileAttributes.lastModifiedTimeOrNull: FileTime?
    get() = when (this) {
        is AbstractBasicFileAttributes -> knownLastModifiedTime
        is AbstractPosixFileAttributes -> knownLastModifiedTime
        is AbstractContentProviderFileAttributes -> knownLastModifiedTime
        else -> lastModifiedTime()
    }

internal val BasicFileAttributes.creationTimeOrNull: FileTime?
    get() = when (this) {
        is AbstractBasicFileAttributes -> knownCreationTime
        is AbstractPosixFileAttributes -> knownCreationTime
        is ContentProviderFileAttributes -> null
        else -> creationTime()
    }
