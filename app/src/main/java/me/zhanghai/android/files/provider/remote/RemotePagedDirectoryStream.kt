/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.remote

import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import java.io.IOException

internal data class PagedDirectoryStreamOpenResult(
    val isImplemented: Boolean,
    val remoteStream: IRemoteDirectoryStream?
)

/** Opens the paged method while preserving compatibility with older remote services. */
@Throws(IOException::class)
internal fun IRemoteFileSystemProvider.openPagedDirectoryStream(
    directory: ParcelableObject,
    filter: ParcelableObject,
    clientOwnerToken: IBinder
): PagedDirectoryStreamOpenResult {
    val binder = asBinder()
    if (binder.queryLocalInterface(IRemoteFileSystemProvider.DESCRIPTOR) != null) {
        return PagedDirectoryStreamOpenResult(
            isImplemented = true,
            remoteStream = call { exception ->
                newPagedDirectoryStream(directory, filter, clientOwnerToken, exception)
            }
        )
    }

    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    try {
        data.writeInterfaceToken(IRemoteFileSystemProvider.DESCRIPTOR)
        data.writeTypedObjectCompat(directory, 0)
        data.writeTypedObjectCompat(filter, 0)
        data.writeStrongBinder(clientOwnerToken)
        val isImplemented = try {
            binder.transact(
                IRemoteFileSystemProvider.Stub.TRANSACTION_newPagedDirectoryStream,
                data,
                reply,
                0
            )
        } catch (e: RemoteException) {
            throw RemoteFileSystemException(e)
        }
        if (!isImplemented) {
            return PagedDirectoryStreamOpenResult(isImplemented = false, remoteStream = null)
        }

        try {
            reply.readException()
            val remoteStream = IRemoteDirectoryStream.Stub.asInterface(reply.readStrongBinder())
            val exception = ParcelableException()
            if (reply.readInt() != 0) {
                exception.readFromParcel(reply)
            }
            exception.value?.let { throw it }
            return PagedDirectoryStreamOpenResult(isImplemented = true, remoteStream = remoteStream)
        } catch (e: RemoteException) {
            throw RemoteFileSystemException(e)
        }
    } finally {
        reply.recycle()
        data.recycle()
    }
}

private fun Parcel.writeTypedObjectCompat(value: android.os.Parcelable?, flags: Int) {
    if (value == null) {
        writeInt(0)
    } else {
        writeInt(1)
        value.writeToParcel(this, flags)
    }
}
