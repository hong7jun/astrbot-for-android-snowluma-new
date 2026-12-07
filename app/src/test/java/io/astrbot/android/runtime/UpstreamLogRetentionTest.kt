package io.astrbot.android.runtime

import io.astrbot.android.core.ServiceId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

class UpstreamLogRetentionTest {
    @get:Rule val temporary = TemporaryFolder()

    private class TestPlatform(var open: Set<Pair<Long, Long>> = emptySet()) : RetentionPlatform {
        override fun candidate(path: Path): RetentionCandidate? {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) return null
            val modified = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis()
            return RetentionCandidate(path.toAbsolutePath().normalize(), Files.size(path), modified, 1,
                path.fileName.toString().hashCode().toLong())
        }

        override fun openFiles(roots: List<Path>): Set<Pair<Long, Long>> = open

        override fun delete(path: Path) {
            Files.delete(path)
        }
    }

    @Test
    fun prunesSnowLumaAndStandaloneQqLogs() {
        val filesDir = temporary.newFolder("files")
        val snowLuma = FileTree(filesDir, "manager/extensions/snowluma/program/logs")
        repeat(4) { snowLuma.write("snowluma-$it.log", index = it) }
        val snow = UpstreamLogRetention(filesDir, maxBytes = 2, maxFiles = 2, platform = TestPlatform())
        assertEquals(2, snow.enforce(emptySet()).deletedFiles)
        assertEquals(2, snowLuma.files().size)

        val qq = FileTree(filesDir, "manager/extensions/desktop/qq-home/.config/QQ/123456/nt_data/Log/log")
        repeat(4) { qq.write("archive-$it.qqxlog", index = it) }
        val standalone = UpstreamLogRetention(filesDir, maxBytes = 2, maxFiles = 2, platform = TestPlatform())
        assertEquals(2, standalone.enforce(emptySet()).deletedFiles)
        assertEquals(2, qq.files().size)
    }

    @Test
    fun activeProcessesKeepRecentlyWrittenLogs() {
        val filesDir = temporary.newFolder("files-active")
        val now = System.currentTimeMillis()
        val snowLuma = FileTree(filesDir, "manager/extensions/snowluma/program/logs")
        repeat(3) { snowLuma.write("snowluma-$it.log", now - 60_000, it) }
        val snow = UpstreamLogRetention(filesDir, maxBytes = 1, maxFiles = 1, platform = TestPlatform())
        val snowResult = snow.enforce(emptySet(), now, snowLumaActive = true)
        assertEquals(0, snowResult.deletedFiles)
        assertEquals(1, snowResult.deferredGroups)

        val qqFilesDir = temporary.newFolder("files-active-qq")
        val qq = FileTree(qqFilesDir, "manager/extensions/desktop/qq-home/.config/QQ/123456/nt_data/Log/log")
        repeat(3) { qq.write("archive-$it.qqxlog", now - 60_000, it) }
        val standalone = UpstreamLogRetention(qqFilesDir, maxBytes = 1, maxFiles = 1, platform = TestPlatform())
        val qqResult = standalone.enforce(emptySet<ServiceId>(), now, standaloneQqActive = true)
        assertEquals(0, qqResult.deletedFiles)
        assertEquals(1, qqResult.deferredGroups)
    }

    @Test
    fun openFileIdentityIsNeverPruned() {
        val filesDir = temporary.newFolder("files-open")
        val snowLuma = FileTree(filesDir, "manager/extensions/snowluma/program/logs")
        val oldest = snowLuma.write("snowluma-old.log", index = 0)
        snowLuma.write("snowluma-new.log", index = 1)
        val identity = 1L to oldest.name.hashCode().toLong()
        val retention = UpstreamLogRetention(filesDir, maxBytes = 1, maxFiles = 1,
            platform = TestPlatform(setOf(identity)))
        assertEquals(1, retention.enforce(emptySet()).deletedFiles)
        assertTrue(oldest.isFile)
    }

    @Test
    fun symbolicLinkRootsAreNeverFollowed() {
        val filesDir = temporary.newFolder("files-link")
        val outside = temporary.newFolder("outside")
        repeat(3) { File(outside, "snowluma-$it.log").writeText("x") }
        val logs = filesDir.toPath().resolve("manager/extensions/snowluma/program/logs")
        Files.createDirectories(logs.parent)
        try {
            Files.createSymbolicLink(logs, outside.toPath())
        } catch (failure: Exception) {
            assumeNoException("symbolic links are unavailable", failure)
        }
        val retention = UpstreamLogRetention(filesDir, maxBytes = 1, maxFiles = 1, platform = TestPlatform())
        assertEquals(0, retention.enforce(emptySet()).deletedFiles)
        assertEquals(3, outside.listFiles().orEmpty().size)
    }

    private class FileTree(private val root: java.io.File, private val relative: String) {
        fun write(name: String, modified: Long = System.currentTimeMillis(), index: Int = 0): java.io.File {
            val directory = java.io.File(root, relative).apply { mkdirs() }
            return java.io.File(directory, name).apply {
                writeText("x")
                setLastModified(modified + index)
            }
        }

        fun files(): List<java.io.File> = java.io.File(root, relative).listFiles().orEmpty().toList()
    }
}
