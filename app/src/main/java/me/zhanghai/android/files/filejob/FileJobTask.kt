/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filejob

import java.util.concurrent.Callable
import java.util.concurrent.FutureTask

/** Future cancellation can precede I/O cleanup; only returning from run releases the vault guard. */
internal class FileJobTask(run: () -> Unit, private val onFinished: () -> Unit) :
    FutureTask<Unit>(Callable { run() }) {
    override fun run() {
        try {
            super.run()
        } finally {
            onFinished()
        }
    }
}
