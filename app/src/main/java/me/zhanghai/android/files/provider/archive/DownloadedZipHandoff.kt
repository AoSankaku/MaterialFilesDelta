/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive

import java.io.IOException
import java.io.InterruptedIOException
import java.nio.channels.ClosedByInterruptException
import java.util.ArrayList
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.StandardOpenOption
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.provider.archive.archiver.IncompleteZipArchive
import me.zhanghai.android.files.provider.common.newByteChannel

/** Maps supported browser-download suffixes to possible completed ZIP file names. */
internal object DownloadZipNames {
    private const val CRDOWNLOAD_SUFFIX = ".crdownload"
    private const val PART_SUFFIX = ".part"
    private const val ZIP_SUFFIX = ".zip"
    private const val FIREFOX_RANDOM_NAME_LENGTH = 8

    fun completedNames(name: String): List<String> {
        if (name.isEmpty() || name == "." || name == ".." ||
            name.any { it == '/' || it == '\\' || it == '\u0000' }
        ) {
            return emptyList()
        }

        if (name.endsWith(CRDOWNLOAD_SUFFIX, ignoreCase = true)) {
            val completedName = name.dropLast(CRDOWNLOAD_SUFFIX.length)
            return if (completedName.isZipName()) listOf(completedName) else emptyList()
        }
        if (!name.endsWith(PART_SUFFIX, ignoreCase = true)) return emptyList()

        val directName = name.dropLast(PART_SUFFIX.length)
        if (!directName.isZipName()) return emptyList()

        val names = ArrayList<String>(2)
        names += directName

        val firstDot = directName.indexOf('.')
        if (firstDot <= 0) return names
        val tokenStart = firstDot + 1
        val tokenEnd = directName.indexOf('.', tokenStart)
        if (tokenEnd - tokenStart != FIREFOX_RANDOM_NAME_LENGTH) return names
        if (!directName.substring(tokenStart, tokenEnd).all { it.isFirefoxTokenCharacter() }) {
            return names
        }
        val normalizedName = directName.removeRange(tokenStart, tokenEnd + 1)
        if (normalizedName.isZipName()) names += normalizedName
        return names
    }

    private fun String.isZipName(): Boolean = endsWith(ZIP_SUFFIX, ignoreCase = true)

    private fun Char.isFirefoxTokenCharacter(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_' || this == '-'
}

/** Identifies a downloaded ZIP by the provider's stable file key until it is renamed. */
internal class DownloadedZipHandoff private constructor(
    val source: Path,
    private val completedNames: List<String>,
    private val capturedFileKey: Any,
    private val capturedSize: Long
) {
    /** Returns the uniquely verified completed sibling, or null while its identity is unknown. */
    fun completedPath(): Path? {
        checkNotInterrupted()
        if (!isSourceAbsent()) return null

        val beforeProbe = findUniqueCandidate() ?: return null
        val candidate = beforeProbe.path
        val originalAttributes = beforeProbe.attributes
        if (!originalAttributes.isEligibleCandidate()) return null
        if (originalAttributes.fileKey() != capturedFileKey ||
            originalAttributes.size() < capturedSize
        ) {
            return null
        }

        val isComplete = try {
            candidate.newByteChannel(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use {
                IncompleteZipArchive.isComplete(it)
            }
        } catch (e: IOException) {
            throwIfInterrupted(e)
            return null
        } catch (_: SecurityException) {
            return null
        } catch (_: UnsupportedOperationException) {
            return null
        }
        if (!isComplete) return null

        val afterProbe = findUniqueCandidate() ?: return null
        if (afterProbe.path != candidate || !afterProbe.attributes.isEligibleCandidate()) return null

        val verifiedAttributes = afterProbe.attributes
        if (verifiedAttributes.fileKey() != originalAttributes.fileKey() ||
            verifiedAttributes.size() != originalAttributes.size() ||
            verifiedAttributes.size() < capturedSize
        ) {
            return null
        }
        if (!isSourceAbsent()) return null
        return candidate
    }

    private fun isSourceAbsent(): Boolean = when (readAttributes(source)) {
        is AttributeRead.Missing -> true
        else -> false
    }

    private fun findUniqueCandidate(): Candidate? {
        val candidates = ArrayList<Candidate>(1)
        for (name in completedNames) {
            val path = try {
                source.resolveSibling(name)
            } catch (_: IllegalArgumentException) {
                return null
            } catch (_: SecurityException) {
                return null
            } catch (_: UnsupportedOperationException) {
                return null
            }
            when (val result = readAttributes(path)) {
                is AttributeRead.Missing -> Unit
                is AttributeRead.Unknown -> return null
                is AttributeRead.Present -> {
                    val attributes = result.attributes
                    if (attributes.isRegularFile && !attributes.isSymbolicLink &&
                        attributes.fileKey() == capturedFileKey
                    ) {
                        candidates += Candidate(path, attributes)
                    }
                    if (candidates.size > 1) return null
                }
            }
        }
        return candidates.singleOrNull()
    }

    private data class Candidate(val path: Path, val attributes: BasicFileAttributes)

    private fun BasicFileAttributes.isEligibleCandidate(): Boolean =
        isRegularFile && !isSymbolicLink && fileKey() != null

    private sealed class AttributeRead {
        data class Present(val attributes: BasicFileAttributes) : AttributeRead()
        object Missing : AttributeRead()
        object Unknown : AttributeRead()
    }

    companion object {
        fun capture(source: Path): DownloadedZipHandoff? {
            checkNotInterrupted()
            val names = DownloadZipNames.completedNames(source.fileName?.toString() ?: return null)
            if (names.isEmpty()) return null
            val attributes = when (val result = readAttributes(source)) {
                is AttributeRead.Present -> result.attributes
                else -> return null
            }
            val fileKey = attributes.fileKey() ?: return null
            if (!attributes.isRegularFile || attributes.isSymbolicLink || attributes.size() < 0) {
                return null
            }
            return DownloadedZipHandoff(source, names, fileKey, attributes.size())
        }

        private fun readAttributes(path: Path): AttributeRead {
            return try {
                checkNotInterrupted()
                val attributes = Files.readAttributes(
                    path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
                )
                checkNotInterrupted()
                AttributeRead.Present(attributes)
            } catch (_: NoSuchFileException) {
                checkNotInterrupted()
                AttributeRead.Missing
            } catch (e: IOException) {
                throwIfInterrupted(e)
                AttributeRead.Unknown
            } catch (_: SecurityException) {
                AttributeRead.Unknown
            } catch (_: UnsupportedOperationException) {
                AttributeRead.Unknown
            }
        }

        private fun throwIfInterrupted(exception: IOException) {
            if (exception is InterruptedIOException || exception is ClosedByInterruptException) {
                throw exception
            }
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("Interrupted while checking downloaded ZIP handoff")
                    .also { it.initCause(exception) }
            }
        }

        private fun checkNotInterrupted() {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("Interrupted while checking downloaded ZIP handoff")
            }
        }
    }
}
