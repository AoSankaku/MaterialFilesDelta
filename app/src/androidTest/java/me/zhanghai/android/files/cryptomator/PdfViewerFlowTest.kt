/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.filelist.FileListFragment
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultCreator

@Suppress("DEPRECATION")
class PdfViewerFlowTest : InstrumentationTestCase() {
    fun testLocalPdfOpensInTheViewer() = withFixture { directory, pdf ->
        File(directory, FILE_NAME).writeBytes(pdf)
        verifyFileListPreview(Paths.get(directory.path), null) { }
    }

    fun testCryptomatorPdfIsClearedOnLock() = verifyVaultPreview(solid = false)

    fun testSolidExplorerPdfIsClearedOnLock() = verifyVaultPreview(solid = true)

    private fun verifyVaultPreview(solid: Boolean) = withFixture { directory, pdf ->
        val encrypted = File(directory, if (solid) "encrypted.sec" else "vault")
        assertTrue(encrypted.mkdir())
        val physical = Paths.get(encrypted.path)
        val owner = CryptomatorSessions.forApplication(
            instrumentation.targetContext.applicationContext as Application
        )
        val password = "pdf-fixture".toCharArray()
        val entry = try {
            if (solid) {
                val permission = SolidExplorerWriteSettings(File(directory, "write-permission"))
                permission.setAllowed(true)
                val folder = SolidExplorerFolder.create(
                    LocalDocumentTree(encrypted.path), password, permission
                )
                try {
                    folder.writeNew(null, FILE_NAME, object : RemoteStore.Reader {
                        override fun size(): Long = pdf.size.toLong()

                        override fun readFully(
                            position: Long, destination: ByteArray, offset: Int, length: Int
                        ) {
                            val start = position.toInt()
                            pdf.copyInto(destination, offset, start, start + length)
                        }

                        override fun close() = Unit
                    })
                    checkNotNull(onMain {
                        owner.createSolid(physical, folder, AutoLockSettings.DEFAULT_SECONDS)
                    })
                } catch (error: Throwable) {
                    folder.close()
                    throw error
                }
            } else {
                val store = LocalStore(LocalDocumentTree(encrypted.path))
                val session = VaultCreator.create(store, password)
                try {
                    session.writeNew("", FILE_NAME, pdf)
                    checkNotNull(onMain {
                        owner.create(physical, session, store, AutoLockSettings.DEFAULT_SECONDS, null)
                    })
                } catch (error: Throwable) {
                    session.close()
                    throw error
                }
            }
        } finally {
            password.fill('\u0000')
        }
        try {
            val mounted = CryptomatorFileSystemProvider.mount(physical, entry)
            verifyFileListPreview(mounted, entry) { owner.revoke(entry, false) }
        } finally {
            onMain { owner.revoke(entry, false) }
        }
    }

    private fun verifyFileListPreview(
        directory: Path, entry: CryptomatorSessions.Entry?, lock: () -> Unit
    ) {
        val context = instrumentation.targetContext
        val monitor = instrumentation.addMonitor(PdfViewerActivity::class.java.name, null, false)
        var fileList: FileListActivity? = null
        var viewer: PdfViewerActivity? = null
        try {
            val intent = FileListActivity.createViewIntent(directory)
                .setClass(context, FileListActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val list = instrumentation.startActivitySync(intent) as FileListActivity
            fileList = list
            val pane = await("The requested directory did not open") {
                (list.supportFragmentManager.findFragmentById(android.R.id.content)
                    as? FileListFragment)?.takeIf {
                    it.isResumed && it.isPaneInitialized && it.currentPath == directory
                }
            }
            val item = directory.resolve(FILE_NAME).loadFileItem()
            onMain { pane.openFile(item) }
            var preview = instrumentation.waitForMonitorWithTimeout(monitor, 10_000L)
                as? PdfViewerActivity ?: error("The file list did not open the PDF viewer")
            viewer = preview

            awaitPage(preview, red = true)
            onMain { changePage(preview, R.string.secure_preview_next_page) }
            awaitPage(preview, red = false)
            preview = recreateViewer(preview)
            viewer = preview
            awaitPage(preview, red = false)
            onMain { changePage(preview, R.string.secure_preview_previous_page) }
            val lastPage = awaitPage(preview, red = true)
            if (entry != null) {
                onMain {
                    assertTrue(entry.isUsable)
                    assertTrue(preview.window.attributes.flags and
                        WindowManager.LayoutParams.FLAG_SECURE != 0)
                    lock()
                    assertTrue("The decrypted page was not cleared", lastPage.isRecycled)
                    assertTrue("The PDF viewer was not closed on lock", preview.isFinishing)
                }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            onMain {
                viewer?.finish()
                fileList?.finish()
            }
            instrumentation.waitForIdleSync()
        }
    }

    private fun recreateViewer(activity: PdfViewerActivity): PdfViewerActivity {
        val monitor = instrumentation.addMonitor(PdfViewerActivity::class.java.name, null, false)
        try {
            onMain { activity.recreate() }
            return instrumentation.waitForMonitorWithTimeout(monitor, 10_000L)
                as? PdfViewerActivity ?: error("The PDF viewer did not reopen")
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun changePage(activity: PdfViewerActivity, label: Int) {
        val description = activity.getString(label)
        val button = findView(activity.window.decorView) { it.contentDescription == description }
        assertNotNull(description, button)
        assertTrue(description, checkNotNull(button).isEnabled)
        assertTrue(description, button.performClick())
    }

    private fun awaitPage(activity: PdfViewerActivity, red: Boolean): Bitmap =
        await(if (red) "The first PDF page did not render" else "The second PDF page did not render") {
            val image = findView(activity.window.decorView) { it is ZoomImageView } as? ZoomImageView
            val page = image?.currentImage() ?: return@await null
            if (page.isRecycled) return@await null
            val pixel = page.getPixel(page.width / 2, page.height / 2)
            page.takeIf {
                if (red) Color.red(pixel) > 200 && Color.blue(pixel) < 60
                else Color.blue(pixel) > 200 && Color.red(pixel) < 60
            }
        }

    private fun findView(root: View, matches: (View) -> Boolean): View? {
        if (matches(root)) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findView(root.getChildAt(index), matches)?.let { return it }
            }
        }
        return null
    }

    private fun <T : Any> await(message: String, read: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + 12_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            onMain(read)?.let { return it }
            SystemClock.sleep(40L)
        }
        error(message)
    }

    private fun <T> onMain(block: () -> T): T {
        val outcome = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { outcome.set(runCatching(block)) }
        return outcome.get().getOrThrow()
    }

    private fun withFixture(run: (File, ByteArray) -> Unit) {
        val external = checkNotNull(instrumentation.targetContext.externalCacheDir)
        val directory = File(external, "pdf-flow-${UUID.randomUUID()}").canonicalFile
        assertTrue(directory.mkdir())
        try {
            val pdf = instrumentation.context.assets.open("pages.pdf").use { it.readBytes() }
            run(directory, pdf)
        } finally {
            assertTrue(directory.deleteRecursively())
        }
    }

    private companion object {
        const val FILE_NAME = "pages.pdf"
    }
}
