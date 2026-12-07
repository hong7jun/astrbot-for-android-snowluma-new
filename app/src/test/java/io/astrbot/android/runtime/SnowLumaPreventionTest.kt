package io.astrbot.android.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class SnowLumaPreventionTest {
    @Test
    fun epipeLimiterPreservesOneTraceAndResetsOnNormalOutput() {
        val limiter = SnowLumaEpipeLimiter(maxLines = 8)
        assertEquals("normal startup", limiter.accept("normal startup"))
        assertEquals("Error: write EPIPE", limiter.accept("Error: write EPIPE"))
        repeat(7) { assertEquals("    at frame$it", limiter.accept("    at frame$it")) }
        assertEquals("[snowluma] repeated EPIPE output suppressed", limiter.accept("Error: write EPIPE"))
        assertNull(limiter.accept("    at frameAgain"))
        assertEquals("ordinary output", limiter.accept("ordinary output"))
        assertEquals("Error: write EPIPE", limiter.accept("Error: write EPIPE"))
    }

    @Test
    fun pipeGuardAssetsAreDeployedAndRequired() {
        assertTrue(SnowLumaRepository.ASSET_FILES.contains("pipe-guard.cjs"))
        val assets = File(repoRoot(), "app/src/main/assets/runtime/snowluma")
        assertTrue(File(assets, "pipe-guard.cjs").isFile)
        val start = File(assets, "start.sh").readText()
        assertTrue(start.contains("--require \"\$base/scripts/pipe-guard.cjs\" ./index.mjs"))
    }

    @Test
    fun pipeGuardSurvivesRealClosedStdoutPipe() {
        val node = findNode()
        assumeTrue("Node.js is not installed", node != null)
        val executable = requireNotNull(node)
        val guard = File(repoRoot(), "app/src/main/assets/runtime/snowluma/pipe-guard.cjs")
        assertTrue(guard.isFile)
        val script = """
            let count = 0;
            function tick() {
              process.stdout.write('Error: write EPIPE\n');
              process.stderr.write('Error: write EPIPE\n');
              if (++count < 40) setTimeout(tick, 5);
              else setTimeout(() => process.exit(0), 50);
            }
            tick();
        """.trimIndent()
        val process = ProcessBuilder(executable, "--require", guard.absolutePath, "-e", script)
            .redirectErrorStream(true)
            .start()
        process.outputStream.close()
        process.inputStream.close()
        assertTrue("guarded Node process did not exit", process.waitFor(10, TimeUnit.SECONDS))
        val exit = process.exitValue()
        if (exit != 0) process.destroyForcibly()
        assertEquals(0, exit)
        assertFalse(process.isAlive)
    }

    private fun findNode(): String? = listOf("node", "F:\\node\\node.exe").firstOrNull { executable ->
        runCatching {
            val probe = ProcessBuilder(executable, "--version").redirectErrorStream(true).start()
            probe.waitFor(5, TimeUnit.SECONDS) && probe.exitValue() == 0
        }.getOrDefault(false)
    }

    private fun repoRoot(): File {
        var current = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (!File(current, "gradlew.bat").isFile) current = current.parentFile ?: break
        return current
    }
}
