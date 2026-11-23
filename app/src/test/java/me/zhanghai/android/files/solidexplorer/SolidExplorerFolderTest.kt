package me.zhanghai.android.files.solidexplorer

import java.io.IOException
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SolidExplorerFolderTest {
    @Test
    fun opensSolidExplorerSampleUsingTheFileIv() {
        val tree = sample()
        SolidExplorerFolder.unlock(tree, "test".toCharArray()).use { folder ->
            val entry = folder.list().single()
            assertEquals("test.txt", entry.name)
            assertEquals("testtesttest", folder.readFile(entry, 12).toString(Charsets.UTF_8))
            assertThrows(IOException::class.java) { folder.readFile(entry, 11) }
            folder.openReader(entry).use { reader ->
                assertEquals(12L, reader.size())
                assertEquals("testtesttest", String(ByteArray(12).also {
                    reader.readFully(0, it, 0, it.size)
                }, Charsets.UTF_8))
            }
        }
        assertTrue(tree.closed)
    }

    @Test
    fun wrongPasswordAndMissingMetadataDoNotUnlock() {
        for ((tree, password) in listOf(sample() to "wrong", sample(includeKey = false) to "test")) {
            assertThrows(IOException::class.java) { SolidExplorerFolder.unlock(tree, password.toCharArray()) }
            assertTrue(tree.closed)
        }
    }

    @Test
    fun rejectsChangedHeaderAndRevokesOpenReadersOnLock() {
        val tree = sample()
        SolidExplorerFolder.unlock(tree, "test".toCharArray()).use { folder ->
            val entry = folder.list().single()
            val reader = folder.openReader(entry)
            tree.files.getValue(FILE_NAME)[35] = 0
            assertThrows(IOException::class.java) { folder.openReader(entry) }
            folder.close()
            assertThrows(IOException::class.java) { reader.readFully(0, ByteArray(1), 0, 1) }
            reader.close()
        }
    }

    @Test
    fun opensLegacyFoldersAndReadsUnalignedRangesAcrossCounterCarry() {
        val nested = "tf4sfvBZ"
        val file = "u9oOfvps4gplrkmBNQ"
        val tree = MemoryTree(
            mapOf(
                ROOT to listOf(document("cybO4Q"), document(nested, directory = true), document("c2OE_RWja9Ce")),
                nested to listOf(document(file))
            ),
            mapOf(
                "cybO4Q" to hex("007faabbccddeeff1234567890fedcbaaf02bbccddee884422113300ff12ff10594755af"),
                file to hex(
                    "007faabbccddeeff1234567890fedcba06050403020100fffefdfcfbfffffffff1839e4b" +
                    "81e1055c7badf2b04449061157aa756d08c67f9e84da629b939bd5d809d5f673f3464b6e421497e4fd2cff8f5" +
                    "b9fa09dc36104ca880d7fd147d649c309868c3d171774d2c831d422c03a60d4c31a516b3beff5e80cdb8da50" +
                    "d00c32e542007958fcd97b2e13b150cd280bc34cd925e4085b5452fbbe725d78a1b8d3c158ab58470e06d013f4683"
                )
            )
        )
        SolidExplorerFolder.unlock(tree, "vault".toCharArray()).use { folder ->
            val directory = folder.list().single()
            assertEquals("資料", directory.name)
            val entry = folder.list(directory).single()
            assertEquals("日本語.txt", entry.name)
            folder.openReader(entry).use { reader ->
                val plaintext = "the quick brown fox jumps over the lazy dog. ".repeat(3)
                assertEquals(plaintext.length.toLong(), reader.size())
                val range = ByteArray(45)
                reader.readFully(19, range, 2, 41)
                assertEquals(plaintext.substring(19, 60), String(range, 2, 41, Charsets.UTF_8))
            }
        }
    }

    private class MemoryTree(
        private val documents: Map<String, List<LocalStore.Document>>,
        val files: Map<String, ByteArray>
    ) : LocalStore.DocumentTree {
        var closed = false
            private set

        override fun rootId() = ROOT
        override fun children(id: String) = documents.getValue(id)
        override fun read(id: String) = files.getValue(id).inputStream()
        override fun write(id: String, ciphertext: ByteArray) = error("Read-only")
        override fun create(parentId: String, name: String, directory: Boolean) = error("Read-only")
        override fun rename(id: String, newName: String) = error("Read-only")
        override fun delete(id: String) = error("Read-only")

        override fun openReader(id: String): RemoteStore.Reader {
            val bytes = files.getValue(id)
            return object : RemoteStore.Reader {
                override fun size() = bytes.size.toLong()
                override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
                    RemoteStore.checkRange(size(), position, destination, offset, length)
                    bytes.copyInto(destination, offset, position.toInt(), position.toInt() + length)
                }
                override fun close() = Unit
            }
        }

        override fun close() {
            closed = true
        }
    }

    companion object {
        private const val ROOT = "folder"
        private const val KEY_NAME = "cH09dxvNAvxFA47kTOJyGG8nloU"
        private const val FILE_NAME = "uPM9LnKIYqUNZDwhrQZl53NBOQ_2Na6w"

        private fun sample(includeKey: Boolean = true): MemoryTree {
            val files = mutableMapOf(
                FILE_NAME to hex(
                    "b6f7da809b5e8c331cbe4cc2c02584995de64e2513a197a6ef857053502e08f51ab44d28558b3a2a8ac59f9f37836365"
                )
            )
            if (includeKey) {
                files[KEY_NAME] = hex("b6f7da809b5e8c331cbe4cc2c0258499647558088413189c912dd76764044f076dd65415")
            }
            return MemoryTree(mapOf(ROOT to files.keys.map { document(it) }), files)
        }

        private fun document(name: String, directory: Boolean = false) = LocalStore.Document(name, name, directory)

        private fun hex(value: String) =
            ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
