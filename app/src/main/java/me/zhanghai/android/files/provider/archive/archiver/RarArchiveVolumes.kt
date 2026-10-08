/*
 * Copyright (c) 2026 Material Files contributors.
 */

package me.zhanghai.android.files.provider.archive.archiver

import java.io.IOException
import java.io.InterruptedIOException
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.Path
import me.zhanghai.android.files.provider.common.newDirectoryStream

/** Resolves RAR volume names while keeping the paths returned by their file-system provider. */
internal object RarArchiveVolumes {
    enum class Scheme {
        PART,
        LEGACY
    }

    data class Name(
        val baseName: String,
        val scheme: Scheme,
        /** The first volume is 1 for the `partN.rar` scheme and 0 for the legacy scheme. */
        val number: Int
    )

    /** Parses `name.partN.rar`, `name.rar`, or a legacy `name.r00` through `name.z99`. */
    fun parseName(name: String): Name? {
        val partMatch = PART_NAME_REGEX.matchEntire(name)
        if (partMatch != null) {
            val number = partMatch.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
            return Name(partMatch.groupValues[1], Scheme.PART, number)
        }

        val rarBaseName = name.removeSuffixIgnoreCase(".rar")
        if (rarBaseName != null && rarBaseName.isNotEmpty()) {
            return Name(rarBaseName, Scheme.LEGACY, 0)
        }

        val legacyMatch = LEGACY_NAME_REGEX.matchEntire(name) ?: return null
        val baseName = legacyMatch.groupValues[1]
        val letter = legacyMatch.groupValues[2][0].lowercaseChar()
        val digits = legacyMatch.groupValues[3].toInt()
        val number = (letter - 'r') * 100 + digits + 1
        return Name(baseName, Scheme.LEGACY, number)
    }

    /** Resolves names in volume order and reports missing or ambiguous volumes. */
    @Throws(IOException::class)
    fun resolveNames(selectedName: String, siblingNames: Iterable<String>): List<String> {
        val selected = parseName(selectedName) ?: return listOf(selectedName)
        val names = siblingNames.toMutableList()
        if (names.none { it.equals(selectedName, ignoreCase = true) }) {
            names += selectedName
        }
        val volumesByNumber = mutableMapOf<Int, MutableList<String>>()
        for (name in names) {
            val parsed = parseName(name) ?: continue
            if (parsed.scheme != selected.scheme ||
                !parsed.baseName.equals(selected.baseName, ignoreCase = true)) {
                continue
            }
            volumesByNumber.getOrPut(parsed.number) { mutableListOf() } += name
        }

        for ((number, volumes) in volumesByNumber) {
            if (volumes.size > 1) {
                throw IOException(
                    "Ambiguous RAR volumes for volume $number: ${volumes.joinToString()}"
                )
            }
        }

        val firstNumber = if (selected.scheme == Scheme.PART) 1 else 0
        val lastNumber = volumesByNumber.keys.maxOrNull() ?: selected.number
        for (number in firstNumber..lastNumber) {
            if (number !in volumesByNumber) {
                val expectedName = when (selected.scheme) {
                    Scheme.PART -> "${selected.baseName}.part$number.rar"
                    Scheme.LEGACY -> legacyVolumeName(selected.baseName, number)
                }
                throw IOException("Missing RAR volume $expectedName")
            }
        }
        return (firstNumber..lastNumber).map { volumesByNumber.getValue(it).single() }
    }

    /** Lists siblings only for RAR naming schemes; an unlistable single legacy `.rar` is valid. */
    @Throws(IOException::class)
    fun resolve(file: Path): List<Path> {
        val selectedName = file.fileName?.toString() ?: return listOf(file)
        val selected = parseName(selectedName) ?: return listOf(file)
        val parent = file.parent ?: file.fileSystem.getPath(".")
        val siblings = try {
            parent.newDirectoryStream().use { stream ->
                try {
                    stream.toList()
                } catch (e: DirectoryIteratorException) {
                    throw e.cause as? IOException ?: IOException(
                        "Failed to list RAR volumes beside $file", e
                    )
                }
            }
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: IOException) {
            if (selected.isFirstVolume) {
                return listOf(file)
            }
            throw e
        } catch (e: Exception) {
            if (selected.isFirstVolume) {
                return listOf(file)
            }
            throw IOException("Failed to list RAR volumes beside $file", e)
        }
        val siblingNames = siblings.mapNotNull { it.fileName?.toString() }
        val orderedNames = resolveNames(selectedName, siblingNames)
        val pathsByName = siblings.mapNotNull { path ->
            path.fileName?.toString()?.let { it to path }
        }.toMap()
        return orderedNames.map { name -> pathsByName[name] ?: file.resolveSibling(name) }
    }

    private fun legacyVolumeName(baseName: String, number: Int): String = when (number) {
        0 -> "$baseName.rar"
        else -> {
            val zeroBased = number - 1
            val letter = 'r' + zeroBased / 100
            val digits = zeroBased % 100
            "$baseName.${letter}${digits.toString().padStart(2, '0')}"
        }
    }

    private val Name.isFirstVolume: Boolean
        get() = when (scheme) {
            Scheme.PART -> number == 1
            Scheme.LEGACY -> number == 0
        }

    private fun String.removeSuffixIgnoreCase(suffix: String): String? =
        if (endsWith(suffix, ignoreCase = true)) dropLast(suffix.length) else null

    private val PART_NAME_REGEX = Regex("^(.+)\\.part([0-9]+)\\.rar$", RegexOption.IGNORE_CASE)
    private val LEGACY_NAME_REGEX = Regex("^(.+)\\.([r-z])([0-9]{2})$", RegexOption.IGNORE_CASE)
}
