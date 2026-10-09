/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.content.Intent
import android.net.Uri
import android.test.InstrumentationTestCase
import android.widget.EditText
import android.widget.RadioGroup
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java8.nio.file.Paths
import java8.nio.file.StandardOpenOption
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.provider.archive.archiver.ArchiveReader
import me.zhanghai.android.files.provider.archive.archiver.ArchiveWriter
import me.zhanghai.android.files.provider.common.newByteChannel
import me.zhanghai.android.files.provider.document.DocumentFileSystem
import me.zhanghai.android.files.provider.document.DocumentFileSystemProvider
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.libarchive.Archive

@Suppress("DEPRECATION")
class CreateArchiveDeviceTest : InstrumentationTestCase() {
    fun testCompressFolderOpensDialogOnRealActivity() {
        val fixture = File(
            instrumentation.targetContext.externalCacheDir!!, "compress-ui-${UUID.randomUUID()}"
        )
        val folder = File(fixture, "Photos")
        assertTrue(folder.mkdirs())
        val intent = Intent(instrumentation.targetContext, FileListActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply { extraPath = Paths.get(fixture.path) }
        val activity = instrumentation.startActivitySync(intent) as FileListActivity
        val loaded = CountDownLatch(1)
        var model: FileListViewModel? = null
        var fragment: FileListFragment? = null
        val observer = Observer<Stateful<List<FileItem>>> {
            if (it is Success || it is Failure) loaded.countDown()
        }
        try {
            instrumentation.runOnMainSync {
                fragment = activity.supportFragmentManager.findFragmentById(android.R.id.content)
                    as FileListFragment
                model = ViewModelProvider(fragment!!)[FileListViewModel::class.java]
                model!!.fileListLiveData.observeForever(observer)
            }
            assertTrue("File list initialization did not finish", loaded.await(20, TimeUnit.SECONDS))
            val file = Paths.get(folder.path).loadFileItem()
            val sdFileSystem = DocumentFileSystem(
                DocumentFileSystemProvider,
                Uri.parse("content://com.android.externalstorage.documents/tree/1234-5678%3A")
            )
            for (selectedFile in listOf(file, file.copy(path = sdFileSystem.getPath("/Photos")))) {
                instrumentation.runOnMainSync {
                    fragment!!.showCreateArchiveDialog(selectedFile)
                    fragment!!.childFragmentManager.executePendingTransactions()
                }
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync {
                    val dialog = fragment!!.childFragmentManager.fragments
                        .filterIsInstance<CreateArchiveDialogFragment>().single()
                    assertTrue(dialog.requireDialog().isShowing)
                    fun resourceId(name: String) = activity.resources.getIdentifier(
                        name, "id", activity.packageName
                    )
                    assertEquals("Photos", dialog.requireDialog()
                        .findViewById<EditText>(resourceId("nameEdit")).text.toString())
                    val group = dialog.requireDialog()
                        .findViewById<RadioGroup>(resourceId("typeGroup"))
                    for (name in listOf("zipRadio", "tarXzRadio", "sevenZRadio")) {
                        group.check(resourceId(name))
                    }
                    dialog.dismissNow()
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                model?.fileListLiveData?.removeObserver(observer)
                activity.finish()
            }
            fixture.deleteRecursively()
        }
    }

    fun testNativeCompressionAndEncryptedSevenZRoundTrip() {
        val fixture = File(
            instrumentation.targetContext.externalCacheDir!!, "compress-io-${UUID.randomUUID()}"
        )
        assertTrue(fixture.mkdir())
        val source = File(fixture, "日本語.txt")
        val contents = "compression round trip\n".repeat(1024).toByteArray()
        source.writeBytes(contents)
        try {
            for ((format, filter, password) in listOf(
                Triple(Archive.FORMAT_ZIP, Archive.FILTER_NONE, null),
                Triple(Archive.FORMAT_ZIP, Archive.FILTER_NONE, "パスワード"),
                Triple(Archive.FORMAT_TAR, Archive.FILTER_XZ, null),
                Triple(Archive.FORMAT_7ZIP, Archive.FILTER_NONE, null),
                Triple(Archive.FORMAT_7ZIP, Archive.FILTER_NONE, "パスワード")
            )) {
                for (level in listOf(0, 6, 9)) {
                    val output = Paths.get(
                        File(fixture, "out-$format-${password != null}-$level").path
                    )
                    output.newByteChannel(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                        .use { channel ->
                            ArchiveWriter(channel, format, filter, password, level).use { writer ->
                                writer.write(Paths.get(source.path), Paths.get(source.name), 0, null)
                            }
                        }
                    val root = Paths.get("/")
                    val passwords = listOfNotNull(password)
                    val entries = ArchiveReader.readEntries(output, passwords, root).first
                    val entry = entries.values.single { !it.isDirectory }
                    val actual = ArchiveReader.newInputStream(output, passwords, entry)!!.use {
                        it.readBytes()
                    }
                    assertTrue(contents.contentEquals(actual))
                }
            }
        } finally {
            fixture.deleteRecursively()
        }
    }
}
