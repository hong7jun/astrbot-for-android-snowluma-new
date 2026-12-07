package io.astrbot.android.runtime

import io.astrbot.android.checkLocalized
import io.astrbot.android.requireLocalized
import io.astrbot.android.requireNotNullLocalized

import io.astrbot.android.AppText
import io.astrbot.android.R

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.webkit.WebViewCompat
import io.astrbot.android.BuildConfig
import io.astrbot.android.core.SecretRedactor
import io.astrbot.android.core.ServiceId
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Instant
import java.util.TimeZone
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Read-only collection. Does not initialize guests, recover journals, or copy business files. */
class DiagnosticsRepository(private val context: Context) {
    private val cache = File(context.cacheDir, "diagnostics-export")

    suspend fun export(destination: Uri, snapshot: ManagerState, progress: (String) -> Unit) = withContext(Dispatchers.IO) {
        // Controller serialization guarantees an older folder cannot belong to another export.
        DurableFiles.delete(cache)
        checkLocalized(cache.mkdirs()) { AppText.get(R.string.ui_cannot_prepare_diagnostic_cache) }
        try {
            requireLocalized(cache.usableSpace >= MAX_ARCHIVE + RESERVE) { AppText.get(R.string.ui_insufficient_diagnostic_cache_space) }
            progress(AppText.get(R.string.ui_collecting_system_version_and_runtime_information))
            val report = report(snapshot)
            val entries = mutableListOf<Pair<String, File>>()
            val logs = JSONArray()
            for (category in LogCategory.entries) {
                currentCoroutineContext().ensureActive()
                progress(AppText.get(R.string.ui_collecting_redacted_logs, category.label))
                val name = "logs/${category.name.lowercase()}.log"
                val file = File(cache, name).apply { parentFile!!.mkdirs() }
                var status = "collected"
                try {
                    file.bufferedWriter(Charsets.UTF_8).use { target ->
                        val coroutine = currentCoroutineContext()
                        val checked = object : FilterWriter(target) {
                            override fun write(value: String, offset: Int, count: Int) {
                                coroutine.ensureActive(); super.write(value, offset, count)
                            }
                        }
                        RuntimeStore.log(context, category).exportTo(checked, maxFileBytes = LOG_FILE_LIMIT)
                    }
                } catch (failure: CancellationException) { throw failure }
                catch (_: Exception) {
                    // Discard partial output and exception text, which can contain source data.
                    status = "unavailable"
                    file.writeText(AppText.get(R.string.ui_some_logs_are_unreadable_partial_content_and_original_errors))
                }
                requireLocalized(file.length() <= MAX_LOG_OUTPUT) { AppText.get(R.string.ui_diagnostic_logs_exceed_the_collection_limit) }
                entries += name to file
                logs.put(JSONObject().put("category", category.name).put("entry", name).put("status", status).put("bytes", file.length()))
            }
            supplementalLogs(cache).forEach { supplemental ->
                if (supplemental.status == "collected") entries += supplemental.entry to supplemental.file
                logs.put(JSONObject().put("category", supplemental.source).put("entry", supplemental.entry)
                    .put("status", supplemental.status).put("bytes", supplemental.file.takeIf { it.isFile }?.length() ?: 0))
            }
            report.put("logs", logs)
            val archive = File(cache, "diagnostics.zip")
            ZipOutputStream(BufferedOutputStream(FileOutputStream(archive))).use { zip ->
                fun text(name: String, value: String) { zip.putNextEntry(ZipEntry(name)); zip.write(value.toByteArray(Charsets.UTF_8)); zip.closeEntry() }
                text("report.json", report.toString(2))
                text("README.txt", NOTICE)
                val buffer = ByteArray(128 * 1024)
                entries.forEach { (name, file) ->
                    zip.putNextEntry(ZipEntry(name))
                    file.inputStream().use { input -> while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer); if (count < 0) break
                        zip.write(buffer, 0, count)
                    } }
                    zip.closeEntry()
                }
            }
            requireLocalized(archive.length() in 1..MAX_ARCHIVE) { AppText.get(R.string.ui_diagnostic_archive_exceeds_the_size_limit) }
            progress(AppText.get(R.string.ui_writing_diagnostics_to_the_selected_file))
            requireNotNullLocalized(context.contentResolver.openOutputStream(destination, "wt")) { AppText.get(R.string.ui_cannot_write_the_selected_diagnostic_file) }.use { output ->
                archive.inputStream().use { input ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer); if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
                output.flush()
            }
        } finally { DurableFiles.delete(cache) }
    }

    internal fun report(snapshot: ManagerState): JSONObject {
        val createdAt = Instant.now()
        fun safe(text: String, limit: Int = 2048) = SecretRedactor.redact(text).take(limit)
        val runtimeRoot = File(context.filesDir, "runtime-data/ubuntu")
        val inspection = if (File(runtimeRoot, ".astrbot-bootstrap.json").isFile)
            InstalledVersionInspection.read(runtimeRoot) else null
        val versions = inspection?.components
        val storageSpace = StorageSpace.read(context)
        val system = JSONObject().put("manufacturer", safe(Build.MANUFACTURER, 128)).put("model", safe(Build.MODEL, 128))
            .put("androidVersion", safe(Build.VERSION.RELEASE, 64)).put("api", Build.VERSION.SDK_INT)
            .put("supportedAbis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            .put("availableStorageBytes", storageSpace.availableBytes ?: JSONObject.NULL)
            .put("storagePressure", storageSpace.pressure.name)
        StorageUsageRepository(context).appStorage()?.let { usage ->
            system.put("appStorageBytes", JSONObject().put("app", usage.app).put("data", usage.data).put("cacheIncludedInData", usage.cache))
        }
        runCatching { WebViewCompat.getCurrentWebViewPackage(context)?.versionName }.getOrNull()?.let { system.put("webViewVersion", safe(it, 128)) }
        runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()?.let { power ->
            system.put("interactive", power.isInteractive).put("powerSaveMode", power.isPowerSaveMode)
                .put("ignoringBatteryOptimizations", power.isIgnoringBatteryOptimizations(context.packageName))
        }
        runCatching {
            ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        }.getOrNull()?.let { system.put("totalMemoryBytes", it.totalMem).put("availableMemoryBytes", it.availMem).put("lowMemory", it.lowMemory) }
        val manager = JSONObject().put("environmentInstalled", snapshot.environmentInstalled).put("componentsReady", snapshot.componentsReady)
            .put("maintenance", snapshot.maintenance.name).put("phase", safe(snapshot.phase))
            .put("versionNotice", inspection?.notice ?: JSONObject.NULL)
            .put("lastError", snapshot.error?.let { safe(it) } ?: JSONObject.NULL)
        val network = NetworkConnectivity.snapshot(context).let {
            JSONObject().put("state", it.state.name).put("checkedAt", it.checkedAtMillis ?: JSONObject.NULL)
        }
        val desktopState = DesktopStore.state.value
        val desktop = JSONObject().put("running", desktopState.running).put("qqRunning", desktopState.qqRunning)
            .put("webUiReady", desktopState.webUiReady).put("error", desktopState.error?.let { safe(it) } ?: JSONObject.NULL)
        val snowLumaState = SnowLumaStore.state.value
        val snowLuma = JSONObject().put("active", snowLumaState.active).put("ready", snowLumaState.ready)
            .put("error", snowLumaState.error?.let { safe(it) } ?: JSONObject.NULL)
        val interrupted = JSONObject()
        mapOf("dataRestore" to "restore.json", "programUpdate" to "update.json", "runtimeUpdate" to "runtime-update.json", "personaChange" to "persona.json").forEach { (key, name) ->
            interrupted.put(key, DurableFiles.exists(File(context.filesDir, "operations/$name")))
        }
        val services = JSONObject()
        ServiceId.entries.forEach { id ->
            val state = snapshot.services.getValue(id)
            val connection = snapshot.webUis.getValue(id)
            services.put(id.name, JSONObject().put("desiredRunning", state.desiredRunning).put("process", state.process.name)
                .put("health", state.health.name).put("qq", state.qq.name).put("oneBot", state.oneBot.name)
                .put("checkedAt", state.checkedAtMillis ?: JSONObject.NULL)
                .put("lastAnomaly", state.history.lastAnomaly?.let { JSONObject().put("atMillis", it.atMillis).put("summary", safe(it.summary)) } ?: JSONObject.NULL)
                .put("lastRecovery", state.history.lastRecovery?.let { JSONObject().put("atMillis", it.atMillis).put("summary", safe(it.summary)) } ?: JSONObject.NULL)
                .put("processGeneration", state.processGeneration).put("detail", safe(state.detail))
                .put("webUiEnabled", connection.enabled).put("webUiRecognized", connection.endpoint != null)
                .put("webUiPort", connection.endpoint?.port ?: JSONObject.NULL)
                .put("webUiScheme", connection.endpoint?.scheme ?: JSONObject.NULL))
        }
        return JSONObject().put("schema", 1).put("format", "astrbot-android-diagnostics")
            .put("id", UUID.randomUUID().toString()).put("createdAt", createdAt.toEpochMilli())
            .put("createdAtIso", createdAt.toString()).put("timeZone", TimeZone.getDefault().id)
            .put("app", JSONObject().put("package", context.packageName).put("version", BuildConfig.VERSION_NAME)
                .put("versionCode", BuildConfig.VERSION_CODE).put("debug", BuildConfig.DEBUG).put("bundledRuntime", BuildConfig.BUNDLED_RUNTIME))
            .put("system", system).put("versionsStatus", if (versions == null) "unavailable" else "read-from-installed-runtime")
            .put("versions", JSONObject().also { result -> versions?.forEach { (name, value) -> result.put(name, safe(value, 256)) } })
            .put("manager", manager).put("desktop", desktop).put("snowluma", snowLuma)
            .put("network", network).put("services", services).put("interruptedOperations", interrupted)
            .put("guestEnvironment", guestEnvironment(runtimeRoot))
            .put("scope", JSONObject().put("businessFilesIncluded", false).put("qqSessionFilesIncluded", false)
                .put("deviceIdentifiersIncluded", false).put("recognizedSecretsRedacted", true).put("logSourceBytesPerFile", LOG_FILE_LIMIT)
                .put("logSourceFilesPerCategory", 3).put("machineIdsHashed", true)
                .put("guestInventoryMetadataOnly", true).put("supplementalTextLogsOnly", true).put("notice", NOTICE))
    }

    internal data class SupplementalLog(
        val source: String,
        val entry: String,
        val file: File,
        val status: String,
    )

    internal fun supplementalLogs(cache: File): List<SupplementalLog> {
        val manager = File(context.filesDir, "manager")
        val desktop = File(manager, "extensions/desktop/qq-home/.config/QQ")
        val snowLumaLogs = File(manager, "extensions/snowluma/program/logs")
        val qqLogs = File(desktop, "log")
        val sources = listOf(
            Triple("SNOWLUMA_PROGRAM", "logs/snowluma-program.log",
                latestFile(snowLumaLogs, Regex("snowluma-.*\\.log"), manager)),
            Triple("QQ_LAUNCHER", "logs/qq-launcher.log",
                latestFile(qqLogs, Regex("app_launcher-.*\\.log"), manager)),
            Triple("QQ_UPDATER", "logs/qq-updater.log",
                File(qqLogs, "updater.log").takeIf {
                    diagnosticSymlinkFreeWithin(it, manager) && Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS)
                }),
        )
        return sources.map { (source, entry, input) ->
            val target = File(cache, entry).apply { parentFile!!.mkdirs() }
            val status = when {
                input == null -> "absent"
                exportRedactedTail(input, target, LOG_FILE_LIMIT) -> "collected"
                else -> "unavailable"
            }
            SupplementalLog(source, entry, target, status)
        }
    }

    private fun latestFile(directory: File, name: Regex, manager: File): File? = runCatching {
        if (!diagnosticSymlinkFreeWithin(directory, manager) ||
            !Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        directory.listFiles().orEmpty()
            .filter { name.matches(it.name) && diagnosticSymlinkFreeWithin(it, manager) &&
                Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .maxByOrNull { Files.getLastModifiedTime(it.toPath(), LinkOption.NOFOLLOW_LINKS).toMillis() }
    }.getOrNull()

    private fun guestEnvironment(runtimeRoot: File): JSONObject {
        val desktop = File(context.filesDir, "manager/extensions/desktop")
        val qq = File(desktop, "qq-home/.config/QQ")
        val inventory = JSONObject()
            .put("qqRuntime", diagnosticFileInventory(File(desktop, "qq-runtime"), includeOther = true))
            .put("qqEnviron", diagnosticFileInventory(File(desktop, "processes/environ")))
            .put("qqLogs", diagnosticFileInventory(File(qq, "log")))
            .put("qqArchiveLogs", diagnosticQqArchiveInventory(qq))
            .put("qqCrashFiles", diagnosticFileInventory(File(qq, "crash_files")))
            .put("snowLumaLogs", diagnosticFileInventory(
                File(context.filesDir, "manager/extensions/snowluma/program/logs")))
        return JSONObject()
            .put("machineIdSha256", diagnosticMachineIdSha256(File(runtimeRoot, "etc/machine-id")) ?: JSONObject.NULL)
            .put("dbusMachineIdSha256", diagnosticMachineIdSha256(File(runtimeRoot, "var/lib/dbus/machine-id")) ?: JSONObject.NULL)
            .put("qqLauncherCounts", diagnosticQqLauncherCounts(File(qq, "versions/setting.json")))
            .put("inventory", inventory)
    }

    companion object {
        private const val LOG_FILE_LIMIT = 512 * 1024
        private const val MAX_LOG_OUTPUT = 8L * 1024 * 1024
        private const val MAX_ARCHIVE = 40L * 1024 * 1024
        private const val RESERVE = 64L * 1024 * 1024
        val NOTICE get() = AppText.get(R.string.ui_diagnostics_include_device_model_system_and_component_versions_runtime) +
            AppText.get(R.string.ui_configuration_files_databases_plugins_qq_login_session_files_and) +
            AppText.get(R.string.ui_only_recognized_credentials_and_login_qr_codes_are_hidden) +
            AppText.get(R.string.ui_up_to_two_historical_logs_and_the_current_log) +
            AppText.get(R.string.ui_this_file_is_for_troubleshooting_and_cannot_restore_data)
    }
}

internal fun diagnosticMachineIdSha256(file: File): String? = runCatching {
    val path = file.toPath()
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) return null
    val value = file.readText(Charsets.UTF_8).trim()
    if (value.isEmpty()) return null
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}.getOrNull()

internal fun diagnosticQqLauncherCounts(file: File): JSONObject {
    val result = JSONObject()
    runCatching {
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path) ||
            file.length() > 1024 * 1024) return@runCatching
        var fields = 0
        fun number(value: Number): Any = value.toDouble().let { if (it % 1.0 == 0.0) it.toLong() else it }
        fun keyPart(value: String): String = SecretRedactor.redact(value)
            .takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,64}")) } ?: "field"
        fun walk(value: Any?, path: List<String>, depth: Int) {
            if (fields >= 64 || depth > 8) return
            when (value) {
                is JSONObject -> value.keys().forEach { key ->
                    if (fields >= 64) return@forEach
                    val child = value.opt(key)
                    val nextPath = path + keyPart(key)
                    if (child is Number && nextPath.any { it.contains("launch", true) || it.contains("count", true) }) {
                        result.put(nextPath.joinToString("."), number(child))
                        fields++
                    } else walk(child, nextPath, depth + 1)
                }
                is JSONArray -> for (index in 0 until minOf(value.length(), 64)) {
                    if (fields >= 64) break
                    walk(value.opt(index), path + index.toString(), depth + 1)
                }
            }
        }
        walk(JSONObject(file.readText().removePrefix("\uFEFF")), emptyList(), 0)
    }
    return result
}

internal fun diagnosticFileInventory(
    root: File,
    limit: Int = 200,
    includeOther: Boolean = false,
    accepts: (String) -> Boolean = { true },
): JSONObject {
    require(limit in 1..1000)
    val files = JSONArray()
    var count = 0
    var truncated = false
    val available = runCatching {
        val path = root.toPath()
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return@runCatching false
        var visited = 0
        Files.walkFileTree(path, setOf(), 8, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                visited++
                if (visited > 10_000 || count >= limit) { truncated = true; return FileVisitResult.TERMINATE }
                val allowedType = attrs.isRegularFile || (includeOther && attrs.isOther)
                if (!allowedType || attrs.isSymbolicLink || !accepts(file.fileName.toString())) return FileVisitResult.CONTINUE
                files.put(JSONObject()
                    .put("name", SecretRedactor.redact(file.fileName.toString()).take(256))
                    .put("bytes", attrs.size())
                    .put("lastModifiedMillis", attrs.lastModifiedTime().toMillis()))
                count++
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                truncated = true
                return FileVisitResult.TERMINATE
            }
        })
        true
    }.getOrDefault(false)
    return JSONObject().put("available", available).put("truncated", truncated)
        .put("count", count).put("files", files)
}

internal fun diagnosticQqArchiveInventory(root: File, limit: Int = 200): JSONObject {
    require(limit in 1..1000)
    val files = JSONArray()
    var count = 0
    var truncated = false
    val available = runCatching {
        val path = root.toPath()
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) return@runCatching false
        val accounts = mutableListOf<File>()
        Files.newDirectoryStream(path).use { entries ->
            val iterator = entries.iterator()
            while (iterator.hasNext() && accounts.size < 256) accounts += iterator.next().toFile()
            if (iterator.hasNext()) truncated = true
        }
        for (account in accounts) {
            if (count >= limit) { truncated = true; break }
            val logDirectory = File(account, "nt_data/Log/log")
            if (!diagnosticSymlinkFreeWithin(logDirectory, root) ||
                !Files.isDirectory(logDirectory.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            Files.newDirectoryStream(logDirectory.toPath()).use { entries ->
                for (entry in entries) {
                    val file = entry.toFile()
                    if (!file.name.endsWith(".qqxlog")) continue
                    if (count >= limit) { truncated = true; break }
                    if (!diagnosticSymlinkFreeWithin(file, root) ||
                        !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                    files.put(JSONObject()
                        .put("name", SecretRedactor.redact(file.name).take(256))
                        .put("bytes", Files.size(file.toPath()))
                        .put("lastModifiedMillis", Files.getLastModifiedTime(file.toPath(), LinkOption.NOFOLLOW_LINKS).toMillis()))
                    count++
                }
            }
        }
        true
    }.getOrDefault(false)
    return JSONObject().put("available", available).put("truncated", truncated)
        .put("count", count).put("files", files)
}

internal fun diagnosticSymlinkFreeWithin(path: File, root: File): Boolean = runCatching {
    val base = root.absoluteFile.toPath().normalize()
    val absolute = path.absoluteFile.toPath().normalize()
    if (!absolute.startsWith(base) || Files.isSymbolicLink(base)) return false
    var current = base
    for (part in base.relativize(absolute)) {
        current = current.resolve(part)
        if (Files.isSymbolicLink(current)) return false
    }
    true
}.getOrDefault(false)

internal fun exportRedactedTail(source: File, destination: File, maxBytes: Int): Boolean {
    require(maxBytes >= 256)
    return runCatching {
        val path = source.toPath()
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        destination.parentFile?.mkdirs()
        val length = Files.size(path)
        val offset = (length - maxBytes).coerceAtLeast(0)
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            var remaining = offset
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                check(skipped > 0) { "log changed while reading" }
                remaining -= skipped
            }
            val output = ByteArray(maxBytes)
            var count = 0
            while (count < output.size) {
                val read = input.read(output, count, output.size - count)
                if (read < 0) break
                count += read
            }
            output.copyOf(count)
        }
        var text = bytes.toString(Charsets.UTF_8)
        val truncated = offset > 0 || length > offset + bytes.size
        if (offset > 0) text = text.substringAfter('\n', "")
        else if (truncated) text = text.substringBeforeLast('\n', "")
        FileOutputStream(destination).buffered().use { output ->
            var written = 0
            fun write(value: String): Boolean {
                val encoded = value.toByteArray(Charsets.UTF_8)
                if (written + encoded.size > maxBytes) return false
                output.write(encoded)
                written += encoded.size
                return true
            }
            for (line in text.lineSequence()) {
                val redacted = if (line.length > 16_000) "[log line omitted]"
                    else SecretRedactor.redact(line)
                if (!write("$redacted\n")) break
            }
            if (truncated) write("[earlier log content omitted]\n")
        }
        true
    }.getOrDefault(false)
}
