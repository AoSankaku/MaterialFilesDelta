/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 * Portions adapted from Delta Vault, Copyright (c) 2026 Delta Vault contributors,
 * available under GNU Affero General Public License version 3.
 */
package me.zhanghai.android.files.cryptomator

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java8.nio.file.Path
import me.zhanghai.android.files.provider.document.documentTreeUri
import me.zhanghai.android.files.provider.document.documentUri
import me.zhanghai.android.files.provider.document.isDocumentPath
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.app.AppActivity
import org.deltavault.core.LocalStore
import org.deltavault.core.VaultSession
import org.deltavault.core.VaultStream

/** Fixed-root Cryptomator UI. It never persists decrypted view state or credentials. */
class CryptomatorActivity : AppActivity(), CryptomatorSessions.Listener {
    companion object {
        private const val IMPORT_REQUEST = 100
        private const val TREE_REQUEST = 101
        private const val TEXT_LIMIT = 1024 * 1024
        private const val IMPORT_LIMIT = 16 * 1024 * 1024

        @JvmStatic
        fun createIntent(context: Context, root: Path): Intent =
            Intent(context, CryptomatorActivity::class.java).apply { extraPath = root }
    }

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val epoch = AtomicInteger()
    private val connectionGate = Any()
    private val trackedPlaintext = Collections.newSetFromMap(IdentityHashMap<ByteArray, Boolean>())
    private val trackedPasswords = Collections.newSetFromMap(IdentityHashMap<CharArray, Boolean>())

    private lateinit var sessionOwner: CryptomatorSessions
    private lateinit var autoLockSettings: AutoLockSettings
    private var sessionEntry: CryptomatorSessions.Entry? = null
    private var detachedForPaneReturn = false
    private lateinit var views: SecureViews
    private var root: Path? = null
    private var expectedTreeUri: Uri? = null
    private var selectedTreeUri: Uri? = null
    private var selectedRootId: String? = null
    private var accessError: String? = null
    @Volatile private var session: VaultSession? = null
    @Volatile private var store: LocalStore? = null
    private var pendingCompletion: Completion? = null
    private var currentDirectoryId = ""
    private val parents = ArrayList<String>()
    private var status: TextView? = null
    private var content: LinearLayout? = null
    private var dialog: AlertDialog? = null
    private var documentDialog: AlertDialog? = null
    private var document: DocumentViewer? = null
    private var busy = false
    private var stopped = false
    private var importStream: InputStream? = null
    private var importPlain: ByteArray? = null
    private var importPickerDestination: String? = null
    private var pendingImportUri: Uri? = null
    private var pendingImportDestination: String? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(null)
        sessionOwner = CryptomatorSessions.get(application)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (session != null) {
                    if (busy) error("処理中は別ペインへ戻れません。")
                    else if (parents.isNotEmpty()) {
                        currentDirectoryId = parents.removeAt(parents.lastIndex)
                        saveNavigation()
                        refresh()
                    } else returnToFileBrowser()
                } else finish()
            }
        })
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
        views = SecureViews(this)
        autoLockSettings = AutoLockSettings(this)
        if (Build.VERSION.SDK_INT < 26) {
            Toast.makeText(this, "暗号化保管庫は Android 8.0 以降で利用できます。", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        root = intent.extraPath
        if (root == null) {
            Toast.makeText(this, "保管庫の場所を読み取れません。", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        initializeStorageAccess(root!!)
        val retained = sessionOwner.attach(root!!, this)
        if (retained != null && selectedTreeUri != null) {
            sessionEntry = retained
            session = retained.session
            store = retained.store
            currentDirectoryId = retained.currentDirectoryId()
            parents.clear()
            parents.addAll(retained.parents())
            refresh()
        } else {
            if (retained != null) sessionOwner.revoke(retained, false)
            showLocked()
        }
    }

    override fun onSessionRevoked(entry: CryptomatorSessions.Entry) {
        if (sessionEntry === entry) lock(false, sessionAlreadyRevoked = true)
    }

    override fun onStart() {
        super.onStart()
        stopped = false
        // Enforce elapsed time before any pending work or viewer can expose decrypted content.
        sessionEntry?.autoLock?.expireIfDue()
        val completion = pendingCompletion
        pendingCompletion = null
        completion?.let(::deliver)
        try {
            document?.setForeground(true)
        } catch (_: RuntimeException) {
            lock(false)
        } catch (_: LinkageError) {
            lock(false)
        } catch (_: OutOfMemoryError) {
            lock(false)
        }
    }

    override fun onStop() {
        stopped = true
        try {
            document?.setForeground(false)
        } catch (_: RuntimeException) {
            lock(false)
        } catch (_: LinkageError) {
            lock(false)
        } catch (_: OutOfMemoryError) {
            lock(false)
        }
        if (session == null && busy) lock(false)
        super.onStop()
    }

    override fun onDestroy() {
        if (!detachedForPaneReturn) lock(false)
        importPickerDestination = null
        pendingImportUri = null
        pendingImportDestination = null
        io.shutdownNow()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Never save decrypted names, text, images, paths, credentials or vault keys.
    }

    private class Completion(
        val generation: Int,
        val apply: () -> Unit,
        val discard: () -> Unit
    )

    private fun trackPlaintext(bytes: ByteArray, generation: Int): Boolean = synchronized(connectionGate) {
        if (epoch.get() != generation) {
            Arrays.fill(bytes, 0)
            false
        } else {
            trackedPlaintext.add(bytes)
            true
        }
    }

    private fun wipePlaintext(bytes: ByteArray) {
        synchronized(connectionGate) { trackedPlaintext.remove(bytes) }
        Arrays.fill(bytes, 0)
    }

    private fun trackPassword(chars: CharArray, generation: Int): Boolean = synchronized(connectionGate) {
        if (epoch.get() != generation) {
            Arrays.fill(chars, '\u0000')
            false
        } else {
            trackedPasswords.add(chars)
            true
        }
    }

    private fun wipePassword(chars: CharArray) {
        synchronized(connectionGate) { trackedPasswords.remove(chars) }
        Arrays.fill(chars, '\u0000')
    }

    private fun deliver(completion: Completion) {
        sessionEntry?.autoLock?.expireIfDue()
        if (completion.generation != epoch.get() || isFinishing || isDestroyed) {
            completion.discard()
        } else if (stopped) {
            pendingCompletion?.discard?.invoke()
            pendingCompletion = completion
        } else {
            completion.apply()
        }
    }

    private fun saveNavigation() {
        sessionOwner.updateNavigation(sessionEntry, currentDirectoryId, parents)
    }

    /** Leaves this Activity while keeping only the encrypted-root session in process memory. */
    private fun returnToFileBrowser() {
        val entry = sessionEntry
        if (entry == null || session == null || store == null) {
            lock(false)
            finish()
            return
        }
        if (busy) {
            error("処理中は別ペインへ戻れません。")
            return
        }
        saveNavigation()
        sessionOwner.detach(entry, this)
        sessionEntry = null
        detachedForPaneReturn = true

        val input: InputStream?
        val plaintext: List<ByteArray>
        val passwords: List<CharArray>
        synchronized(connectionGate) {
            epoch.incrementAndGet()
            input = importStream
            importStream = null
            importPlain = null
            plaintext = ArrayList(trackedPlaintext)
            trackedPlaintext.clear()
            passwords = ArrayList(trackedPasswords)
            trackedPasswords.clear()
        }
        busy = false
        val pending = pendingCompletion
        pendingCompletion = null
        try { pending?.discard?.invoke() } catch (_: Exception) { }
        val activeViewer = document
        document = null
        closeDocumentViewer(activeViewer)
        val dialogs = listOfNotNull(documentDialog, dialog).distinct()
        documentDialog = null
        dialog = null
        dialogs.forEach {
            try { it.dismiss() } catch (_: RuntimeException) { } catch (_: LinkageError) { } catch (_: OutOfMemoryError) { }
        }
        try { input?.close() } catch (_: IOException) { }
        plaintext.forEach { Arrays.fill(it, 0) }
        passwords.forEach { Arrays.fill(it, '\u0000') }
        // Drop all decrypted names and views before returning to the file panes.
        session = null
        store = null
        currentDirectoryId = ""
        parents.clear()
        pendingImportUri = null
        pendingImportDestination = null
        importPickerDestination = null
        status = null
        content = null
        root = null
        setContentView(View(this))
        finish()
    }

    private fun whenStarted(action: () -> Unit) {
        main.post {
            sessionEntry?.autoLock?.expireIfDue()
            deliver(Completion(epoch.get(), action) {})
        }
    }

    private fun screen(title: String, subtitle: String) {
        val shell = views.column()
        shell.setPadding(views.dp(20), views.dp(28), views.dp(20), views.dp(24))
        shell.addView(views.text("CRYPTOMATOR", 12, views.ACCENT))
        shell.addView(views.title(title))
        shell.addView(views.text(subtitle, 14, views.MUTED))
        if (session != null) {
            shell.addView(views.button("別ペインへ戻る", ::returnToFileBrowser))
            shell.addView(views.button("すべてロック", ::lockVisible))
        }
        status = views.text(if (busy) "処理中…" else "", 14, views.MUTED)
        shell.addView(status)
        val scroll = ScrollView(this)
        content = views.column().apply { setPadding(0, 0, 0, 0) }
        scroll.addView(content)
        shell.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(shell)
    }

    private fun showLocked() {
        if (!::views.isInitialized || isFinishing || isDestroyed) return
        screen(
            "保管庫",
            if (pendingImportUri == null) "パスワードは保存せず、端末上で解除します。"
            else "解除後、選択したファイルを暗号化して取り込みます。"
        )
        accessError?.let { content?.addView(views.text(it, 14, views.MUTED)) }
        if (selectedTreeUri != null) {
            content?.addView(views.button("保管庫を解除", ::requestUnlock))
        } else if (expectedTreeUri != null) {
            content?.addView(views.button("保管庫フォルダーへのアクセスを許可", ::requestTreeAccess))
        }
        content?.addView(
            views.button(
                "自動ロック設定（${AutoLockSettings.label(autoLockSettings.seconds())}）",
                ::configureAutoLock
            )
        )
        content?.addView(views.text("復号したファイルはアプリ内でのみ表示します。", 14, views.MUTED))
    }

    private fun requestUnlock() {
        if (selectedTreeUri == null || selectedRootId == null) {
            requestTreeAccess()
            return
        }
        if (busy || stopped || session != null) return
        val form = views.column()
        val password = views.input("保管庫パスワード", true)
        form.addView(password)
        form.addView(views.text("対応形式: Cryptomator format 8", 14, views.MUTED))
        dialog = AlertDialog.Builder(this)
            .setTitle("保管庫を解除")
            .setView(form)
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("解除", null)
            .create()
        dialog?.setOnDismissListener { password.setText("") }
        dialog?.setOnShowListener {
            dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val secret = password.takeChars()
                dialog?.dismiss()
                unlock(secret)
            }
        }
        showDialog()
    }

    private fun configureAutoLock() {
        if (busy || stopped) return
        val choices = AutoLockSettings.choices()
        val labels = choices.map(AutoLockSettings::label).toTypedArray()
        val selected = choices.indexOf(autoLockSettings.seconds()).coerceAtLeast(0)
        dialog = AlertDialog.Builder(this)
            .setTitle("アプリを離れてから自動ロック")
            .setSingleChoiceItems(labels, selected) { shown, which ->
                try {
                    autoLockSettings.setSeconds(choices[which])
                    sessionOwner.updateTimeoutSeconds(choices[which])
                    shown.dismiss()
                    showLocked()
                } catch (_: IOException) {
                    error("自動ロック設定を保存できません。")
                }
            }
            .setNegativeButton("閉じる", null)
            .create()
        showDialog()
    }

    private fun unlock(password: CharArray) {
        if (busy || stopped) {
            Arrays.fill(password, '\u0000')
            return
        }
        busy = true
        status?.text = "保管庫を解除しています…"
        val generation = epoch.get()
        val uri = selectedTreeUri
        val documentId = selectedRootId
        if (!trackPassword(password, generation)) return
        try {
            io.execute {
            var candidate: LocalStore? = null
            var opened: VaultSession? = null
            try {
                if (epoch.get() != generation) throw IOException("The vault was locked.")
                val grantedTree = uri ?: throw IOException("Missing vault folder permission")
                val vaultDocumentId = documentId ?: throw IOException("Missing vault document ID")
                val openedStore = LocalStore(SafDocumentTree(application.contentResolver, grantedTree, vaultDocumentId))
                candidate = openedStore
                synchronized(connectionGate) {
                    if (epoch.get() != generation) throw IOException("The vault was locked.")
                    store = openedStore
                }
                val successfulSession = VaultSession.unlock(openedStore, password)
                opened = successfulSession
                val successfulStore = openedStore
                main.post {
                    deliver(
                        Completion(
                            generation,
                            {
                                val vaultRoot = root ?: throw IOException("Missing vault root")
                                val entry = sessionOwner.create(
                                    vaultRoot, successfulSession, successfulStore,
                                    autoLockSettings.seconds(), this
                                )
                                if (entry == null) {
                                    successfulStore.close()
                                    successfulSession.close()
                                    if (store === successfulStore) store = null
                                    busy = false
                                    showLocked()
                                    error("保管庫セッションを開始できません。")
                                } else {
                                    sessionEntry = entry
                                    session = entry.session
                                    store = entry.store
                                    currentDirectoryId = entry.currentDirectoryId()
                                    parents.clear()
                                    parents.addAll(entry.parents())
                                    busy = false
                                    if (pendingImportUri != null) resumePendingImport() else refresh()
                                }
                            },
                            { successfulSession.close() }
                        )
                    )
                }
            } catch (_: Exception) {
                if (opened != null) opened.close() else candidate?.close()
                synchronized(connectionGate) {
                    if (store === candidate) store = null
                }
                main.post {
                    deliver(
                        Completion(
                            generation,
                            {
                                busy = false
                                showLocked()
                                error("保管庫を解除できません。場所、アクセス権、パスワード、対応形式を確認してください。")
                            }
                        ) {}
                    )
                }
            } finally {
                wipePassword(password)
            }
            }
        } catch (_: Exception) {
            wipePassword(password)
            busy = false
            showLocked()
            error("保管庫の解除処理を開始できません。")
        }
    }


    private fun <T> perform(
        work: (VaultSession) -> T,
        discard: (T) -> Unit = ::dispose,
        sensitive: ByteArray? = null,
        done: (T) -> Unit
    ) {
        val generation = epoch.get()
        val selected = session
        if (selected == null || busy || stopped) {
            sensitive?.let(::wipePlaintext)
            return
        }
        if (sensitive != null && !trackPlaintext(sensitive, generation)) return
        busy = true
        status?.text = "処理中…"
        try {
            io.execute {
                try {
                    if (epoch.get() != generation) throw IOException("The vault was locked.")
                    val result = work(selected)
                    main.post {
                        deliver(
                            Completion(
                                generation,
                                {
                                    busy = false
                                    status?.text = ""
                                    done(result)
                                },
                                { discard(result) }
                            )
                        )
                    }
                } catch (_: Exception) {
                    main.post {
                        deliver(
                            Completion(
                                generation,
                                {
                                    busy = false
                                    status?.text = ""
                                    error("操作を完了できません。ファイルの完全性、競合、アクセス権、サイズ上限を確認してください。")
                                }
                            ) {}
                        )
                    }
                } finally {
                    sensitive?.let(::wipePlaintext)
                }
            }
        } catch (_: Exception) {
            sensitive?.let(::wipePlaintext)
            busy = false
            status?.text = ""
            error("暗号化処理を開始できません。")
        }
    }

    private fun refresh() {
        val vault = session ?: return
        if (busy) return
        screen("保管庫", if (parents.isEmpty()) "ルート" else "フォルダー · 深さ ${parents.size}")
        if (parents.isNotEmpty()) {
            content?.addView(
                views.button("上のフォルダー") {
                    if (busy) return@button
                    currentDirectoryId = parents.removeAt(parents.lastIndex)
                    saveNavigation()
                    refresh()
                }
            )
        }
        content?.addView(views.button("ファイルを取り込む", ::chooseImport))
        content?.addView(views.button("テキストを作成") { edit(null, null) })
        content?.addView(views.button("フォルダーを作成", ::createDirectory))
        content?.addView(views.button("再読み込み", ::refresh))
        val directory = currentDirectoryId
        perform({ it.list(directory) }) { nodes ->
            if (nodes.isEmpty()) content?.addView(views.text("このフォルダーは空です。", 16, views.MUTED))
            nodes.forEach { node ->
                content?.addView(
                    views.button((if (node.directory) "▸  " else "•  ") + node.name) { open(node) }
                )
            }
        }
    }

    private fun open(node: VaultSession.Node) {
        if (busy) return
        if (node.directory) {
            parents.add(currentDirectoryId)
            currentDirectoryId = node.directoryId
            saveNavigation()
            refresh()
        } else if (DocumentPreview.isPdf(node.name)) {
            perform({ it.openStream(node) }) { stream -> previewDocument(node, stream) }
        } else {
            perform({ it.read(node) }) { file -> preview(node, file) }
        }
    }

    private fun preview(node: VaultSession.Node, file: VaultSession.ReadFile) {
        val extension = node.name.lowercase(Locale.ROOT)
        if (DocumentPreview.isImage(node.name)) {
            previewDocument(node, file)
            return
        }
        if (file.bytes.size > TEXT_LIMIT || !isTextExtension(extension)) {
            file.close()
            error("この形式はアプリ内で閲覧できません。テキストは1 MiB、画像は16 MiB、PDFは256 MiBまでです。")
            return
        }
        try {
            val decoded = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(file.bytes))
            if (decoded.hasArray()) Arrays.fill(decoded.array(), '\u0000')
            edit(node, file)
        } catch (_: CharacterCodingException) {
            file.close()
            error("UTF-8テキストとして読み取れません。")
        }
    }

    private fun previewDocument(node: VaultSession.Node, input: AutoCloseable) {
        val generation = epoch.get()
        var created: DocumentPreview? = null
        var createdDialog: AlertDialog? = null
        try {
            val failed = Runnable {
                val viewer = created
                val viewerDialog = createdDialog
                if (viewer != null && viewerDialog != null) {
                    failDocumentPreview(generation, viewer, viewerDialog)
                }
            }
            val preview = when (input) {
                is VaultStream -> DocumentPreview(this, views, input, node.name, failed)
                is VaultSession.ReadFile -> DocumentPreview(this, views, input, node.name, failed)
                else -> throw IOException("Unsupported preview input")
            }
            created = preview
            document = preview
            val shown = AlertDialog.Builder(this).setTitle(node.name).setView(preview.view)
                .setPositiveButton("閉じる", null).create()
            createdDialog = shown
            documentDialog = shown
            dialog = shown
            shown.setOnDismissListener {
                closeDocumentViewer(preview)
                if (document === preview) document = null
                if (documentDialog === shown) documentDialog = null
                if (dialog === shown) dialog = null
            }
            showDialog()
            shown.window?.setLayout(-1, -1)
        } catch (_: IOException) {
            discardDocumentPreview(created, createdDialog, input)
            error("画像・PDFを表示できません。")
        } catch (_: RuntimeException) {
            discardDocumentPreview(created, createdDialog, input)
            error("画像・PDFを表示できません。")
        } catch (_: LinkageError) {
            discardDocumentPreview(created, createdDialog, input)
            error("画像・PDFを表示できません。")
        } catch (_: OutOfMemoryError) {
            discardDocumentPreview(created, createdDialog, input)
            error("画像・PDFを表示できません。")
        }
    }

    private fun failDocumentPreview(generation: Int, viewer: DocumentViewer, shown: AlertDialog) {
        if (epoch.get() != generation || document !== viewer || documentDialog !== shown) return
        document = null
        documentDialog = null
        if (dialog === shown) dialog = null
        closeDocumentViewer(viewer)
        try { shown.dismiss() } catch (_: RuntimeException) { } catch (_: LinkageError) { } catch (_: OutOfMemoryError) { }
        error("画像・PDFを表示できません。対応形式、サイズ、通信、ファイルの完全性を確認してください。")
    }

    private fun discardDocumentPreview(viewer: DocumentPreview?, shown: AlertDialog?, input: AutoCloseable) {
        if (document === viewer) document = null
        if (documentDialog === shown) documentDialog = null
        if (dialog === shown) dialog = null
        try { shown?.dismiss() } catch (_: RuntimeException) { } catch (_: LinkageError) { } catch (_: OutOfMemoryError) { }
        if (viewer != null) closeDocumentViewer(viewer)
        try { input.close() } catch (_: Exception) { } catch (_: LinkageError) { } catch (_: OutOfMemoryError) { }
    }

    private fun closeDocumentViewer(viewer: DocumentViewer?) {
        try { viewer?.close() } catch (_: RuntimeException) { } catch (_: LinkageError) { } catch (_: OutOfMemoryError) { }
    }
    private fun isTextExtension(name: String): Boolean =
        name.endsWith(".txt") || name.endsWith(".md") || name.endsWith(".csv") || name.endsWith(".json")
            || name.endsWith(".xml") || name.endsWith(".log") || name.endsWith(".yaml") || name.endsWith(".yml")

    private fun edit(node: VaultSession.Node?, file: VaultSession.ReadFile?) {
        if (busy) {
            file?.close()
            return
        }
        val form = views.column()
        val name = views.input("ファイル名（例: note.txt）", false).apply {
            setText(node?.name ?: "note.txt")
            isEnabled = node == null
        }
        val text = views.input("本文（UTF-8）", false).apply {
            setSingleLine(false)
            minLines = 6
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        if (file != null) text.setText(String(file.bytes, StandardCharsets.UTF_8))
        val etag = file?.etag
        file?.close()
        form.addView(name)
        form.addView(text)
        val scroll = ScrollView(this).apply { addView(form) }
        dialog = AlertDialog.Builder(this)
            .setTitle(if (node == null) "テキストを作成" else "テキストを編集")
            .setView(scroll)
            .setNegativeButton("閉じる", null)
            .setPositiveButton("暗号化して保存", null)
            .create()
        dialog?.setOnDismissListener {
            text.setText("")
            name.setText("")
        }
        dialog?.setOnShowListener {
            dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val plain = text.text.toString().toByteArray(StandardCharsets.UTF_8)
                if (plain.size > TEXT_LIMIT) {
                    Arrays.fill(plain, 0)
                    error("テキストは1 MiBまでです。")
                    return@setOnClickListener
                }
                val filename = name.text.toString()
                val directory = currentDirectoryId
                dialog?.dismiss()
                perform(
                    work = { vault ->
                        if (node == null) vault.writeNew(directory, filename, plain)
                        else vault.overwrite(node, plain, etag)
                    },
                    sensitive = plain,
                    done = { refresh() }
                )
            }
        }
        showDialog()
    }

    private fun createDirectory() {
        if (busy) return
        val name = views.input("フォルダー名", false)
        dialog = AlertDialog.Builder(this)
            .setTitle("フォルダーを作成")
            .setView(name)
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("作成", null)
            .create()
        dialog?.setOnDismissListener { name.setText("") }
        dialog?.setOnShowListener {
            dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val folder = name.text.toString()
                val parent = currentDirectoryId
                dialog?.dismiss()
                perform({ vault -> vault.createDirectory(parent, folder) }) { refresh() }
            }
        }
        showDialog()
    }

    private fun chooseImport() {
        if (busy || session == null) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
        importPickerDestination = currentDirectoryId
        try {
            startActivityForResult(intent, IMPORT_REQUEST)
        } catch (_: Exception) {
            importPickerDestination = null
            error("ファイル選択画面を開けません。")
        }
    }

    private fun initializeStorageAccess(path: Path) {
        try {
            if (path.isDocumentPath) {
                val tree = path.documentTreeUri
                val documentId = DocumentsContract.getDocumentId(path.documentUri)
                // Before API 29, opaque document IDs cannot be proven to be beneath a selected subtree.
                if (Build.VERSION.SDK_INT < 29 && documentId != DocumentsContract.getTreeDocumentId(tree)) {
                    throw IOException("Choose the vault itself as the granted folder on this Android version.")
                }
                val hasPersistentWriteGrant = contentResolver.persistedUriPermissions.any {
                    it.uri == tree && it.isReadPermission && it.isWritePermission
                }
                if (!hasPersistentWriteGrant) throw IOException("A persisted read/write folder grant is required.")
                selectedTreeUri = tree
                selectedRootId = documentId
            } else {
                val expected = LocalVaultAccess.expectedTree(path)
                expectedTreeUri = expected
                selectedTreeUri = LocalVaultAccess.findGrantedTree(this, expected)
                selectedRootId = selectedTreeUri?.let(DocumentsContract::getTreeDocumentId)
                if (selectedTreeUri == null) accessError = "保管庫フォルダーへの読み書きアクセスが必要です。"
            }
        } catch (_: Exception) {
            accessError = "この保存場所では安全な保管庫アクセスを利用できません。"
        }
    }

    private fun requestTreeAccess() {
        if (busy || stopped || session != null) return
        val expected = expectedTreeUri
        if (expected == null) {
            error(accessError ?: "保管庫フォルダーへのアクセスを取得できません。")
            return
        }
        try {
            startActivityForResult(LocalVaultAccess.pickerIntent(expected), TREE_REQUEST)
        } catch (_: Exception) {
            error("保管庫フォルダー選択画面を開けません。")
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == TREE_REQUEST) {
            if (resultCode != RESULT_OK) return
            val expected = expectedTreeUri ?: return
            try {
                val granted = LocalVaultAccess.acceptGrant(
                    this, expected, data ?: throw IOException("No folder selected")
                )
                selectedTreeUri = granted
                selectedRootId = DocumentsContract.getTreeDocumentId(granted)
                accessError = null
                showLocked()
                requestUnlock()
            } catch (_: Exception) {
                accessError = "保管庫そのものを選択し、読み書きアクセスを許可してください。"
                showLocked()
            }
            return
        }
        if (requestCode != IMPORT_REQUEST) return
        val uri = if (resultCode == RESULT_OK) data?.data else null
        val destination = importPickerDestination
        importPickerDestination = null
        if (uri == null || destination == null) return
        pendingImportUri = uri
        pendingImportDestination = destination
        if (session == null) {
            showLocked()
            requestUnlock()
        } else {
            whenStarted { resumePendingImport() }
        }
    }

    private fun resumePendingImport() {
        if (session == null || busy || stopped) return
        val uri = pendingImportUri ?: return
        val destination = pendingImportDestination ?: return
        pendingImportUri = null
        pendingImportDestination = null
        upload(uri, destination)
    }

    private fun upload(uri: Uri, destination: String) {
        val importEpoch = epoch.get()
        perform(
            work = { vault ->
                val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null).use { cursor: Cursor? ->
                    if (cursor == null || !cursor.moveToFirst()) throw IOException("Imported file name is unavailable.")
                    cursor.getString(0) ?: throw IOException("Imported file name is unavailable.")
                }
                val plain = ByteArray(IMPORT_LIMIT)
                try {
                    if (!trackPlaintext(plain, importEpoch)) throw IOException("The vault was locked.")
                    val input = contentResolver.openInputStream(uri) ?: throw IOException("Unable to open imported file.")
                    synchronized(connectionGate) {
                        if (epoch.get() != importEpoch) {
                            input.close()
                            throw IOException("The vault was locked.")
                        }
                        importStream = input
                        importPlain = plain
                    }
                    input.use {
                        var used = 0
                        while (used < plain.size) {
                            if (epoch.get() != importEpoch) throw IOException("The vault was locked.")
                            val count = it.read(plain, used, plain.size - used)
                            if (count == -1) break
                            used += count
                        }
                        if (used == plain.size && it.read() != -1) throw IOException("Imported files are limited to 16 MiB.")
                        if (epoch.get() != importEpoch) throw IOException("The vault was locked.")
                        val exact = plain.copyOf(used)
                        try {
                            if (!trackPlaintext(exact, importEpoch)) throw IOException("The vault was locked.")
                            vault.writeNew(destination, name, exact)
                        } finally {
                            wipePlaintext(exact)
                        }
                    }
                    null
                } finally {
                    wipePlaintext(plain)
                    synchronized(connectionGate) {
                        if (importPlain === plain) {
                            importPlain = null
                            importStream = null
                        }
                    }
                }
            },
            done = { parents.clear(); currentDirectoryId = ""; saveNavigation(); refresh() }
        )
    }

    private fun lock(visible: Boolean, sessionAlreadyRevoked: Boolean = false) {
        val activeStore: LocalStore?
        val input: InputStream?
        val plaintext: List<ByteArray>
        val passwords: List<CharArray>
        synchronized(connectionGate) {
            epoch.incrementAndGet()
            activeStore = store
            store = null
            input = importStream
            importStream = null
            importPlain = null
            plaintext = ArrayList(trackedPlaintext)
            trackedPlaintext.clear()
            passwords = ArrayList(trackedPasswords)
            trackedPasswords.clear()
        }
        val activeEntry = sessionEntry
        sessionEntry = null
        if (!sessionAlreadyRevoked) sessionOwner.revoke(activeEntry, false)
        busy = false
        val pending = pendingCompletion
        pendingCompletion = null
        val activeSession = session
        session = null
        val activeViewer = document
        document = null
        documentDialog = null
        try { activeStore?.close() } catch (_: Exception) { }
        try { activeSession?.close() } catch (_: Exception) { }
        try { input?.close() } catch (_: IOException) { }
        // Revoke storage and session streams before renderer teardown can wait on a read.
        closeDocumentViewer(activeViewer)
        plaintext.forEach { Arrays.fill(it, 0) }
        passwords.forEach { Arrays.fill(it, '\u0000') }
        try { pending?.discard?.invoke() } catch (_: Exception) { }
        val activeDialog = dialog
        dialog = null
        try { activeDialog?.dismiss() } catch (_: Exception) { } catch (_: LinkageError) { } catch (_: OutOfMemoryError) { }
        currentDirectoryId = ""
        parents.clear()
        if (!isFinishing && !isDestroyed && ::views.isInitialized) showLocked()
        if (visible) Toast.makeText(this, "保管庫をロックしました。", Toast.LENGTH_SHORT).show()
    }

    private fun lockVisible() {
        lock(true)
        sessionOwner.revokeAll(true)
    }

    private fun dispose(result: Any?) {
        when (result) {
            is AutoCloseable -> try { result.close() } catch (_: Exception) { }
            is ByteArray -> Arrays.fill(result, 0)
            is CharArray -> Arrays.fill(result, '\u0000')
        }
    }

    private fun error(message: String) {
        if (stopped || isFinishing || isDestroyed) return
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun showDialog() {
        val shown = dialog ?: return
        shown.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) setHideOverlayWindows(true)
        }
        shown.show()
        shown.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) setHideOverlayWindows(true)
        }
    }

    private fun EditText.takeChars(): CharArray {
        val editable = text
        val chars = CharArray(editable.length)
        android.text.TextUtils.getChars(editable, 0, editable.length, chars, 0)
        setText("")
        return chars
    }

}
