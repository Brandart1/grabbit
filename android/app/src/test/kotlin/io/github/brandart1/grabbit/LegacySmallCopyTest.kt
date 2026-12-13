package io.github.brandart1.grabbit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LegacySmallCopyTest {
    @Test
    fun removesOnlyTheOldSmallCopyFiles() {
        val root = Files.createTempDirectory("dl").toFile()
        try {
            val task = File(root, "task1").apply { mkdirs() }
            val original = File(task, "Video_abc.mp4").apply { writeText("v") }
            val small = File(task, "Video_abc_small.mp4").apply { writeText("s") }
            val part = File(task, "Video_abc_small.part.mp4").apply { writeText("p") }
            val work = File(root, "small-task2").apply { mkdirs() }
            File(work, "x.mp4").writeText("x")
            val other = File(root, "task3").apply { mkdirs() }
            val keep = File(other, "Some_small_thing.mp4").apply { writeText("k") }

            Storage.deleteLegacySmallCopies(root)

            assertTrue(original.isFile)
            assertTrue(keep.isFile)
            assertFalse(small.exists())
            assertFalse(part.exists())
            assertFalse(work.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
