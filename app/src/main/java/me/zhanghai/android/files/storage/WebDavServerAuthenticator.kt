/*
 * Copyright (c) 2024 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import java.io.IOException
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.provider.webdav.client.Authentication
import me.zhanghai.android.files.provider.webdav.client.Authenticator
import me.zhanghai.android.files.provider.webdav.client.Authority
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat

internal class DuplicateWebDavStorageException : IOException(
    "A storage already uses this WebDAV account"
)

object WebDavServerAuthenticator : Authenticator {
    private val transientServers = mutableSetOf<WebDavServer>()
    private val transientNextcloudServers = mutableSetOf<NextcloudServer>()

    override fun getAuthentication(authority: Authority): Authentication? {
        val transientNextcloud = synchronized(transientNextcloudServers) {
            transientNextcloudServers.filter { it.authority == authority }
        }
        if (transientNextcloud.size > 1) {
            throw DuplicateWebDavStorageException()
        }

        val transientWebDav = synchronized(transientServers) {
            transientServers.filter { it.authority == authority }
        }
        if (transientNextcloud.isNotEmpty() && transientWebDav.isNotEmpty()) {
            throw DuplicateWebDavStorageException()
        }
        transientNextcloud.singleOrNull()?.let { return it.createAuthentication(application) }
        transientWebDav.firstOrNull()?.let { return it.authentication }

        return when (val server = findStoredWebDavServer(authority, Settings.STORAGES.valueCompat)) {
            is WebDavServer -> server.authentication
            is NextcloudServer -> server.createAuthentication(application)
            else -> null
        }
    }

    fun addTransientServer(server: WebDavServer) {
        synchronized(transientServers) { transientServers += server }
    }

    fun removeTransientServer(server: WebDavServer) {
        synchronized(transientServers) { transientServers -= server }
    }

    fun addTransientNextcloudServer(server: NextcloudServer) {
        synchronized(transientNextcloudServers) { transientNextcloudServers += server }
    }

    fun removeTransientNextcloudServer(server: NextcloudServer) {
        synchronized(transientNextcloudServers) { transientNextcloudServers -= server }
    }

    fun checkNoDuplicate(server: NextcloudServer) {
        Storages.checkNoDuplicateWebDavAccount(server)
    }
}

internal fun findStoredWebDavServer(authority: Authority, storages: List<Storage>): Storage? {
    val matchingStorages = storages.filter {
        when (it) {
            is WebDavServer -> it.authority == authority
            is NextcloudServer -> it.authority == authority
            else -> false
        }
    }
    val nextcloudServers = matchingStorages.filterIsInstance<NextcloudServer>()
    if (nextcloudServers.isNotEmpty() && matchingStorages.size > 1) {
        throw DuplicateWebDavStorageException()
    }
    if (nextcloudServers.size > 1) {
        throw DuplicateWebDavStorageException()
    }
    return nextcloudServers.singleOrNull() ?: matchingStorages.filterIsInstance<WebDavServer>().firstOrNull()
}
