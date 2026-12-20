package io.astrbot.android.runtime

import android.content.Context
import android.net.Uri
import android.system.Os
import io.astrbot.android.AppText
import io.astrbot.android.R
import io.astrbot.android.checkLocalized
import io.astrbot.android.LocalizedStateException
import io.astrbot.android.core.ArchivePaths
import io.astrbot.android.core.LoginProbeResolution
import io.astrbot.android.core.LoginProbeState
import io.astrbot.android.core.SecretRedactor
import io.astrbot.android.core.resolveLoginProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.apache.commons.compress.archivers.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class NapCatContact(val id: String, val name: String, val group: Boolean)

/**
 * Parses OneBot get_login_info response. status=="ok" with null/missing user_id must stay UNKNOWN
 * instead of being misread as LOGGED_IN (also blocks stale config-file fallback downstream).
 */
internal fun parseNapCatLoginInfoResponse(value: JSONObject): LoginProbeResolution {
    fun accountValue(raw: Any?): String? = when (raw) {
        null, JSONObject.NULL -> null
        else -> raw.toString().trim().takeIf { it.isNotEmpty() && it != "null" }
    }
    val data = value.optJSONObject("data")
    val status = value.optString("status")
    val retcode = value.optInt("retcode", 0)
    val message = value.optString("message")
    val dataAccount = accountValue(data?.opt("user_id")) ?: accountValue(data?.opt("uin"))
    val fallbackAccount = dataAccount ?: accountValue(value.opt("self_id")) ?: accountValue(value.opt("user_id"))
    val rawAccount = if (status == "ok") dataAccount else fallbackAccount
    val account = rawAccount?.takeIf { it.matches(Regex("[0-9]{5,20}")) }
    return when {
        status == "ok" && rawAccount == "0" ->
            LoginProbeResolution(LoginProbeState.LOGGED_OUT, null, null, "user_id=0")
        status == "ok" && !account.isNullOrBlank() ->
            LoginProbeResolution(LoginProbeState.LOGGED_IN, account, "onebot-ws", null)
        status == "ok" ->
            LoginProbeResolution(LoginProbeState.UNKNOWN, null, null, "status=ok user_id missing")
        !account.isNullOrBlank() ->
            LoginProbeResolution(LoginProbeState.LOGGED_IN, account, "onebot-ws", null)
        status == "failed" && retcode !in 1400..1404 &&
            (message.contains("login", true) || message.contains("登录")) ->
            LoginProbeResolution(LoginProbeState.LOGGED_OUT, null, null, "explicit not-logged-in: $message")
        else ->
            LoginProbeResolution(LoginProbeState.UNKNOWN, null, null,
                "login-info empty (status=$status retcode=$retcode)")
    }
}

/** Preserves NapCat's full nested cache tree (e.g. cache/session) across upgrades. */
internal object NapCatFileMigration {
    fun copyCacheTree(
        source: File,
        target: File,
        maxFileBytes: Long = 64L * 1024 * 1024,
        maxTotalBytes: Long = 256L * 1024 * 1024,
    ): Boolean {
        var total = 0L
        fun copy(src: File, dst: File) {
            if (java.nio.file.Files.isSymbolicLink(src.toPath())) return
            if (src.isDirectory) {
                dst.mkdirs()
                src.listFiles().orEmpty().forEach { child -> copy(child, File(dst, child.name)) }
            } else if (src.isFile) {
                val length = src.length()
                if (length > maxFileBytes || total + length > maxTotalBytes) return
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
                total += length
            }
        }
        return runCatching {
            if (!source.isDirectory) return@runCatching false
            copy(source, target)
            true
        }.getOrDefault(false)
    }
}

data class NapCatConfiguration(
    val programInstalled: Boolean = false,
    val injected: Boolean = false,
    val qqInstalled: Boolean = false,
    val version: String? = null,
    val uin: String? = null,
)

/** Port and account observations read from the guest without starting a process. */
data class NapCatProbe(
    val oneBotListening: Boolean = false,
    val astrBotListening: Boolean = false,
    val onlineUin: String? = null,
    val loginState: LoginProbeState = LoginProbeState.UNKNOWN,
    val loginChecked: Boolean = false,
    val loginSource: String? = null,
    val probeError: String? = null,
)

/**
 * Owns the immutable parts of the NapCat integration: the imported program directory,
 * the injection into the App-managed Linux QQ, and the OneBot/AstrBot configuration.
 * Process lifetime belongs to [NapCatEngine]; nothing here rewrites the PRoot guest.
 */
class NapCatRepository(private val context: Context) {
    val directory = File(context.filesDir, "manager/extensions/napcat")
    val program = File(directory, "program")
    val stagedPackage = File(context.filesDir, "staging/napcat-package.zip")
    private val marker = File(directory, "napcat.json")
    private val tokenFile = File(directory, "onebot-token")
    private val uinFile = File(directory, "qq-number")
    private val launcher = File(directory, "napcat.sh")
    private val runtime = BootstrapRuntime(context)
    private val preferences = context.getSharedPreferences("manager", Context.MODE_PRIVATE)
    private val qqRoot = File(context.filesDir, "manager/extensions/desktop/qq/opt/QQ")
    private val qqApp get() = File(qqRoot, "resources/app")
    val qrCodeFile: File get() = File(program, "cache/qrcode.png")

    fun qrCodeAvailable(sinceMillis: Long = 0L): Boolean = runCatching {
        val file = qrCodeFile
        file.isFile && file.length() > 0L && qrCodeModifiedAt() > sinceMillis
    }.getOrDefault(false)
    fun qrCodeModifiedAt(): Long = runCatching { qrCodeFile.lastModified() }.getOrDefault(0L)
    fun clearQrCode() { runCatching { qrCodeFile.delete() } }
    private val clientDelegate = lazy {
        OkHttpClient.Builder().connectTimeout(1, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS).followRedirects(false).build()
    }
    private val client by clientDelegate
    // WebSocket lifetime must not be bounded by the short HTTP callTimeout used for port probes.
    private val wsClientDelegate = lazy {
        OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS).followRedirects(false).build()
    }
    private val wsClient by wsClientDelegate

    fun desired() = preferences.getBoolean("desired_napcat", false)
    fun setDesired(value: Boolean) { check(preferences.edit().putBoolean("desired_napcat", value).commit()) }

    /** The Linux QQ build this integration was verified against. */
    val qqVersion: String by lazy {
        runCatching {
            context.assets.open("runtime/desktop/sources.json").bufferedReader().use { JSONObject(it.readText()) }
                .getJSONObject("qq").getString("version")
        }.getOrDefault("3.2.32-51802")
    }

    fun prepareAssets() {
        directory.mkdirs(); Os.chmod(directory.path, 448)
        val contents = context.assets.open("runtime/napcat/napcat.sh").use { it.readBytes() }
        if (!launcher.isFile || !launcher.readBytes().contentEquals(contents)) {
            val staged = File(directory, "napcat.sh.new")
            staged.writeBytes(contents); Os.chmod(staged.path, 448); Os.rename(staged.path, launcher.path)
        }
        ensureCompatibilityConfig()
    }

    fun configuration(): NapCatConfiguration {
        val record = runCatching { DurableFiles.read(marker) }.getOrNull()
        val installed = record?.optInt("schemaVersion") == 1 && File(program, "napcat.mjs").isFile &&
            File(program, ARM64_MODULE).isFile && !File(directory, "program.pending").exists()
        val packageFile = File(qqApp, "package.json")
        val qq = File(qqRoot, "qq").isFile && packageFile.isFile
        val main = runCatching { JSONObject(packageFile.readText()).optString("main") }.getOrNull()
        val injected = installed && qq && main == LOADER_MAIN && File(qqApp, LOADER).isFile
        return NapCatConfiguration(installed, injected, qq, record?.optJSONObject("package")?.optString("version"), uin())
    }

    fun uin(): String? = runCatching { uinFile.readText().trim() }.getOrNull()
        ?.takeIf { it.matches(Regex("[0-9]{5,20}")) }

    /** Persist the selected archive, bounded and outside the guest, before the service verifies it. */
    suspend fun stagePackage(uri: Uri): Long = withContext(Dispatchers.IO) {
        val target = stagedPackage
        target.parentFile?.mkdirs()
        val staged = File(target.parentFile, target.name + ".part")
        staged.delete()
        var total = 0L
        try {
            val input = checkNotNull(context.contentResolver.openInputStream(uri)) { AppText.get(R.string.napcat_package_unreadable) }
            input.use { source ->
                java.io.FileOutputStream(staged).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = source.read(buffer)
                        if (count < 0) break
                        total += count
                        checkLocalized(total <= MAX_PACKAGE_BYTES) { AppText.get(R.string.napcat_package_too_large) }
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            checkLocalized(staged.length() == total && staged.renameTo(target)) { AppText.get(R.string.napcat_package_copy_failed) }
            Os.chmod(target.path, 384)
            total
        } finally { staged.delete() }
    }

    fun stagedPackageDigest(): String? = runCatching { CpolarRepository.digest(stagedPackage) }.getOrNull()

    /** Verify the pinned arm64 build, unpack it into the fixed guest directory and inject it. */
    suspend fun install(progress: (String) -> Unit) = withContext(Dispatchers.IO) {
        checkLocalized(runtime.abi == "arm64-v8a") { AppText.get(R.string.napcat_arm64_only) }
        checkLocalized(File(runtime.rootfs, ".astrbot-bootstrap.json").isFile) { AppText.get(R.string.cpolar_initialize_first) }
        prepareAssets()
        progress(AppText.get(R.string.napcat_verify_package))
        val source = stagedPackage
        checkLocalized(source.isFile) { AppText.get(R.string.napcat_package_missing) }
        val actual = CpolarRepository.digest(source)
        checkLocalized(source.length() == PACKAGE.bytes && actual == PACKAGE.sha256) {
            AppText.get(R.string.napcat_package_mismatch, PACKAGE.sha256, actual)
        }
        progress(AppText.get(R.string.napcat_extract_package))
        val pending = File(directory, "program.pending")
        DurableFiles.delete(pending)
        checkLocalized(pending.mkdirs()) { AppText.get(R.string.napcat_extract_failed) }
        try {
            extract(source, pending) { count -> if (count % 2000 == 0) progress(AppText.get(R.string.napcat_extract_entries, count)) }
            checkLocalized(File(pending, "napcat.mjs").isFile) { AppText.get(R.string.napcat_package_layout) }
            checkLocalized(File(pending, ARM64_MODULE).isFile) { AppText.get(R.string.napcat_package_arch) }
            copyPreviousConfig(pending)
            val previous = File(directory, "program.previous")
            DurableFiles.delete(previous)
            if (program.exists()) DurableFiles.move(program, previous)
            try {
                DurableFiles.move(pending, program)
                writeMarker()
            } catch (failure: Throwable) {
                if (program.exists()) DurableFiles.move(program, pending)
                if (previous.exists()) DurableFiles.move(previous, program)
                throw failure
            }
            DurableFiles.delete(previous)
            stagedPackage.delete()
        } finally { if (pending.exists()) DurableFiles.delete(pending) }
        progress(AppText.get(R.string.napcat_injecting))
        writeOneBotConfigs()
        // A QQ that is not installed yet is injected lazily once it appears.
        if (File(qqRoot, "qq").isFile) inject()
    }

    /** The pinned package ships inside the APK, so a first run needs no manual import. */
    private val bundledPackage get() = "napcat/${PACKAGE.fileName}"

    /**
     * Release the bundled package into the staging file and install it. The digest is
     * verified against the pinned value before anything is unpacked; the manual import
     * path stays available and shares the same staging file.
     */
    suspend fun releaseBundled(progress: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
        if (configuration().programInstalled) return@withContext true
        progress(AppText.get(R.string.napcat_bundled_release))
        val target = stagedPackage
        target.parentFile?.mkdirs()
        if (!(target.isFile && target.length() == PACKAGE.bytes && CpolarRepository.digest(target) == PACKAGE.sha256)) {
            val staged = File(target.parentFile, target.name + ".part")
            staged.delete()
            try {
                context.assets.open(bundledPackage).use { source ->
                    java.io.FileOutputStream(staged).use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = source.read(buffer)
                            if (count < 0) break
                            total += count
                            checkLocalized(total <= MAX_PACKAGE_BYTES) { AppText.get(R.string.napcat_package_too_large) }
                            output.write(buffer, 0, count)
                        }
                        output.fd.sync()
                    }
                }
                checkLocalized(staged.length() == PACKAGE.bytes && staged.renameTo(target)) {
                    AppText.get(R.string.napcat_package_copy_failed)
                }
                Os.chmod(target.path, 384)
            } finally { staged.delete() }
        }
        install(progress)
        true
    }

    /** Best-effort release used when the NapCat page opens: a failure only leaves the manual path. */
    suspend fun ensureBundled(progress: (String) -> Unit = {}): Boolean =
        runCatching { releaseBundled(progress) }.getOrDefault(false)

    private suspend fun extract(source: File, target: File, onEntry: (Int) -> Unit) {
        val root = target.canonicalFile.toPath()
        var entries = 0
        var written = 0L
        try { ZipFile.builder().setFile(source).get().use { archive ->
            val enumeration = archive.entries
            while (enumeration.hasMoreElements()) {
                currentCoroutineContext().ensureActive()
                val entry = enumeration.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name.replace('\\', '/')
                // NapCat's runtime defaults are needed, but the user-editable OneBot/WebUI
                // files are generated by the App instead of being taken from the archive.
                if (name.startsWith("__MACOSX/") || USER_CONFIG.matches(name)) continue
                checkLocalized(!entry.isUnixSymlink) { AppText.get(R.string.napcat_package_unsafe) }
                val path = runCatching { ArchivePaths.entry(root, name) }.getOrElse { throw LocalizedStateException(AppText.get(R.string.napcat_package_unsafe), it) }
                checkLocalized(entry.size in 0..MAX_ENTRY_BYTES) { AppText.get(R.string.napcat_package_unsafe) }
                written += entry.size
                checkLocalized(written <= MAX_UNPACKED_BYTES) { AppText.get(R.string.napcat_package_too_large) }
                path.parent.toFile().mkdirs()
                archive.getInputStream(entry).use { input -> path.toFile().outputStream().use { input.copyTo(it) } }
                Os.chmod(path.toString(), (entry.unixMode.takeIf { it != 0 } ?: 420) and 511)
                entries++
                onEntry(entries)
            }
        } } catch (failure: java.io.IOException) {
            throw LocalizedStateException(AppText.get(R.string.napcat_extract_failed), failure)
        }
        checkLocalized(entries > 0) { AppText.get(R.string.napcat_extract_failed) }
    }

    /**
     * An upgrade/release must preserve login-adjacent runtime data: OneBot/WebUI configuration and
     * any NapCat cache/session files that live under the program directory. QQ's own login state is
     * kept separately in qq-home and qq-number and is never replaced here.
     */
    private fun copyPreviousConfig(pending: File) {
        val config = File(program, "config")
        if (config.isDirectory && !File(pending, "config").exists()) {
            val target = File(pending, "config").apply { mkdirs() }
            config.listFiles().orEmpty().forEach { file ->
                if (!file.isFile || java.nio.file.Files.isSymbolicLink(file.toPath()) || file.length() > 512 * 1024) return@forEach
                file.copyTo(File(target, file.name), overwrite = true)
            }
        }
        val cache = File(program, "cache")
        if (cache.isDirectory) {
            // Merge into any cache directory shipped by the package, preserving nested session data.
            val target = File(pending, "cache").apply { mkdirs() }
            NapCatFileMigration.copyCacheTree(cache, target)
        }
    }

    /** Persist the logged-in QQ number so the next launch can use NapCat/QQ fast login (-q uin). */
    fun rememberAccount(account: String?) {
        val value = account?.trim()?.takeIf { it.matches(Regex("[0-9]{5,20}")) } ?: return
        if (uin() == value && uinFile.isFile) return
        runCatching {
            directory.mkdirs()
            writeTextAtomic(uinFile, value)
            Os.chmod(uinFile.path, 384)
        }
    }

    /** True when local files exist that can support automatic login after a restart/update. */
    fun hasSavedLoginState(): Boolean = runCatching {
        if (!uin().isNullOrBlank()) return@runCatching true
        val home = File(directory, "qq-home")
        listOf(".config/QQ", ".local/share/QQ", ".config", ".local/share").any { path ->
            val file = File(home, path)
            file.isDirectory && file.listFiles().orEmpty().isNotEmpty()
        }
    }.getOrDefault(false)

    private fun writeMarker() {
        DurableFiles.write(marker, JSONObject().put("schemaVersion", 1)
            .put("package", JSONObject().put("version", PACKAGE.version).put("sha256", PACKAGE.sha256).put("bytes", PACKAGE.bytes))
            .put("installedAt", java.time.Instant.now().toString()))
    }

    /** Inject the module loader and point QQ's package main at it. */
    fun inject() {
        checkLocalized(File(program, "napcat.mjs").isFile) { AppText.get(R.string.napcat_install_first) }
        val packageFile = File(qqApp, "package.json")
        checkLocalized(packageFile.isFile) { AppText.get(R.string.napcat_qq_missing) }
        val document = runCatching { JSONObject(packageFile.readText()) }.getOrElse {
            throw LocalizedStateException(AppText.get(R.string.napcat_qq_package_invalid), it)
        }
        val backup = File(qqApp, "package.original.json")
        if (!backup.isFile && document.optString("main") != LOADER_MAIN) writeTextAtomic(backup, packageFile.readText())
        val loader = "const { pathToFileURL } = require('node:url');\n" +
            "import(pathToFileURL(${JSONObject.quote("$GUEST/program/napcat.mjs")}).href);\n"
        writeTextAtomic(File(qqApp, LOADER), loader)
        document.put("main", LOADER_MAIN)
        writeTextAtomic(packageFile, document.toString(2) + "\n")
    }

    /** Restore QQ to its shipped shape so install/update assertions keep holding. */
    fun detach() {
        val packageFile = File(qqApp, "package.json")
        if (!packageFile.isFile) return
        val backup = File(qqApp, "package.original.json")
        val main = runCatching { JSONObject(packageFile.readText()).optString("main") }.getOrNull()
        if (backup.isFile) {
            val original = runCatching { backup.readText() }.getOrNull()
            if (main != PRISTINE_MAIN && original != null && original.isNotBlank()) writeTextAtomic(packageFile, original)
            backup.delete()
        } else if (main == LOADER_MAIN) {
            val document = runCatching { JSONObject(packageFile.readText()) }.getOrNull()
            if (document != null) {
                document.put("main", PRISTINE_MAIN)
                writeTextAtomic(packageFile, document.toString(2) + "\n")
            }
        }
        File(qqApp, LOADER).delete()
    }

    /** Re-apply the injection after a QQ install, update or restore that replaced resources/app. */
    fun reconcileInjection() {
        val current = configuration()
        if (!current.programInstalled) return
        ensureCompatibilityConfig()
        if (!current.qqInstalled || current.injected) return
        inject()
        writeOneBotConfigs()
    }

    /** Ensure the PRoot-safe NapCat compatibility options even on start/restart/auto-resume paths. */
    fun ensureCompatibilityConfig() {
        if (!File(program, "napcat.mjs").isFile) return
        val config = File(program, "config").apply { mkdirs() }
        ensureCompatibilityConfig(config)
    }

    fun token(): String {
        val existing = runCatching { tokenFile.readText().trim() }.getOrNull().orEmpty()
        if (existing.matches(Regex("[A-Za-z0-9_-]{8,128}"))) return existing
        val value = "napcat-" + ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        writeTextAtomic(tokenFile, value)
        Os.chmod(tokenFile.path, 384)
        return value
    }

    /** OneBot keeps the 3001 server and also connects to AstrBot's 6199 reverse socket. */
    fun writeOneBotConfigs() {
        if (!File(program, "napcat.mjs").isFile) return
        val secret = token()
        val config = File(program, "config").apply { mkdirs() }
        ensureCompatibilityConfig(config)
        val webui = File(config, "webui.json")
        if (!webui.isFile) writeJsonAtomic(webui, JSONObject().put("host", "127.0.0.1")
            .put("port", WEBUI_PORT).put("token", secret))
        for (file in configFiles()) {
            val document = runCatching { JSONObject(file.readText()) }.getOrNull() ?: continue
            mergeOneBot(document, secret)
            writeJsonAtomic(file, document)
        }
    }

    /**
     * Android PRoot stability defaults. Only fills missing fields; existing user values in
     * napcat.json are never overwritten.
     */
    private fun ensureCompatibilityConfig(config: File) {
        val file = File(config, "napcat.json")
        val document = runCatching { if (file.isFile) JSONObject(file.readText()) else null }.getOrNull()
            ?: JSONObject().put("fileLog", false)
        if (!document.has("consoleLog") || document.isNull("consoleLog")) document.put("consoleLog", true)
        if (!document.has("o3HookMode") || document.isNull("o3HookMode")) document.put("o3HookMode", 1)
        val bypass = document.optJSONObject("bypass") ?: JSONObject().also { document.put("bypass", it) }
        listOf("hook", "window", "module", "process", "container", "js").forEach { key ->
            if (!bypass.has(key) || bypass.isNull(key)) bypass.put(key, false)
        }
        val content = document.toString(2) + "\n"
        if (!file.isFile || file.readText() != content) writeJsonAtomic(file, document)
    }

    private fun configFiles(): List<File> {
        val config = File(program, "config")
        val template = File(config, "onebot11.json")
        val accounts = config.listFiles().orEmpty()
            .filter { ONE_BOT_ACCOUNT.matches(it.name) && it.isFile }
            .sortedBy { it.name }
        return (listOf(template) + accounts).distinct()
    }

    private fun mergeOneBot(document: JSONObject, secret: String) {
        val network = document.optJSONObject("network") ?: JSONObject().also { document.put("network", it) }
        val servers = network.array("websocketServers")
        val server = servers.firstOrNull { it.optInt("port") == ONEBOT_PORT }
        if (server == null) {
            servers += JSONObject().put("name", "AstrBot Manager").put("enable", true).put("host", "127.0.0.1")
                .put("port", ONEBOT_PORT).put("messagePostFormat", "array").put("reportSelfMessage", false)
                .put("token", secret).put("enableForcePushEvent", true).put("debug", false).put("heartInterval", 30000)
        } else {
            // Upgrade migration only fills missing/blank fields; existing user values are preserved.
            if (!server.has("enable") || server.isNull("enable")) server.put("enable", true)
            if (server.optString("host").isBlank()) server.put("host", "127.0.0.1")
            if (server.optString("token").isBlank()) server.put("token", secret)
        }
        network.put("websocketServers", JSONArray(servers))
        val clients = network.array("websocketClients")
        val client = clients.firstOrNull { it.optString("url").contains(":$ASTRBOT_REVERSE_PORT/") }
        if (client == null) {
            clients += JSONObject().put("name", "AstrBot").put("enable", true)
                .put("url", "ws://127.0.0.1:$ASTRBOT_REVERSE_PORT/ws").put("messagePostFormat", "array")
                .put("reportSelfMessage", false).put("token", secret).put("reconnectInterval", 5000)
                .put("heartInterval", 30000).put("debug", false)
        } else {
            if (!client.has("enable") || client.isNull("enable")) client.put("enable", true)
            if (client.optString("url").isBlank()) client.put("url", "ws://127.0.0.1:$ASTRBOT_REVERSE_PORT/ws")
            if (client.optString("token").isBlank()) client.put("token", secret)
        }
        network.put("websocketClients", JSONArray(clients))
    }

    private fun JSONObject.array(name: String): MutableList<JSONObject> {
        val values = optJSONArray(name) ?: return mutableListOf()
        return (0 until values.length()).mapNotNull { values.optJSONObject(it) }.toMutableList()
    }

    /** After the first scan the account file exists; patch it, remember the account and quick-restart. */
    fun applyLogin(): String {
        if (!File(program, "napcat.mjs").isFile) throw LocalizedStateException(AppText.get(R.string.napcat_install_first))
        writeOneBotConfigs()
        val account = configFiles().firstNotNullOfOrNull { file ->
            ONE_BOT_ACCOUNT.matchEntire(file.name)?.groupValues?.get(1)?.takeIf { it.matches(Regex("[0-9]{5,20}")) }
        } ?: throw LocalizedStateException(AppText.get(R.string.napcat_login_missing))
        writeTextAtomic(uinFile, account)
        Os.chmod(uinFile.path, 384)
        return account
    }

    /**
     * Keep AstrBot's aiocqhttp platform in line with the token and reverse port.
     * AstrBot must be stopped by the caller: it rewrites this file on shutdown.
     */
    fun applyAstrBotPlatform() {
        val secret = token()
        val file = File(context.filesDir, "persistent/astrbot/data/cmd_config.json")
        checkLocalized(file.isFile && file.length() <= 8L * 1024 * 1024) { AppText.get(R.string.napcat_astrbot_config_missing) }
        val document = runCatching { JSONObject(file.readText().removePrefix("\uFEFF")) }.getOrElse {
            throw LocalizedStateException(AppText.get(R.string.napcat_astrbot_config_missing), it)
        }
        val platforms = document.array("platform")
        val existing = platforms.firstOrNull { it.optString("id") == ASTRBOT_PLATFORM_ID }
        checkLocalized(existing == null || existing.optString("type") == "aiocqhttp") { AppText.get(R.string.napcat_astrbot_conflict) }
        val target = existing ?: JSONObject().put("id", ASTRBOT_PLATFORM_ID)
        target.put("type", "aiocqhttp").put("enable", true).put("use_ws_reverse", true)
            .put("ws_reverse_host", "127.0.0.1").put("ws_reverse_port", ASTRBOT_REVERSE_PORT)
            .put("ws_reverse_token", secret)
        if (existing == null) platforms += target
        document.put("platform", JSONArray(platforms))
        DurableFiles.write(file, document)
    }

    /** Remove only the platform this integration created; never touch other adapters. */
    fun removeAstrBotPlatform(): Boolean {
        val file = File(context.filesDir, "persistent/astrbot/data/cmd_config.json")
        if (!file.isFile || file.length() > 8L * 1024 * 1024) return false
        val document = runCatching { JSONObject(file.readText().removePrefix("\uFEFF")) }.getOrNull() ?: return false
        val platforms = document.array("platform")
        val remaining = platforms.filterNot { it.optString("id") == ASTRBOT_PLATFORM_ID && it.optString("type") == "aiocqhttp" }
        if (remaining.size == platforms.size) return false
        document.put("platform", JSONArray(remaining))
        DurableFiles.write(file, document)
        return true
    }

    fun hasAstrBotPlatform(): Boolean = runCatching {
        val file = File(context.filesDir, "persistent/astrbot/data/cmd_config.json")
        if (!file.isFile || file.length() > 8L * 1024 * 1024) return false
        JSONObject(file.readText().removePrefix("\uFEFF")).array("platform")
            .any { it.optString("id") == ASTRBOT_PLATFORM_ID && it.optString("type") == "aiocqhttp" }
    }.getOrDefault(false)

    suspend fun probe(queryLogin: Boolean = true): NapCatProbe = withContext(Dispatchers.IO) {
        val oneBot = oneBotListening()
        val astr = astrBotListening()
        if (!queryLogin) return@withContext NapCatProbe(oneBot, astr, loginState = LoginProbeState.UNKNOWN, loginChecked = false)
        val ws = onlineAccountDetailed()
        val resolution = resolveLoginProbe(
            wsState = ws.state,
            wsAccount = ws.account,
            wsError = ws.error,
            oneBotListening = oneBot,
            configAccount = if (ws.state == LoginProbeState.UNKNOWN && oneBot) accountFromConfigFiles() else null,
        )
        NapCatProbe(
            oneBotListening = oneBot,
            astrBotListening = astr,
            onlineUin = resolution.account,
            loginState = resolution.state,
            loginChecked = true,
            loginSource = resolution.source,
            probeError = resolution.error,
        )
    }

    private fun oneBotListening(): Boolean = runCatching {
        client.newCall(Request.Builder().url("http://127.0.0.1:$ONEBOT_PORT/").build()).execute().use { it.code == 426 }
    }.getOrDefault(false)

    private fun astrBotListening(): Boolean = runCatching {
        Socket().use { it.connect(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), ASTRBOT_REVERSE_PORT), 700) }
        true
    }.getOrDefault(false)

    private fun accountFromConfigFiles(): String? = runCatching {
        val config = File(program, "config")
        config.listFiles().orEmpty()
            .filter { it.isFile && ONE_BOT_ACCOUNT.matches(it.name) }
            .maxByOrNull { it.lastModified() }
            ?.let { ONE_BOT_ACCOUNT.matchEntire(it.name)?.groupValues?.get(1) }
    }.getOrNull()

    /** Reads friend and group lists over the existing authenticated OneBot WebSocket. */
    suspend fun contacts(): Result<List<NapCatContact>> = runCatching {
        withTimeoutOrNull(6_000) {
            suspendCancellableCoroutine<List<NapCatContact>> { continuation ->
                val secret = runCatching { token() }.getOrNull()
                val url = if (secret.isNullOrBlank()) "ws://127.0.0.1:$ONEBOT_PORT/"
                else "ws://127.0.0.1:$ONEBOT_PORT/?access_token=$secret"
                val request = Request.Builder().url(url).apply {
                    if (!secret.isNullOrBlank()) header("Authorization", "Bearer $secret")
                }.build()
                var friends: List<NapCatContact>? = null
                val socket = wsClient.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("{\"action\":\"get_friend_list\",\"params\":{},\"echo\":\"friend-list\"}")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val value = runCatching { JSONObject(text) }.getOrNull() ?: return
                        val echo = value.optString("echo")
                        if (echo != "friend-list" && echo != "group-list") return
                        if (value.optString("status") != "ok") {
                            if (continuation.isActive) continuation.resumeWithException(IllegalStateException("NapCat 返回错误"))
                            webSocket.close(1000, null)
                            return
                        }
                        val parsed = parseContacts(value.optJSONArray("data") ?: JSONArray(), group = echo == "group-list")
                        if (echo == "friend-list") {
                            friends = parsed
                            webSocket.send("{\"action\":\"get_group_list\",\"params\":{},\"echo\":\"group-list\"}")
                        } else {
                            val result = (friends ?: emptyList()) + parsed
                            if (continuation.isActive) {
                                if (friends == null) continuation.resumeWithException(IllegalStateException("NapCat 好友列表缺失"))
                                else continuation.resume(result)
                            }
                            webSocket.close(1000, null)
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (continuation.isActive) continuation.resumeWithException(IllegalStateException("无法连接 NapCat OneBot"))
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (continuation.isActive) continuation.resumeWithException(IllegalStateException("NapCat 提前断开连接"))
                    }
                })
                continuation.invokeOnCancellation { socket.cancel() }
            }
        } ?: error("获取 NapCat 好友/群列表超时")
    }

    private fun parseContacts(array: JSONArray, group: Boolean): List<NapCatContact> {
        val result = ArrayList<NapCatContact>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val rawId = if (group) (item.opt("group_id") ?: item.opt("group_id")) else (item.opt("user_id") ?: item.opt("uin"))
            val id = rawId?.toString()?.trim()?.takeIf { it.matches(Regex("[0-9]{1,20}")) } ?: continue
            val name = if (group) item.optString("group_name")
            else item.optString("remark").ifBlank { item.optString("nickname") }
            result += NapCatContact(id, name.trim().take(255), group)
        }
        return result
    }

    /** Three-state WS login probe: only a well-formed negative response is LOGGED_OUT; all transport issues are UNKNOWN. */
    private suspend fun onlineAccountDetailed(): LoginProbeResolution {
        val result = withTimeoutOrNull(3_500) {
            suspendCancellableCoroutine<LoginProbeResolution> { continuation ->
                val secret = runCatching { token() }.getOrNull()
                val url = if (secret.isNullOrBlank()) "ws://127.0.0.1:$ONEBOT_PORT/"
                else "ws://127.0.0.1:$ONEBOT_PORT/?access_token=$secret"
                val request = Request.Builder().url(url).apply {
                    if (!secret.isNullOrBlank()) header("Authorization", "Bearer $secret")
                }.build()
                val socket = wsClient.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("{\"action\":\"get_login_info\",\"echo\":\"napcat-status\"}")
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val value = runCatching { JSONObject(text) }.getOrNull() ?: return
                        if (value.optString("echo") != "napcat-status") return
                        val resolution = parseNapCatLoginInfoResponse(value)
                        if (continuation.isActive) continuation.resume(resolution)
                        webSocket.close(1000, null)
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (continuation.isActive) continuation.resume(LoginProbeResolution(
                            LoginProbeState.UNKNOWN, null, null,
                            "${t.javaClass.simpleName}: ${t.message.orEmpty().take(120)}"))
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (continuation.isActive) continuation.resume(LoginProbeResolution(
                            LoginProbeState.UNKNOWN, null, null, "ws closed before response (code=$code)"))
                    }
                })
                continuation.invokeOnCancellation { socket.cancel() }
            }
        }
        return result ?: LoginProbeResolution(LoginProbeState.UNKNOWN, null, null, "ws timeout")
    }

    fun diagnosticTail(): String = buildString {
        val recent = NapCatStore.state.value.recentLog
        if (recent.isNotEmpty()) {
            append("\n[recent]\n")
            recent.takeLast(20).forEach { append(it).append('\n') }
        }
        append(RuntimeStore.log(context, LogCategory.NAPCAT).tail())
        val server = File(program, "logs")
        server.listFiles().orEmpty().filter { it.isFile && it.length() in 1..(2 * 1024 * 1024) }
            .sortedBy { it.name }.take(4).forEach { file ->
                append("\n[${file.name}]\n").append(SecretRedactor.redact(readLogTail(file, 8000)))
            }
    }.let { SecretRedactor.redact(it) }.takeLast(60000)

    /** Full read-only snapshot for diagnostics export: launch command/env, QQ output, ps, X tree, xprop, ports. */
    suspend fun collectDiagnostics(): String = withContext(Dispatchers.IO) {
        val guestEnv = arrayOf("/usr/bin/env", "DISPLAY=:20", "XAUTHORITY=${DesktopRepository.GUEST}/Xauthority")
        suspend fun run(vararg command: String, seconds: Long = 8): String = runCatching {
            val result = runtime.execute(*command, timeoutSeconds = seconds)
            "exit=${result.exitCode}\n${result.output.take(24000)}"
        }.getOrElse { "failed: ${it.javaClass.simpleName}: ${it.message.orEmpty().take(200)}" }
        fun probePort(port: Int): String = runCatching {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 500); "listening" }
        }.getOrDefault("closed")
        val packageFile = File(qqApp, "package.json")
        val packageMain = runCatching { JSONObject(packageFile.readText()).optString("main") }.getOrNull()
        val loader = File(qqApp, LOADER)
        val oneBotCode = runCatching {
            client.newCall(Request.Builder().url("http://127.0.0.1:$ONEBOT_PORT/").build()).execute().use { it.code }
        }.getOrNull()
        val webUiCode = runCatching {
            client.newCall(Request.Builder().url("http://127.0.0.1:$WEBUI_PORT/webui").build()).execute().use { it.code }
        }.getOrNull()
        val loginProbe = runCatching { probe(queryLogin = true) }.getOrNull()
        val accountFiles = runCatching {
            File(program, "config").listFiles().orEmpty()
                .filter { it.isFile && ONE_BOT_ACCOUNT.matches(it.name) }
                .sortedByDescending { it.lastModified() }
                .take(6)
                .joinToString(", ") { "${it.name}@${it.lastModified()}" }
        }.getOrDefault("")
        val engineState = NapCatStore.state.value
        buildString {
            appendLine("== NapCat / Linux QQ launch diagnostics ==")
            appendLine("guest root: /manager/extensions/napcat/program")
            appendLine("napcat.sh: ${launcher.path} exists=${launcher.isFile} bytes=${launcher.length()}")
            appendLine("QQ binary: $qqRoot/qq exists=${File(qqRoot, "qq").isFile}")
            appendLine("DISPLAY=:20 XAUTHORITY=${DesktopRepository.GUEST}/Xauthority")
            appendLine("NAPCAT_WORKDIR=$GUEST/program NAPCAT_DISABLE_MULTI_PROCESS=1 NAPCAT_DISABLE_PIPE=1")
            appendLine("command: /bin/bash ${launcher.path} (with ASTRBOT_DESKTOP_SESSION/ROLE=qq)")
            appendLine("configuration: ${configuration()}")
            appendLine("package.json main=$packageMain")
            appendLine("loadNapCat.js exists=${loader.isFile} content=${runCatching { loader.readText().take(400) }.getOrDefault("")}")
            appendLine("qrcode.png exists=${qrCodeAvailable()} bytes=${runCatching { qrCodeFile.length() }.getOrDefault(0)} modified=${qrCodeModifiedAt()}")
            appendLine("engineState: running=${engineState.running} starting=${engineState.starting} oneBot=${engineState.oneBotListening} " +
                "onlineUin=${engineState.onlineUin ?: "none"} qrReady=${engineState.qrCodeReady} qrScanned=${engineState.qrScanned} " +
                "qrExpired=${engineState.qrExpired} qrModified=${engineState.qrCodeModifiedAt} lastStartAt=${engineState.lastStartAtMillis}")
            appendLine("loginProbe: checked=${loginProbe?.loginChecked} state=${loginProbe?.loginState ?: "none"} " +
                "onlineUin=${loginProbe?.onlineUin ?: "none"} source=${loginProbe?.loginSource ?: "none"} " +
                "error=${loginProbe?.probeError ?: "none"} oneBot=${loginProbe?.oneBotListening} " +
                "astrBot=${loginProbe?.astrBotListening}")
            appendLine("config account files: ${accountFiles.ifBlank { "(none)" }}")
            appendLine("config/napcat.json:")
            appendLine(runCatching { File(program, "config/napcat.json").readText().take(4000) }.getOrDefault("(missing)"))
            appendLine("== ports ==")
            appendLine("OneBot $ONEBOT_PORT http=${oneBotCode ?: "none"} socket=${probePort(ONEBOT_PORT)}")
            appendLine("NapCat WebUI $WEBUI_PORT http=${webUiCode ?: "none"} socket=${probePort(WEBUI_PORT)}")
            appendLine("AstrBot reverse $ASTRBOT_REVERSE_PORT socket=${probePort(ASTRBOT_REVERSE_PORT)}")
            appendLine("noVNC 6081 socket=${probePort(6081)} vnc 5920 socket=${probePort(5920)}")
            appendLine("== recent engine/QQ log ==")
            appendLine(diagnosticTail().takeLast(24000))
            appendLine("== ps (related) ==")
            appendLine(run("/bin/sh", "-lc", "ps -ef 2>/dev/null | grep -E 'QQ/qq|napcat|Xvfb|fluxbox|x11vnc|websockify|dbus' | grep -v grep || true"))
            appendLine("== xwininfo -root -tree ==")
            appendLine(run(*guestEnv, "/usr/bin/xwininfo", "-root", "-tree"))
            val tree = runCatching {
                runtime.execute(*guestEnv, "/usr/bin/xwininfo", "-root", "-tree", timeoutSeconds = 5)
            }.getOrNull()
            val windows = tree?.output?.let { io.astrbot.android.core.QqWindowMatcher.parseTree(it) }.orEmpty()
            appendLine("== xprop / xdotool ==")
            appendLine(run("/bin/sh", "-lc", "command -v xprop || echo 'xprop: not found'; command -v xdotool || echo 'xdotool: not found'; " +
                "xprop -root WM_NAME _NET_SUPPORTING_WM_CHECK 2>&1 || true; " +
                "xdotool search --onlyvisible --class qq getwindowname %@ getwindowpid %@ 2>&1 || true"))
            windows.take(12).forEach { window ->
                appendLine("-- xprop -id ${window.id} (${window.title.take(60)}) --")
                appendLine(run(*guestEnv, "/usr/bin/xprop", "-id", window.id, "WM_CLASS", "_NET_WM_PID", "WM_NAME", "_NET_WM_NAME", seconds = 4))
            }
            appendLine("== NapCat program/logs ==")
            val server = File(program, "logs")
            appendLine("files=" + server.listFiles().orEmpty().map { it.name }.joinToString(","))
            server.listFiles().orEmpty().filter { it.isFile && it.length() in 1..(2 * 1024 * 1024) }
                .sortedBy { it.name }.take(4).forEach { file ->
                    appendLine("[${file.name}]")
                    appendLine(readLogTail(file, 8000))
                }
        }.let { SecretRedactor.redact(it) }.takeLast(48000)
    }

    private fun readLogTail(file: File, maxBytes: Int): String {
        if (file.length() <= maxBytes) return file.readText()
        return runCatching {
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(file.length() - maxBytes)
                val bytes = ByteArray(maxBytes)
                raf.readFully(bytes)
                String(bytes, Charsets.UTF_8).substringAfter('\n', "")
            }
        }.getOrDefault("")
    }

    fun uninstall() {
        setDesired(false)
        detach()
        DurableFiles.delete(program)
        listOf("program.pending", "program.previous").forEach { DurableFiles.delete(File(directory, it)) }
        DurableFiles.delete(marker)
        // Preserve qq-number, qq-home and onebot-token: reinstalling/updating must not force QQ re-login.
        stagedPackage.delete()
    }

    fun close() {
        if (clientDelegate.isInitialized()) {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
        if (wsClientDelegate.isInitialized()) {
            wsClient.dispatcher.executorService.shutdown()
            wsClient.connectionPool.evictAll()
        }
    }

    private fun writeTextAtomic(file: File, value: String) {
        file.parentFile?.mkdirs()
        val staged = File(file.parentFile, file.name + ".new")
        try {
            staged.writeText(value)
            Os.chmod(staged.path, 420)
            Os.rename(staged.path, file.path)
        } finally { staged.delete() }
    }

    private fun writeJsonAtomic(file: File, value: JSONObject) = writeTextAtomic(file, value.toString(2) + "\n")

    data class PackageSpec(val fileName: String, val bytes: Long, val sha256: String, val version: String)

    companion object {
        const val GUEST = "/manager/extensions/napcat"
        const val ONEBOT_PORT = 3001
        const val ASTRBOT_REVERSE_PORT = 6199
        const val WEBUI_PORT = 6099
        const val PRISTINE_MAIN = "./application.asar/app_launcher/index.js"
        const val LOADER_MAIN = "./loadNapCat.js"
        const val LOADER = "loadNapCat.js"
        const val ARM64_MODULE = "native/napi2native/napi2native.linux.arm64.node"
        const val ASTRBOT_PLATFORM_ID = "napcat"
        private const val MAX_PACKAGE_BYTES = 128L * 1024 * 1024
        private const val MAX_ENTRY_BYTES = 256L * 1024 * 1024
        private const val MAX_UNPACKED_BYTES = 768L * 1024 * 1024
        private val ONE_BOT_ACCOUNT = Regex("onebot11_([0-9]{5,20})\\.json")
        private val USER_CONFIG = Regex("config/(webui\\.json|onebot11(_[0-9]{5,20})?\\.json)")

        /** The arm64 rebuild verified on a real device; NapCat and QQ versions are pinned together. */
        val PACKAGE = PackageSpec(
            fileName = "NapCat.Shell-4.18.41-linux-arm64-rebuild.zip",
            bytes = 12_528_893,
            sha256 = "2473cc7d933d82e672118f71ca20f6f4ec4d433b6411677fcd6ca2c9aebdcecc",
            version = "4.18.41",
        )
    }
}
