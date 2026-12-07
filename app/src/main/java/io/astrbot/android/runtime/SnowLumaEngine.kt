package io.astrbot.android.runtime

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.util.AtomicFile
import io.astrbot.android.AppText
import io.astrbot.android.R
import io.astrbot.android.checkLocalized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class SnowLumaState(
    val installed: Boolean = false, val version: String? = null, val licenseAccepted: Boolean = false,
    val desired: Boolean = false, val active: Boolean = false, val ready: Boolean = false,
    val busy: Boolean = false, val error: String? = null,
    val stage: String? = null, val step: Int = 0, val downloaded: Long = 0, val total: Long = 0,
)
object SnowLumaStore { val state = MutableStateFlow(SnowLumaState()) }

/** Official SnowLuma distribution only: fetched on request from the pinned upstream release. */
class SnowLumaRepository(private val context: Context) {
    val directory = File(context.filesDir, "manager/extensions/snowluma")
    private val preferences = context.getSharedPreferences("manager", Context.MODE_PRIVATE)
    private val source by lazy { context.assets.open("runtime/snowluma/sources.json").bufferedReader().use { JSONObject(it.readText()) } }
    private val program get() = File(directory, "program")
    private val webui get() = source.getJSONObject("webui")
    val version: String get() = source.getString("version")
    val webUiPort: Int get() = webui.getInt("port")
    val webUiUrl: String get() = "http://${webui.getString("host")}:$webUiPort"
    private val assetSha256: String get() = source.getJSONObject("asset").getString("sha256")

    fun desired() = preferences.getBoolean("desired_snowluma", false)
    fun setDesired(value: Boolean) { check(preferences.edit().putBoolean("desired_snowluma", value).commit()) }
    fun preferred() = preferences.getBoolean("snowluma_preferred", false)
    fun setPreferred(value: Boolean) { check(preferences.edit().putBoolean("snowluma_preferred", value).commit()) }
    fun licenseAccepted() = preferences.getBoolean("snowluma_license_accepted", false)
    fun setLicenseAccepted() { check(preferences.edit().putBoolean("snowluma_license_accepted", true).commit()) }

    fun refresh() {
        val marker = runCatching { DurableFiles.read(File(directory, "installed.json")) }.getOrNull()
        val markerSha = marker?.optString("archiveSHA256").orEmpty()
        val archiveAccepted = markerSha == assetSha256 ||
            (marker?.optBoolean("customOffline", false) == true && markerSha.isNotBlank())
        // Program paths are guest paths; check them through the manager's host directory.
        SnowLumaStore.state.update { it.copy(
            installed = marker?.optInt("schemaVersion") == 1 && archiveAccepted &&
                File(program, "node").isFile && File(program, "index.mjs").isFile &&
                File(program, "native/snowluma-linux-arm64.so").isFile,
            version = marker?.optString("version"), licenseAccepted = licenseAccepted(), desired = desired()) }
    }

    fun prepareAssets() {
        val scripts = File(directory, "scripts").apply { mkdirs() }
        for (name in ASSET_FILES) {
            context.assets.open("runtime/snowluma/$name").use { input -> File(scripts, name).outputStream().use { input.copyTo(it) } }
        }
    }

    companion object {
        internal val ASSET_FILES = listOf("install.py", "start.sh", "sources.json", "password.py", "pipe-guard.cjs")
    }

    private val passwordFile get() = File(context.filesDir, "persistent/manager/snowluma-initial-password")

    fun credential(): String? = runCatching {
        passwordFile.takeIf { it.isFile && it.length() <= 4096 }
            ?.readText(Charsets.UTF_8)?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    fun generatePassword(): String = "Star!" + ByteArray(12).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    fun isStrongPassword(value: String): Boolean = value.length >= 10 && value.none { it.isWhitespace() } &&
        value.any { it.isLowerCase() } && value.any { it.isUpperCase() } && value.any { !it.isLetterOrDigit() }

    /** Writes SnowLuma's scrypt state directly; call only while the runtime is stopped. */
    suspend fun setPassword(value: String) = withContext(Dispatchers.IO) {
        checkLocalized(SnowLumaStore.state.value.installed) { AppText.get(R.string.snowluma_install_first) }
        checkLocalized(isStrongPassword(value)) { AppText.get(R.string.snowluma_password_weak) }
        prepareAssets()
        val result = BootstrapRuntime(context).execute("/usr/bin/python3",
            "/manager/extensions/snowluma/scripts/password.py", value, timeoutSeconds = 60)
        RuntimeStore.log(context, LogCategory.SNOWLUMA).append(result.output.trim().take(2000))
        checkLocalized(result.exitCode == 0) { AppText.get(R.string.snowluma_password_failed) }
        rememberCredential(value)
    }

    fun rememberCredential(value: String) {
        passwordFile.parentFile?.mkdirs()
        val atomic = AtomicFile(passwordFile)
        val output = atomic.startWrite()
        try {
            output.write(value.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (failure: Throwable) {
            atomic.failWrite(output)
            throw failure
        }
        Os.chmod(passwordFile.path, 384)
        DurableFiles.sync(passwordFile.parentFile!!)
    }

    suspend fun install(progress: (String) -> Unit) = withContext(Dispatchers.IO) {
        val runtime = BootstrapRuntime(context)
        checkLocalized(runtime.abi == "arm64-v8a") { AppText.get(R.string.snowluma_arm64) }
        checkLocalized(File(runtime.rootfs, ".astrbot-bootstrap.json").isFile) { AppText.get(R.string.ui_initialize_the_ubuntu_runtime_first) }
        checkLocalized(DesktopRepository(context).configuration().installed) { AppText.get(R.string.snowluma_desktop_required) }
        checkLocalized(context.filesDir.usableSpace >= 768L * 1024 * 1024) { AppText.get(R.string.snowluma_space) }
        prepareAssets()
        SnowLumaStore.state.update { it.copy(stage = "download", step = 1, downloaded = 0, total = 0) }
        progress(AppText.get(R.string.snowluma_downloading))
        val tail = java.util.concurrent.ConcurrentLinkedDeque<String>()
        val exitCode = coroutineScope {
            val process = runtime.processBuilder("/usr/bin/python3", "-u",
                "/manager/extensions/snowluma/scripts/install.py", "install").start()
            val reader = launch(Dispatchers.IO) { process.inputStream.bufferedReader().useLines { lines -> lines.forEach { line ->
                RuntimeStore.log(context, LogCategory.SNOWLUMA).append(line)
                if (!line.startsWith("ASTRBOT_SNOWLUMA ") && line.isNotBlank()) {
                    tail.addLast(line.trim())
                    while (tail.size > 8) tail.pollFirst()
                }
                if (line.startsWith("ASTRBOT_SNOWLUMA ")) runCatching {
                    val value = JSONObject(line.removePrefix("ASTRBOT_SNOWLUMA "))
                    val stage = value.optString("stage")
                    SnowLumaStore.state.update { it.copy(stage = stage, step = value.optInt("step"),
                        downloaded = if (stage == "download") value.optLong("downloaded") else it.downloaded,
                        total = if (stage == "download") value.optLong("total") else it.total) }
                    progress(AppText.get(when (stage) {
                        "download" -> R.string.snowluma_downloading; "verify" -> R.string.snowluma_verifying
                        "extract" -> R.string.snowluma_extracting; "configure" -> R.string.snowluma_configuring
                        "verify_program" -> R.string.snowluma_checking; else -> R.string.snowluma_finishing
                    }))
                }
            } } }
            try {
                withTimeout(30 * 60_000L) { while (process.isAlive) delay(250); reader.join() }
                process.exitValue()
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (process.isAlive) { process.destroy(); if (!process.waitFor(8, TimeUnit.SECONDS)) process.destroyForcibly() }
                    runCatching { process.inputStream.close() }; reader.cancelAndJoin()
                }
            }
        }
        checkLocalized(exitCode == 0) {
            // Keep the installer's last lines visible so network and environment failures are diagnosable.
            val detail = tail.joinToString(" ").replace(Regex("\\s+"), " ").trim().take(300)
            AppText.get(R.string.snowluma_failed) + if (detail.isEmpty()) "" else " $detail"
        }
        refresh()
        checkLocalized(SnowLumaStore.state.value.installed) { AppText.get(R.string.snowluma_failed) }
    }

    suspend fun uninstall() = withContext(Dispatchers.IO) {
        val runtime = BootstrapRuntime(context)
        setDesired(false)
        if (runtime.abi == "arm64-v8a" && File(runtime.rootfs, ".astrbot-bootstrap.json").isFile) {
            prepareAssets()
            val result = runtime.execute("/usr/bin/python3",
                "/manager/extensions/snowluma/scripts/install.py", "uninstall", timeoutSeconds = 180)
            RuntimeStore.log(context, LogCategory.SNOWLUMA).append(result.output.trim().take(8192))
            checkLocalized(result.exitCode == 0) { AppText.get(R.string.snowluma_failed) }
        } else {
            for (name in listOf("program", "program.new", "program.old", "installed.json", "package.tar.gz", "package.tar.part")) {
                DurableFiles.delete(File(directory, name))
            }
        }
        passwordFile.delete()
        refresh()
    }
}

/** Keeps one EPIPE stack trace but suppresses a continuous Node write-error storm. */
internal class SnowLumaEpipeLimiter(private val maxLines: Int = 64) {
    private var epipeRun = false
    private var emitted = 0
    private var summarized = false

    init { require(maxLines >= 8) }

    fun accept(line: String): String? {
        val trimmed = line.trim()
        val epipe = trimmed.length <= 200 && trimmed.contains("Error: write EPIPE")
        val detail = epipeRun && (trimmed.startsWith("at ") || trimmed.isEmpty() ||
            trimmed.startsWith("code: 'EPIPE'") || trimmed.startsWith("errno:") ||
            trimmed.startsWith("path:") || trimmed.startsWith("syscall: 'write'") ||
            trimmed == "{" || trimmed == "}")
        if (!epipe && !detail) {
            epipeRun = false
            emitted = 0
            summarized = false
            return line
        }
        if (!epipeRun) {
            epipeRun = true
            emitted = 0
            summarized = false
        }
        if (emitted < maxLines) {
            emitted++
            return line
        }
        if (!summarized) {
            summarized = true
            return "[snowluma] repeated EPIPE output suppressed"
        }
        return null
    }
}

/** The foreground runtime service owns this process tree; closing its page keeps it running. */
class SnowLumaEngine(private val context: Context, private val scope: CoroutineScope) {
    private data class Owned(
        val process: Process,
        val startedAt: Long,
        val exitLogged: AtomicBoolean = AtomicBoolean(false),
    )

    private val repository = SnowLumaRepository(context)
    private val runtime = BootstrapRuntime(context)
    private val client = OkHttpClient.Builder().connectTimeout(1, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.SECONDS).followRedirects(false).build()
    private val lifecycle = Mutex()
    private val startAbortReason = AtomicReference<String?>()
    @Volatile
    private var process: Owned? = null
    private var output: Job? = null
    private var monitor: Job? = null

    suspend fun start() = withContext(Dispatchers.IO) { lifecycle.withLock { startLocked() } }

    private suspend fun startLocked() {
        startAbortReason.set(null)
        if (process?.process?.isAlive == true && SnowLumaStore.state.value.ready) return
        if (process != null) stopLocked("start-replace")
        try {
            repository.refresh()
            checkLocalized(SnowLumaStore.state.value.installed) { AppText.get(R.string.snowluma_install_first) }
            checkLocalized(repository.licenseAccepted()) { AppText.get(R.string.snowluma_license_required) }
            checkLocalized(DesktopStore.state.value.qqRunning) { AppText.get(R.string.snowluma_qq_required) }
            val port = repository.webUiPort
            // A killed runtime can leave an orphan WebUI holding the port; reap it before binding again.
            runCatching {
                val cleanup = runtime.processBuilder("/bin/sh", "-lc",
                    "command -v pkill >/dev/null 2>&1 && pkill -f '[i]ndex.mjs' >/dev/null 2>&1 || true").start()
                cleanup.waitFor(10, TimeUnit.SECONDS)
            }
            withTimeoutOrNull(15_000) {
                while (!runCatching { ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true } }.getOrDefault(false)) delay(250)
            }
            checkLocalized(runCatching { ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true } }.getOrDefault(false)) {
                AppText.get(R.string.snowluma_port_busy, port)
            }
            repository.prepareAssets()
            val owned = Owned(
                runtime.processBuilder("/bin/sh", "/manager/extensions/snowluma/scripts/start.sh").start(),
                SystemClock.elapsedRealtime(),
            )
            process = owned
            SnowLumaStore.state.update { it.copy(active = true, ready = false, error = null) }
            output = scope.launch(Dispatchers.IO) { runCatching { owned.process.inputStream.bufferedReader().useLines { lines ->
                val limiter = SnowLumaEpipeLimiter()
                lines.forEach { line ->
                    // Capture the generated bootstrap password before the log redacts it.
                    Regex("initial credentials: user=admin password=([0-9a-fA-F]{16})").find(line)
                        ?.groupValues?.get(1)?.let { repository.rememberCredential(it) }
                    limiter.accept(line)?.let { RuntimeStore.log(context, LogCategory.SNOWLUMA).append(it) }
                }
            } } }
            monitor = scope.launch(Dispatchers.IO) {
                var abortReason: String? = null
                while (isActive && process === owned && owned.process.isAlive) {
                    val ready = runCatching { client.newCall(Request.Builder().url(repository.webUiUrl).build())
                        .execute().use { it.isSuccessful || it.code in 300..399 } }.getOrDefault(false)
                    if (process === owned) SnowLumaStore.state.update { it.copy(ready = ready) }
                    if (!DesktopStore.state.value.qqRunning) {
                        // The hooked QQ session is gone; leaving the runtime alone would keep a dead WebUI.
                        abortReason = "qq-stopped"
                        startAbortReason.compareAndSet(null, abortReason)
                        owned.process.destroy()
                        break
                    }
                    delay(2000)
                }
                if (process === owned) {
                    if (!owned.process.isAlive) {
                        val code = runCatching { owned.process.exitValue() }.getOrDefault(-1)
                        logRunnerExit(owned, code)
                    }
                    SnowLumaStore.state.update { it.copy(active = false, ready = false,
                        error = if (abortReason == "qq-stopped") AppText.get(R.string.snowluma_qq_stopped) else AppText.get(R.string.snowluma_failed)) }
                }
                abortReason?.let { reason -> scope.launch(Dispatchers.IO) { stop(reason) } }
            }
            withTimeout(120_000) { while (!SnowLumaStore.state.value.ready) {
                startAbortReason.get()?.let { error(AppText.get(R.string.snowluma_qq_stopped)) }
                checkLocalized(owned.process.isAlive) { AppText.get(R.string.snowluma_failed) }; delay(250)
            } }
            startAbortReason.set(null)
        } catch (failure: Throwable) {
            val reason = startAbortReason.getAndSet(null) ?: "start-failed"
            withContext(NonCancellable) { stopLocked(reason) }
            throw failure
        }
    }

    suspend fun stop(reason: String = "unspecified") = withContext(NonCancellable + Dispatchers.IO) {
        lifecycle.withLock { stopLocked(reason) }
    }

    private suspend fun stopLocked(reason: String) {
        managerEvent("snowluma stop requested reason=${reason.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(80)}")
        val owned = process; process = null
        try {
            if (owned != null) {
                owned.process.destroy()
                if (!owned.process.waitFor(8, TimeUnit.SECONDS)) {
                    owned.process.destroyForcibly()
                    owned.process.waitFor(3, TimeUnit.SECONDS)
                }
                val code = runCatching { owned.process.exitValue() }.getOrDefault(-1)
                logRunnerExit(owned, code)
                runCatching { owned.process.inputStream.close() }
            }
            monitor?.cancelAndJoin()
            output?.cancelAndJoin()
        } finally {
            monitor = null
            output = null
            SnowLumaStore.state.update { it.copy(active = false, ready = false) }
        }
    }

    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        lifecycle.withLock {
            try { stopLocked("service-close") }
            finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    private fun logRunnerExit(owned: Owned, code: Int) {
        if (!owned.exitLogged.compareAndSet(false, true)) return
        managerEvent("snowluma runner exited code=$code elapsedMs=${SystemClock.elapsedRealtime() - owned.startedAt}")
    }

    private fun managerEvent(message: String) {
        runCatching { RuntimeStore.log(context, LogCategory.MANAGER).append("${Instant.now()} $message") }
    }
}
