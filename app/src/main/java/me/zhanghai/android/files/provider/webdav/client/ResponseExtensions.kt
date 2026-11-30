/*
 * Copyright (c) 2024 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.webdav.client

import at.bitfire.dav4jvm.HttpUtils
import at.bitfire.dav4jvm.Response
import at.bitfire.dav4jvm.property.webdav.CreationDate
import at.bitfire.dav4jvm.property.webdav.GetContentLength
import at.bitfire.dav4jvm.property.webdav.GetETag
import at.bitfire.dav4jvm.property.webdav.GetLastModified
import at.bitfire.dav4jvm.property.webdav.ResourceType
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import me.zhanghai.android.files.provider.webdav.StrongEntityTag

val Response.creationTime: Instant?
    get() {
        val date = this[CreationDate::class.java]?.creationDate?.trim() ?: return null
        return try {
            OffsetDateTime.parse(date).toInstant()
        } catch (_: DateTimeParseException) {
            HttpUtils.parseDate(date)
        }
    }

val Response.isDirectory: Boolean
    get() = this[ResourceType::class.java]?.types?.contains(ResourceType.COLLECTION) == true

val Response.isSymbolicLink: Boolean
    get() = newLocation != null

val Response.lastModifiedTime: Instant?
    get() = this[GetLastModified::class.java]?.lastModified

internal val Response.strongEntityTag: StrongEntityTag?
    get() = if (isSuccess()) {
        properties.filterIsInstance<GetETag>().singleOrNull()?.rawETag?.let(StrongEntityTag::parse)
    } else {
        null
    }

val Response.size: Long
    get() = this[GetContentLength::class.java]?.contentLength ?: 0
