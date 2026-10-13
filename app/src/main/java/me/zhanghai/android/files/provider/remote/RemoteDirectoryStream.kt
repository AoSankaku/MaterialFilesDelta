/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.remote

import android.os.IBinder
import java.io.IOException
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.DirectoryStream
import java8.nio.file.Path

internal class RemoteDirectoryStream(
    private val remoteStream: IRemoteDirectoryStream,
    @Suppress("unused") private val clientOwnerToken: IBinder
) : DirectoryStream<Path> {
    private val lock = Any()
    private val iteratorLock = Any()
    private var isClosed = false
    private var isIteratorReturned = false
    private var isEof = false

    @Throws(IOException::class)
    override fun iterator(): MutableIterator<Path> {
        synchronized(lock) {
            check(!isClosed) { "This directory stream is closed" }
            check(!isIteratorReturned) { "The iterator has already been returned" }
            isIteratorReturned = true
        }
        return object : MutableIterator<Path> {
            private var pageIterator: Iterator<Path> = emptyList<Path>().iterator()

            override fun hasNext(): Boolean = synchronized(iteratorLock) {
                hasNextLocked()
            }

            override fun next(): Path = synchronized(iteratorLock) {
                if (!hasNextLocked()) {
                    throw NoSuchElementException()
                }
                pageIterator.next()
            }

            override fun remove() {
                throw UnsupportedOperationException()
            }

            private fun hasNextLocked(): Boolean {
                synchronized(lock) {
                    if (isClosed || isEof) {
                        return false
                    }
                }
                if (pageIterator.hasNext()) {
                    return true
                }
                val batch = try {
                    remoteStream.call { exception ->
                        nextBatch(RemoteDirectoryStreamInterface.MAX_BATCH_SIZE, exception)
                    } ?: throw IOException("Remote directory stream returned no batch")
                } catch (e: IOException) {
                    closeAfterIterationFailure(e)
                    throw DirectoryIteratorException(e)
                } catch (e: RuntimeException) {
                    closeAfterIterationFailure(e)
                    throw e
                }
                pageIterator = batch.value.iterator()
                if (pageIterator.hasNext()) {
                    return true
                }
                synchronized(lock) {
                    isEof = true
                }
                closeRemoteStream()
                return false
            }
        }
    }

    @Throws(IOException::class)
    override fun close() {
        val shouldClose = synchronized(lock) {
            if (isClosed) {
                false
            } else {
                isClosed = true
                true
            }
        }
        if (shouldClose) {
            remoteStream.call { exception -> close(exception) }
        }
    }

    private fun closeAfterIterationFailure(failure: Exception) {
        try {
            close()
        } catch (closeException: IOException) {
            failure.addSuppressed(closeException)
        }
    }

    private fun closeRemoteStream() {
        val shouldClose = synchronized(lock) {
            if (isClosed) {
                false
            } else {
                isClosed = true
                true
            }
        }
        if (shouldClose) {
            try {
                remoteStream.call { exception -> close(exception) }
            } catch (_: IOException) {
                // EOF already closed the source stream; this call only releases remote ownership.
            }
        }
    }
}
