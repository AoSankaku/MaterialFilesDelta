/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.remote

import android.os.IBinder
import android.os.RemoteException
import java.io.IOException
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.DirectoryStream
import java8.nio.file.Path
import me.zhanghai.android.files.provider.common.PathIteratorDirectoryStream

internal class RemoteDirectoryStreamInterface(
    private val directoryStream: DirectoryStream<Path>,
    private val clientOwnerToken: IBinder
) : IRemoteDirectoryStream.Stub() {
    private val lock = Any()
    private val readLock = Any()
    private var iterator: Iterator<Path>? = null
    private var isReading = false
    private var isCloseRequested = false
    private var isSourceCloseClaimed = false
    private var isDeathRecipientLinked = false

    private val deathRecipient = IBinder.DeathRecipient { onClientOwnerDied() }

    init {
        try {
            clientOwnerToken.linkToDeath(deathRecipient, 0)
            isDeathRecipientLinked = true
        } catch (e: RemoteException) {
            try {
                directoryStream.close()
            } catch (closeException: Exception) {
                e.addSuppressed(closeException)
            }
            throw IOException("Client owning the remote directory stream has died", e)
        }
    }

    override fun nextBatch(
        maxEntries: Int,
        exception: ParcelableException
    ): ParcelableDirectoryStream? = tryRun(exception) {
        nextBatch(maxEntries)
    }

    private fun nextBatch(maxEntries: Int): ParcelableDirectoryStream {
        require(maxEntries > 0) { "maxEntries must be positive" }
        val limit = maxEntries.coerceAtMost(MAX_BATCH_SIZE)
        synchronized(readLock) {
            synchronized(lock) {
                if (isCloseRequested) {
                    return emptyBatch()
                }
                isReading = true
            }

            val paths = ArrayList<Path>(limit)
            var reachedEof = false
            var readFailure: Throwable? = null
            try {
                val streamIterator = iterator ?: directoryStream.iterator().also { iterator = it }
                while (paths.size < limit) {
                    synchronized(lock) {
                        if (isCloseRequested) {
                            break
                        }
                    }
                    if (!streamIterator.hasNext()) {
                        reachedEof = true
                        break
                    }
                    paths.add(streamIterator.next())
                }
            } catch (e: DirectoryIteratorException) {
                readFailure = e.cause ?: e
            } catch (e: Throwable) {
                readFailure = e
            }

            val closeSource = synchronized(lock) {
                isReading = false
                if (reachedEof || readFailure != null) {
                    isCloseRequested = true
                }
                if (isCloseRequested && !isSourceCloseClaimed) {
                    isSourceCloseClaimed = true
                    true
                } else {
                    false
                }
            }
            val closeFailure = if (closeSource) closeSourceAndUnlinkOwner() else null
            if (readFailure != null) {
                closeFailure?.let(readFailure::addSuppressed)
                when (readFailure) {
                    is IOException -> throw readFailure
                    is RuntimeException -> throw readFailure
                    is Error -> throw readFailure
                    else -> throw IOException(readFailure)
                }
            }
            if (closeFailure != null) {
                when (closeFailure) {
                    is IOException -> throw closeFailure
                    is RuntimeException -> throw closeFailure
                    else -> throw IOException(closeFailure)
                }
            }
            return ParcelableDirectoryStream(
                PathIteratorDirectoryStream(paths.iterator(), null) { true }
            )
        }
    }

    override fun close(exception: ParcelableException) {
        tryRun(exception) {
            requestClose()
        }
    }

    private fun requestClose() {
        val closeSource = synchronized(lock) {
            isCloseRequested = true
            if (!isReading && !isSourceCloseClaimed) {
                isSourceCloseClaimed = true
                true
            } else {
                false
            }
        }
        if (closeSource) {
            closeSourceAndUnlinkOwner()?.let { throw it }
        } else {
            unlinkOwnerDeathRecipient()
        }
    }

    private fun onClientOwnerDied() {
        try {
            requestClose()
        } catch (_: Exception) {
            // There is no client left to receive an error. The source close is still attempted once.
        }
    }

    private fun closeSourceAndUnlinkOwner(): Exception? {
        var failure: Exception? = null
        try {
            directoryStream.close()
        } catch (e: Exception) {
            failure = e
        } finally {
            try {
                unlinkOwnerDeathRecipient()
            } catch (e: Exception) {
                if (failure == null) {
                    failure = e
                } else {
                    failure.addSuppressed(e)
                }
            }
        }
        return failure
    }

    private fun unlinkOwnerDeathRecipient() {
        val shouldUnlink = synchronized(lock) {
            if (isDeathRecipientLinked) {
                isDeathRecipientLinked = false
                true
            } else {
                false
            }
        }
        if (shouldUnlink) {
            clientOwnerToken.unlinkToDeath(deathRecipient, 0)
        }
    }

    private fun emptyBatch(): ParcelableDirectoryStream = ParcelableDirectoryStream(
        PathIteratorDirectoryStream(emptyList<Path>().iterator(), null) { true }
    )

    companion object {
        const val MAX_BATCH_SIZE = 16
    }
}
