package me.zhanghai.android.files.filejob

import java.io.IOException
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class ArchiveExtractionPolicyTest {
    private val root get() = Paths.get("/extract")

    @Before fun setUp() {
        TestFileSystemProvider.install()
    }

    @Test fun rejectsEntryThatEscapesDestination() {
        assertThrows(IOException::class.java) {
            validateArchiveExtractionTarget(root, root.resolve("../outside/payload")) { false }
        }
    }

    @Test fun rejectsExistingLinkInsideDestination() {
        assertThrows(IOException::class.java) {
            validateArchiveExtractionTarget(root, root.resolve("pivot/payload")) {
                it == root.resolve("pivot")
            }
        }
    }

    @Test fun rejectsTargetThatIsItselfALink() {
        val target = root.resolve("payload")
        assertThrows(IOException::class.java) {
            validateArchiveExtractionTarget(root, target) { it == target }
        }
    }

    @Test fun acceptsSafeTarget() {
        validateArchiveExtractionTarget(root, root.resolve("folder/payload")) { false }
    }
}
