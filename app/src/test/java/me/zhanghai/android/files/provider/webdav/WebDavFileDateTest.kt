/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.webdav

import android.app.Application
import java.time.Instant
import java8.nio.file.Files
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.loadFileItemMetadata
import me.zhanghai.android.files.filelist.FileSortOptions
import me.zhanghai.android.files.filelist.name
import me.zhanghai.android.files.provider.common.creationTimeOrNull
import me.zhanghai.android.files.provider.common.lastModifiedTimeOrNull
import me.zhanghai.android.files.sync.SyncDavTestServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class WebDavFileDateTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun directoryListingAndDirectLookupDistinguishMissingAndActualEpochTimes() {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            server.installDates(mapOf(
                "dated" to Dates("Thu, 20 Jul 2023 05:12:23 GMT"),
                "missing" to Dates(null),
                "invalid" to Dates("not a date"),
                "epoch" to Dates("Thu, 01 Jan 1970 00:00:00 GMT")
            ))
            val expected = mapOf(
                "dated" to FileTime.from(Instant.parse("2023-07-20T05:12:23Z")),
                "missing" to null,
                "invalid" to null,
                "epoch" to FileTime.from(Instant.EPOCH)
            )

            val children = Files.newDirectoryStream(server.rightPath).use { it.toList() }
            assertEquals(expected.keys, children.map { it.name }.toSet())
            children.forEach { child ->
                assertModifiedTime(expected.getValue(child.name), readAttributes(child))
            }
            assertEquals(listOf("1"), server.requests.map { it.depth })

            children.forEach { child ->
                assertModifiedTime(expected.getValue(child.name), readAttributes(child))
            }
            assertEquals(listOf("1", "0", "0", "0", "0"), server.requests.map { it.depth })
        }
    }

    @Test
    fun nextcloudCreationTimeDoesNotSubstituteForMissingModificationTime() {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            server.installDates(mapOf(
                "created" to Dates(null, "2021-06-07T08:09:10+09:00"),
                "unset-creation" to Dates(
                    "Thu, 20 Jul 2023 05:12:23 GMT", "1970-01-01T00:00:00+00:00"
                )
            ))

            val created = readAttributes(server.rightPath.resolve("created"))
            assertEquals(
                FileTime.from(Instant.parse("2021-06-06T23:09:10Z")), created.creationTimeOrNull
            )
            assertModifiedTime(null, created)
            val unsetCreation = readAttributes(server.rightPath.resolve("unset-creation"))
            assertNull(unsetCreation.creationTimeOrNull)
            assertModifiedTime(
                FileTime.from(Instant.parse("2023-07-20T05:12:23Z")), unsetCreation
            )
        }
    }

    @Test
    fun genericWebDavKeepsAnExplicitEpochCreationTime() {
        SyncDavTestServer().use { server ->
            server.installDates(mapOf(
                "epoch-creation" to Dates(
                    "Thu, 20 Jul 2023 05:12:23 GMT", "1970-01-01T00:00:00+00:00"
                )
            ))
            val attributes = readAttributes(server.rightPath.resolve("epoch-creation"))
            assertEquals(FileTime.from(Instant.EPOCH), attributes.creationTimeOrNull)
        }
    }

    @Test
    fun missingDatesSortLastInBothDirections() {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            server.installDates(mapOf(
                "alpha-undated" to Dates(null),
                "omega-epoch" to Dates("Thu, 01 Jan 1970 00:00:00 GMT"),
                "dated" to Dates("Thu, 20 Jul 2023 05:12:23 GMT")
            ))
            val children = Files.newDirectoryStream(server.rightPath).use { stream ->
                stream.map { it.loadFileItemMetadata().toSortFileItem() }
            }
            val ascending = FileSortOptions(
                FileSortOptions.By.LAST_MODIFIED, FileSortOptions.Order.ASCENDING, false
            )
            val descending = ascending.copy(order = FileSortOptions.Order.DESCENDING)

            assertEquals(
                listOf("omega-epoch", "dated", "alpha-undated"),
                children.sortedWith(ascending.createComparator()).map { it.name }
            )
            assertEquals(
                listOf("dated", "omega-epoch", "alpha-undated"),
                children.sortedWith(descending.createComparator()).map { it.name }
            )
        }
    }

    private fun readAttributes(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java)

    private fun assertModifiedTime(expected: FileTime?, attributes: BasicFileAttributes) {
        assertTrue(attributes.isDirectory)
        assertEquals(expected, attributes.lastModifiedTimeOrNull)
        assertEquals(expected ?: FileTime.from(Instant.EPOCH), attributes.lastModifiedTime())
    }

    private fun SyncDavTestServer.installDates(dates: Map<String, Dates>) {
        dates.keys.forEach { assertTrue(right.resolve(it).mkdir()) }
        val datesByHref = dates.mapKeys { (name) -> "$davRoot/right/$name/" }
        transformPropfindResponse = { _, body ->
            RESPONSE.replace(body.toString(Charsets.UTF_8)) { match ->
                val date = datesByHref[match.groupValues[1]]
                if (date == null) {
                    match.value
                } else {
                    val response = MODIFIED.replace(match.value, property("getlastmodified", date.modified))
                        .let { CREATED.replace(it, property("creationdate", date.created)) }
                    if (date.modified == null) {
                        response.replace(
                            "</d:response>", "<d:propstat><d:prop><d:getlastmodified/></d:prop>" +
                                "<d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>"
                        )
                    } else {
                        response
                    }
                }
            }.toByteArray(Charsets.UTF_8)
        }
    }

    private fun property(name: String, value: String?): String =
        value?.let { "<d:$name>$it</d:$name>" }.orEmpty()

    private data class Dates(val modified: String?, val created: String? = null)

    private companion object {
        val RESPONSE = Regex("<d:response><d:href>([^<]*)</d:href>.*?</d:response>")
        val MODIFIED = Regex("<d:getlastmodified>.*?</d:getlastmodified>")
        val CREATED = Regex("<d:creationdate>.*?</d:creationdate>")
    }
}
