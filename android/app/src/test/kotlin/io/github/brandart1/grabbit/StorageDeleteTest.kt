package io.github.brandart1.grabbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StorageDeleteTest {
    private fun withDirs(block: (root: File, outside: File) -> Unit) {
        val base = Files.createTempDirectory("dl").toFile()
        try {
            block(File(base, "downloads").apply { mkdirs() }, File(base, "elsewhere").apply { mkdirs() })
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun deletesAnEntrysFilesAndItsEmptyFolder() = withDirs { root, outside ->
        val post = File(root, "t1").apply { mkdirs() }
        val a = File(post, "1.jpg").apply { writeText("a") }
        val b = File(post, "2.jpg").apply { writeText("b") }
        val other = File(File(root, "t2").apply { mkdirs() }, "v.mp4").apply { writeText("v") }
        val foreign = File(outside, "x.mp4").apply { writeText("x") }

        Storage.deleteFiles(root, listOf(a.path, b.path, foreign.path, File(root, "../elsewhere/x.mp4").path))

        assertFalse(post.exists())
        assertTrue(other.isFile)
        assertTrue(foreign.isFile)
        assertTrue(root.isDirectory)
    }

    @Test
    fun keepsAFolderThatStillHoldsOtherFiles() = withDirs { root, _ ->
        val dir = File(root, "t1").apply { mkdirs() }
        val a = File(dir, "a.mp4").apply { writeText("a") }
        val b = File(dir, "b.mp4").apply { writeText("b") }
        Storage.deleteFiles(root, listOf(a.path))
        assertFalse(a.exists())
        assertTrue(b.isFile)
    }

    @Test
    fun deleteAllSparesRunningDownloadsAndUsedBytesCounts() = withDirs { root, _ ->
        File(File(root, "done").apply { mkdirs() }, "v.mp4").writeText("12345")
        File(File(root, "running").apply { mkdirs() }, "v.part").writeText("123")
        assertEquals(8L, Storage.usedBytes(root))

        Storage.deleteAll(root) { it == "running" }

        assertFalse(File(root, "done").exists())
        assertTrue(File(root, "running/v.part").isFile)
        assertEquals(3L, Storage.usedBytes(root))
    }

    @Test
    fun filesOfListsEveryFileOfAPost() {
        val json = """[{"path":"/d/1.jpg","files":[{"path":"/d/1.jpg"},{"path":"/d/2.jpg"}]},{"path":"/d/v.mp4"}]"""
        assertEquals(listOf("/d/1.jpg", "/d/2.jpg"), HistoryJson.filesOf(json, "/d/1.jpg"))
        assertEquals(listOf("/d/v.mp4"), HistoryJson.filesOf(json, "/d/v.mp4"))
        assertEquals(listOf("/d/gone.mp4"), HistoryJson.filesOf(json, "/d/gone.mp4"))
    }
}
