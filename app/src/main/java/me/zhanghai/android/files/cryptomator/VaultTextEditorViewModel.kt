/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.cryptomator

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java8.nio.file.Files
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.deltavault.core.RemoteStore

/** Keeps vault text and its conflict token only in wipeable process memory. */
internal class VaultTextEditorViewModel(
    file: Path,
    private val sessions: CryptomatorSessions
) : ViewModel() {
    enum class Phase { LOADING, READY, SAVING, LOAD_FAILED, TOO_LARGE, LOCKED }
    enum class Message { SAVED, SAVED_AND_CLOSE, SAVE_FAILED, TOO_LARGE }

    data class State(
        val phase: Phase,
        val writable: Boolean,
        val dirty: Boolean = false,
        val message: Message? = null,
        val messageId: Int = 0
    )

    data class EditorDraft(val text: CharArray, val selectionStart: Int, val selectionEnd: Int)

    private var path: Path? = file
    private var baseline: CharArray? = null
    private var etag: String? = null
    private var retainedDraft: EditorDraft? = null
    private var operationJob: Job? = null
    private var nextMessageId = 0
    private val writable = !file.isSolidExplorerPath && !file.fileSystem.isReadOnly
    private val lockListener = Runnable {
        if (this.path?.isLockedCryptomatorPath == true) lock()
    }

    private val mutableState = MutableStateFlow(State(Phase.LOADING, writable))
    val state: StateFlow<State> = mutableState

    init {
        sessions.addLockListener(lockListener)
        if (file.isLockedCryptomatorPath) {
            lock()
        } else {
            load(file)
        }
    }

    fun takeEditorDraft(): EditorDraft? {
        val draft = retainedDraft
        if (draft != null) {
            retainedDraft = null
            return draft
        }
        val text = baseline ?: return null
        return EditorDraft(text.copyOf(), text.size, text.size)
    }

    fun retainEditorDraft(text: CharSequence, selectionStart: Int, selectionEnd: Int) {
        if (mutableState.value.phase == Phase.LOCKED) return
        retainedDraft?.text?.fill('\u0000')
        retainedDraft = EditorDraft(
            text.copyChars(),
            selectionStart.coerceIn(0, text.length),
            selectionEnd.coerceIn(0, text.length)
        )
    }

    fun isDirty(text: CharSequence): Boolean {
        val original = baseline ?: return false
        return !text.contentEquals(original)
    }

    fun updateDirty(text: CharSequence) {
        val current = mutableState.value
        if (current.phase != Phase.READY) return
        val dirty = isDirty(text)
        if (current.dirty != dirty || current.message != null) {
            mutableState.value = current.copy(dirty = dirty, message = null)
        }
    }

    fun acknowledgeMessage(messageId: Int) {
        val current = mutableState.value
        if (current.messageId == messageId && current.message != null) {
            mutableState.value = current.copy(message = null)
        }
    }

    fun save(text: CharSequence, closeAfterSave: Boolean) {
        val currentPath = path ?: return
        val current = mutableState.value
        val expectedEtag = etag ?: return
        if (current.phase != Phase.READY || !writable) return

        val snapshot = text.copyChars()
        if (snapshot.contentEquals(baseline)) {
            snapshot.fill('\u0000')
            updateDirty(text)
            return
        }

        mutableState.value = current.copy(phase = Phase.SAVING, dirty = true, message = null)
        operationJob = viewModelScope.launch {
            var encoded: ByteArray? = null
            var committedEtag: String? = null
            var keepSnapshot = false
            try {
                withContext(Dispatchers.IO) {
                    encoded = encodeUtf8(snapshot)
                    committedEtag = CryptomatorFileSystemProvider.overwriteVaultFile(
                        currentPath, checkNotNull(encoded), expectedEtag
                    )
                }
                committedEtag?.let { keepSnapshot = completeSave(snapshot, it, closeAfterSave) }
            } catch (error: CancellationException) {
                // A dispatcher cancellation can arrive after the storage provider committed.
                committedEtag?.let { keepSnapshot = completeSave(snapshot, it, closeAfterSave) }
                throw error
            } catch (_: TextTooLargeException) {
                finishSave(Message.TOO_LARGE)
            } catch (_: Exception) {
                finishSave(Message.SAVE_FAILED)
            } finally {
                encoded?.fill(0)
                if (!keepSnapshot) snapshot.fill('\u0000')
                if (operationJob?.isActive == false) operationJob = null
            }
        }
    }

    fun lock() {
        if (mutableState.value.phase == Phase.LOCKED) return
        operationJob?.cancel()
        operationJob = null
        path = null
        etag = null
        baseline?.fill('\u0000')
        baseline = null
        retainedDraft?.text?.fill('\u0000')
        retainedDraft = null
        mutableState.value = mutableState.value.copy(
            phase = Phase.LOCKED, dirty = false, message = null
        )
    }

    override fun onCleared() {
        sessions.removeLockListener(lockListener)
        operationJob?.cancel()
        operationJob = null
        baseline?.fill('\u0000')
        baseline = null
        retainedDraft?.text?.fill('\u0000')
        retainedDraft = null
        etag = null
        path = null
    }

    private fun load(file: Path) {
        operationJob = viewModelScope.launch {
            var loaded: LoadedText? = null
            try {
                withContext(Dispatchers.IO) { loaded = readText(file) }
                val result = loaded ?: return@launch
                if (mutableState.value.phase == Phase.LOCKED || file.isLockedCryptomatorPath) {
                    return@launch
                }
                baseline = result.text
                etag = result.etag
                loaded = null
                mutableState.value = mutableState.value.copy(phase = Phase.READY)
            } catch (error: CancellationException) {
                throw error
            } catch (_: TextTooLargeException) {
                if (mutableState.value.phase != Phase.LOCKED) {
                    mutableState.value = mutableState.value.copy(phase = Phase.TOO_LARGE)
                }
            } catch (_: Exception) {
                if (mutableState.value.phase != Phase.LOCKED) {
                    mutableState.value = mutableState.value.copy(phase = Phase.LOAD_FAILED)
                }
            } finally {
                loaded?.text?.fill('\u0000')
                if (operationJob?.isActive == false) operationJob = null
            }
        }
    }

    private fun readText(file: Path): LoadedText {
        if (file.isSolidExplorerPath) {
            return CryptomatorFileSystemProvider.openMountedReader(file).use { reader ->
                val size = reader.size()
                if (size > MAX_TEXT_BYTES) throw TextTooLargeException()
                val bytes = ByteArray(size.toInt())
                try {
                    var position = 0
                    while (position < bytes.size) {
                        val count = minOf(RemoteStore.MAX_RANGE_BYTES, bytes.size - position)
                        reader.readFully(position.toLong(), bytes, position, count)
                        position += count
                    }
                    LoadedText(decodeUtf8(bytes), null)
                } finally {
                    bytes.fill(0)
                }
            }
        }

        // Size metadata avoids downloading a large file just to reject it. Verify the returned
        // bytes too, because the backing object can change between the size check and the read.
        if (Files.size(file) > MAX_TEXT_BYTES) throw TextTooLargeException()
        val read = CryptomatorFileSystemProvider.readVaultFile(file)
        return try {
            if (read.bytes.size > MAX_TEXT_BYTES) throw TextTooLargeException()
            LoadedText(decodeUtf8(read.bytes), read.etag)
        } finally {
            read.close()
        }
    }

    private fun completeSave(
        snapshot: CharArray,
        committedEtag: String,
        closeAfterSave: Boolean
    ): Boolean {
        if (mutableState.value.phase == Phase.LOCKED || path == null) return false
        baseline?.fill('\u0000')
        baseline = snapshot
        etag = committedEtag
        val dirty = retainedDraft?.text?.contentEquals(snapshot) == false
        mutableState.value = mutableState.value.copy(
            phase = Phase.READY,
            dirty = dirty,
            message = if (closeAfterSave && !dirty) Message.SAVED_AND_CLOSE else Message.SAVED,
            messageId = ++nextMessageId
        )
        return true
    }

    private fun finishSave(message: Message) {
        if (mutableState.value.phase == Phase.LOCKED) return
        mutableState.value = mutableState.value.copy(
            phase = Phase.READY,
            dirty = true,
            message = message,
            messageId = ++nextMessageId
        )
    }

    private data class LoadedText(val text: CharArray, val etag: String?)

    private class TextTooLargeException : IOException()

    private fun decodeUtf8(bytes: ByteArray): CharArray {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val decoded = decoder.decode(ByteBuffer.wrap(bytes))
        return try {
            CharArray(decoded.remaining()).also { decoded.get(it) }
        } finally {
            if (decoded.hasArray()) decoded.array().fill('\u0000')
        }
    }

    private fun encodeUtf8(text: CharArray): ByteArray {
        val encoder = StandardCharsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val output = ByteBuffer.allocate(MAX_TEXT_BYTES + 1)
        try {
            var result = encoder.encode(CharBuffer.wrap(text), output, true)
            if (result.isError) result.throwException()
            if (result.isOverflow) throw TextTooLargeException()
            result = encoder.flush(output)
            if (result.isError) result.throwException()
            if (result.isOverflow || output.position() > MAX_TEXT_BYTES) {
                throw TextTooLargeException()
            }
            return ByteArray(output.position()).also { bytes ->
                output.flip()
                output.get(bytes)
            }
        } finally {
            output.array().fill(0)
        }
    }

    private fun CharSequence.copyChars(): CharArray = CharArray(length) { this[it] }

    private fun CharSequence.contentEquals(other: CharArray?): Boolean {
        if (other == null || length != other.size) return false
        for (index in indices) if (this[index] != other[index]) return false
        return true
    }

    private companion object {
        const val MAX_TEXT_BYTES = 1024 * 1024
    }
}
