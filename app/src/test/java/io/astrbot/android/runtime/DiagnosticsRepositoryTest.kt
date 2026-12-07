package io.astrbot.android.runtime

import android.app.Application
import io.astrbot.android.AppText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DiagnosticsRepositoryTest {
    private lateinit var context: Application

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        AppText.initialize(context)
    }

    @Test
    fun reportHasRuntimeTimestampsSummariesAndPrivacySafeGuestEnvironment() {
        val rootfs = File(context.filesDir, "runtime-data/ubuntu")
        val machineId = "machine-id-${System.nanoTime()}"
        File(rootfs, "etc").mkdirs()
        File(rootfs, "var/lib/dbus").mkdirs()
        File(rootfs, "etc/machine-id").writeText("$machineId\n")
        File(rootfs, "var/lib/dbus/machine-id").writeText(machineId)
        val qq = File(context.filesDir, "manager/extensions/desktop/qq-home/.config/QQ")
        File(qq, "versions").mkdirs()
        File(qq, "versions/setting.json").writeText(
            """{"launchCount":7,"launcher":{"retryCount":2},"version":"private-version"}""")
        File(qq, "123456/nt_data/Log/log").mkdirs()
        File(qq, "123456/nt_data/Log/log/archive.qqxlog").writeText("binary")
        File(qq, "not-a-log/archive.qqxlog").apply { parentFile?.mkdirs() }.writeText("must not inventory")
        File(context.filesDir, "manager/extensions/desktop/qq-runtime").mkdirs()
        File(context.filesDir, "manager/extensions/desktop/qq-runtime/runtime.bin").writeText("metadata-only")

        val oldDesktop = DesktopStore.state.value
        val oldSnowLuma = SnowLumaStore.state.value
        DesktopStore.state.value = oldDesktop.copy(error = "token=desktop-secret")
        SnowLumaStore.state.value = oldSnowLuma.copy(error = "password=snowluma-secret")
        try {
            val report = DiagnosticsRepository(context).report(ManagerState())
            assertNotNull(Instant.parse(report.getString("createdAtIso")))
            assertEquals(TimeZone.getDefault().id, report.getString("timeZone"))
            assertTrue(report.getJSONObject("desktop").has("running"))
            assertTrue(report.getJSONObject("desktop").has("qqRunning"))
            assertTrue(report.getJSONObject("desktop").has("webUiReady"))
            assertTrue(report.getJSONObject("snowluma").has("active"))
            assertTrue(report.getJSONObject("snowluma").has("ready"))
            assertFalse(report.toString().contains("desktop-secret"))
            assertFalse(report.toString().contains("snowluma-secret"))

            val guest = report.getJSONObject("guestEnvironment")
            val expected = MessageDigest.getInstance("SHA-256").digest(machineId.toByteArray())
                .joinToString("") { "%02x".format(it) }
            assertEquals(expected, guest.getString("machineIdSha256"))
            assertEquals(expected, guest.getString("dbusMachineIdSha256"))
            assertEquals(7, guest.getJSONObject("qqLauncherCounts").getLong("launchCount"))
            assertEquals(2, guest.getJSONObject("qqLauncherCounts").getLong("launcher.retryCount"))
            assertEquals(1, guest.getJSONObject("inventory").getJSONObject("qqRuntime").getInt("count"))
            assertEquals(1, guest.getJSONObject("inventory").getJSONObject("qqArchiveLogs").getInt("count"))
            assertTrue(report.getJSONObject("scope").getBoolean("machineIdsHashed"))
            assertTrue(report.getJSONObject("scope").getBoolean("guestInventoryMetadataOnly"))
            assertFalse(report.toString().contains(machineId))
            assertFalse(report.toString().contains("private-version"))
        } finally {
            DesktopStore.state.value = oldDesktop
            SnowLumaStore.state.value = oldSnowLuma
        }
    }

    @Test
    fun supplementalLogsAreNamedBoundedAndRedacted() {
        val manager = File(context.filesDir, "manager")
        val snowLuma = File(manager, "extensions/snowluma/program/logs").apply { mkdirs() }
        val qq = File(manager, "extensions/desktop/qq-home/.config/QQ/log").apply { mkdirs() }
        File(snowLuma, "snowluma-current.log").writeText(
            "useful snowluma line\ninitial credentials: user=admin password=0123456789abcdef\n")
        File(qq, "app_launcher-current.log").writeText("useful launcher line\npassword=launcher-secret\n")
        File(qq, "updater.log").writeText("useful updater line\ntoken=updater-secret\n")
        File(qq, "login.db").writeText("must not export")
        File(qq, "archive.qqxlog").writeText("binary")

        val cache = File(context.cacheDir, "diagnostics-test").apply { mkdirs() }
        val logs = DiagnosticsRepository(context).supplementalLogs(cache).associateBy { it.source }
        assertEquals(setOf("SNOWLUMA_PROGRAM", "QQ_LAUNCHER", "QQ_UPDATER"), logs.keys)
        assertEquals("logs/snowluma-program.log", logs.getValue("SNOWLUMA_PROGRAM").entry)
        assertEquals("logs/qq-launcher.log", logs.getValue("QQ_LAUNCHER").entry)
        assertEquals("logs/qq-updater.log", logs.getValue("QQ_UPDATER").entry)
        assertTrue(logs.values.all { it.status == "collected" })
        val exported = logs.values.joinToString("\n") { it.file.readText() }
        assertTrue(exported.contains("useful snowluma line"))
        assertTrue(exported.contains("useful launcher line"))
        assertTrue(exported.contains("useful updater line"))
        assertFalse(exported.contains("0123456789abcdef"))
        assertFalse(exported.contains("launcher-secret"))
        assertFalse(exported.contains("updater-secret"))
        assertFalse(File(cache, "logs/login.db").exists())
        assertFalse(File(cache, "logs/archive.qqxlog").exists())
        assertTrue(logs.values.all { it.file.length() <= 512 * 1024 })
    }

    @Test
    fun redactedTailKeepsNewestBoundedContent() {
        val source = File(context.cacheDir, "large-source.log")
        source.writeText("old password=old-secret\n" + "x".repeat(4096) + "\nnewest token=new-secret\n")
        val target = File(context.cacheDir, "tail.log")
        assertTrue(exportRedactedTail(source, target, 512))
        val text = target.readText()
        assertTrue(target.length() <= 512)
        assertTrue(text.contains("newest"))
        assertFalse(text.contains("new-secret"))
    }
}
