/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.content.Context
import android.content.Intent
import androidx.annotation.DrawableRes
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.provider.webdav.client.Authority
import me.zhanghai.android.files.provider.webdav.client.Protocol
import me.zhanghai.android.files.provider.webdav.createWebDavRootPath
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.putArgs
import kotlin.random.Random

@Parcelize
class NextcloudServer(
    override val id: Long,
    override val customName: String?,
    val baseServerUrl: String,
    val loginName: String,
    val userId: String,
    private val encryptedAppPassword: String,
    private val appPasswordIv: String
) : Storage() {
    constructor(
        id: Long?,
        customName: String?,
        baseServerUrl: String,
        loginName: String,
        userId: String,
        encryptedAppPassword: String,
        appPasswordIv: String
    ) : this(
        id ?: Random.nextLong(), customName, baseServerUrl, loginName, userId,
        encryptedAppPassword, appPasswordIv
    )

    val authority: Authority
        get() {
            val serverUrl = NextcloudLoginFlowClient.parseServerUrl(baseServerUrl)
            return Authority(Protocol.DAVS, serverUrl.host, serverUrl.port, loginName)
        }

    val relativePath: String
        get() = NextcloudLoginFlowClient.createDavRelativePath(baseServerUrl, userId)

    override val iconRes: Int
        @DrawableRes
        get() = R.drawable.nextcloud_icon_white_24dp

    override fun getDefaultName(context: Context): String = baseServerUrl

    override val description: String
        get() = baseServerUrl

    override val path: Path
        get() = authority.createWebDavRootPath().resolve(relativePath)

    fun createAuthentication(context: Context) =
        NextcloudCredentialEncryption.decryptAuthentication(context, encryptedAppPassword, appPasswordIv)

    fun withCustomName(name: String?): NextcloudServer = NextcloudServer(
        id, name, baseServerUrl, loginName, userId, encryptedAppPassword, appPasswordIv
    )

    override fun createEditIntent(): Intent =
        EditNextcloudActivity::class.createIntent().putArgs(EditNextcloudFragment.Args(this))

    override fun toString(): String =
        "NextcloudServer(id=$id, customName=$customName, baseServerUrl=$baseServerUrl, " +
            "loginName=$loginName, userId=$userId, credentials=<encrypted>)"
}
