package io.astrbot.android.runtime

import android.content.Context
import android.os.StatFs
import android.system.Os
import io.astrbot.android.AppText
import io.astrbot.android.R
import io.astrbot.android.checkLocalized
import io.astrbot.android.LocalizedStateException
import io.astrbot.android.core.SecretRedactor
import io.astrbot.android.core.QqVersionPolicy
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class DesktopConfiguration(val installed: Boolean = false, val qqInstalled: Boolean = false, val qqUpdateAvailable: Boolean = false)

/** Generic Linux tools; optional library profiles refer only to files supplied by the user. */
class DesktopRepository(private val context: Context) {
    val directory = File(context.filesDir, "manager/extensions/desktop")
    private val runtime = BootstrapRuntime(context)
    private val marker get() = File(runtime.rootfs, "var/lib/astrbot-manager/desktop.json")
    private val preferences = context.getSharedPreferences("manager", Context.MODE_PRIVATE)
    private val source by lazy { context.assets.open("runtime/desktop/sources.json").bufferedReader().use { JSONObject(it.readText()) } }
    /** Reason reported by the guest installer when it refuses a package, never a raw traceback. */
    @Volatile private var rejectReason: String? = null
    /** Public release metadata, used only when the pinned archive URL stops resolving. */
    private val qqReleasePage = "https://im.qq.com/rainbow/linuxQQDownload"
    val pinnedQqVersion: String get() = source.getJSONObject("qq").getString("version")
    /** What is actually installed: a user-supplied or newer Tencent build shows its own version. */
    val qqVersion: String
        get() = DurableFiles.read(File(directory, "qq.json"))?.optString("version")?.takeIf { it.isNotBlank() }
            ?: pinnedQqVersion
    private val compatibilityDigest by lazy {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        for (name in listOf("guest_compat.c", "proc_locks.py", "guest-compat"))
            context.assets.open("runtime/desktop/$name").use { digest.update(it.readBytes()) }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun configuration(): DesktopConfiguration {
        val desktopMarker = DurableFiles.read(marker)
        val installed = desktopMarker?.optInt("schemaVersion") == 1 &&
            desktopMarker.optString("compatibilitySHA256") == compatibilityDigest &&
            File(directory, "libguest-compat.so").isFile &&
            !File(marker.path.removeSuffix(".json") + ".pending").exists() &&
            listOf("Xvfb", "xauth", "fluxbox", "feh", "x11vnc", "websockify", "tmux", "xdpyinfo", "dbus-run-session", "gcc", "g++", "make", "python3", "curl").all {
                File(runtime.rootfs, "usr/bin/$it").isFile
            } && File(runtime.rootfs, "usr/share/novnc/vnc.html").isFile
        val qqMarker = DurableFiles.read(File(directory, "qq.json"))
        val qqPresent = qqMarker?.optInt("schemaVersion") == 1 && File(directory, "qq/opt/QQ/qq").isFile
        // Verified builds are complete releases, so the mirror 3.2.32 must not be flagged as outdated;
        // only a build below the oldest verified one is worth an update prompt.
        val qqBuild = qqMarker?.optString("version").orEmpty().substringAfterLast('-').toIntOrNull() ?: 0
        return DesktopConfiguration(installed, qqPresent, qqPresent &&
            QqVersionPolicy.isUpdateAvailable(qqMarker?.optString("version"), VERIFIED_QQ_BUILDS))
    }

    fun desired() = preferences.getBoolean("desired_desktop", false)
    fun qqDesired() = preferences.getBoolean("desired_desktop_qq", false)
    fun setDesired(value: Boolean) { check(preferences.edit().putBoolean("desired_desktop", value).commit()) }
    fun setQqDesired(value: Boolean) { check(preferences.edit().putBoolean("desired_desktop_qq", value).commit()) }
    fun lanEnabled() = preferences.getBoolean("desktop_lan", false)
    fun lanPort() = preferences.getInt("desktop_lan_port", 6082)
    fun saveLan(enabled: Boolean, port: Int) {
        require(port in 1024..65535 && port !in listOf(5920, 6081))
        check(preferences.edit().putBoolean("desktop_lan", enabled).putInt("desktop_lan_port", port).commit())
    }

    fun prepareAssets() {
        directory.mkdirs(); Os.chmod(directory.path, 448)
        for (name in listOf("sources.json", "install.py", "desktop.sh", "qq.sh", "lan.sh", "processes.py", "window_focus.py", "guest_compat.c", "proc_locks.py", "guest-compat")) {
            val contents = context.assets.open("runtime/desktop/$name").use { it.readBytes() }
            val target = File(directory, name)
            if (!target.isFile || !target.readBytes().contentEquals(contents)) {
                val staged = File(directory, "$name.new")
                staged.writeBytes(contents); Os.chmod(staged.path, 448); Os.rename(staged.path, target.path)
            }
        }
    }

    /** Validate user-provided startup settings before interrupting a running QQ. */
    internal suspend fun qqProfileFingerprint(): String? {
        prepareAssets()
        val result = runtime.execute("/usr/bin/python3", "$GUEST/guest-compat", "profile-status", timeoutSeconds = 15)
        val status = result.output.lineSequence().mapNotNull { line ->
            runCatching { JSONObject(line) }.getOrNull()?.takeIf { it.has("status") }
        }.lastOrNull()
        if (result.exitCode == 0) when (status?.optString("status")) {
            "absent" -> return null
            "ready" -> status.optString("fingerprint").takeIf { it.matches(Regex("[a-f0-9]{64}")) }?.let { return it }
            "missing-library" -> throw LocalizedStateException(AppText.get(R.string.qq_profile_library_missing))
        }
        throw LocalizedStateException(AppText.get(R.string.qq_profile_invalid))
    }

    suspend fun recoverProcesses(role: String, session: String? = null) {
        require(role in listOf("desktop", "qq", "lan"))
        if (!File(runtime.rootfs, "usr/bin/python3").isFile ||
            !File(directory, "processes").isDirectory && !File(directory, "logs").isDirectory) return
        prepareAssets()
        val command = listOf("/usr/bin/python3", "$GUEST/processes.py", "cleanup", role) +
            (session?.let { listOf("--session", it) } ?: emptyList())
        val result = runtime.execute(*command.toTypedArray(), timeoutSeconds = 20)
        RuntimeStore.log(context, LogCategory.DESKTOP).append(SecretRedactor.redact(result.output.trim()).take(4096))
        checkLocalized(result.exitCode == 0) { AppText.get(R.string.desktop_process_recovery_failed) }
    }

    suspend fun install(progress: (String) -> Unit) = withContext(Dispatchers.IO) { coroutineScope {
        val started = android.os.SystemClock.elapsedRealtime()
        val phase = AtomicReference(AppText.get(R.string.qq_preparing_bundled))
        fun publish() {
            val elapsed = (android.os.SystemClock.elapsedRealtime() - started) / 1000
            progress(AppText.get(R.string.qq_desktop_elapsed, phase.get(), elapsed / 60, elapsed % 60))
        }
        fun report(value: String) { phase.set(value); publish() }
        val heartbeat = launch { while (isActive) { delay(1000); publish() } }
        try {
            checkLocalized(runtime.abi == "arm64-v8a") { AppText.get(R.string.desktop_arm64) }
            checkLocalized(File(runtime.rootfs, ".astrbot-bootstrap.json").isFile) { AppText.get(R.string.cpolar_initialize_first) }
            prepareAssets()
            publish()
            if (DesktopInstallStore.state.value.let { it.active && it.kind == "desktop" }) DesktopInstallStore.phase(DesktopInstallStage.INSTALLING)
            // A preconfigured snapshot is only ever applied to bootstrap staging.
            // Probe its exact package state before deciding whether to copy .debs.
            val bundleDirectory = File(directory, "bundled-packages").apply { mkdirs() }
            context.assets.open("desktop-packages/$abiName/manifest.json").use {
                val atomic = android.util.AtomicFile(File(bundleDirectory, "manifest.json"))
                val stream = atomic.startWrite()
                try { it.copyTo(stream); atomic.finishWrite(stream) }
                catch (failure: Throwable) { atomic.failWrite(stream); throw failure }
            }
            val activated = runInstaller("activate", 180, ::report)
            if (activated == 75) {
                checkLocalized(StatFs(context.filesDir.path).availableBytes >= 1024L * 1024 * 1024) { AppText.get(R.string.desktop_space) }
                prepareBundledPackages(::report)
                checkLocalized(runInstaller("dependencies", 1200, ::report) == 0) { AppText.get(R.string.desktop_install_failed) }
            } else checkLocalized(activated == 0) { AppText.get(R.string.desktop_install_failed) }
            checkLocalized(configuration().installed) { AppText.get(R.string.desktop_install_failed) }
            DurableFiles.delete(File(directory, "bundled-packages"))
            report(AppText.get(R.string.qq_desktop_access))
            prepareAccess()
            val commands = runtime.execute("/bin/bash", "-lc",
                "ln -sfn '$GUEST/desktop.sh' /usr/local/bin/desktop-start; ln -sfn '$GUEST/qq.sh' /usr/local/bin/qq-desktop; ln -sfn '$GUEST/guest-compat' /usr/local/bin/guest-compat")
            checkLocalized(commands.exitCode == 0) { AppText.get(R.string.desktop_install_failed) }
        } finally { heartbeat.cancelAndJoin() }
    } }

    private suspend fun prepareBundledPackages(progress: (String) -> Unit) {
        val base = "desktop-packages/$abiName"
        val bundle = runCatching { context.assets.open("$base/manifest.json").bufferedReader().use { JSONObject(it.readText()) } }
            .getOrElse { throw io.astrbot.android.LocalizedStateException(AppText.get(R.string.qq_bundle_missing), it) }
        checkLocalized(bundle.getString("architecture") == "arm64" && bundle.getInt("schemaVersion") == 1) { AppText.get(R.string.qq_bundle_missing) }
        val packages = bundle.getJSONArray("packages")
        val targetDirectory = File(directory, "bundled-packages").apply { mkdirs() }
        for (index in 0 until packages.length()) {
            currentCoroutineContext().ensureActive()
            val item = packages.getJSONObject(index)
            progress(AppText.get(R.string.qq_desktop_copy, index + 1, packages.length(), item.getString("name")))
            val name = item.getString("file")
            checkLocalized(name.matches(Regex("[A-Za-z0-9.+_~:%-]+\\.deb"))) { AppText.get(R.string.qq_bundle_missing) }
            val target = File(targetDirectory, name)
            if (target.length() == item.getLong("bytes") && CpolarRepository.digest(target) == item.getString("sha256")) continue
            val staged = File(targetDirectory, "$name.part")
            try {
                context.assets.open("$base/$name").use { input -> staged.outputStream().use { input.copyTo(it) } }
                checkLocalized(staged.length() == item.getLong("bytes") && CpolarRepository.digest(staged) == item.getString("sha256")) { AppText.get(R.string.qq_bundle_missing) }
                Os.rename(staged.path, target.path)
            } finally { staged.delete() }
        }
        DurableFiles.write(File(targetDirectory, "manifest.json"), bundle)
    }

    private val abiName get() = runtime.abi

    suspend fun prepareAccess() = withContext(Dispatchers.IO) {
        prepareAssets()
        val secret = File(directory, "password")
        if (!secret.isFile || !File(directory, "vnc.passwd").isFile) {
            val alphabet = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            val random = SecureRandom()
            val password = buildString { repeat(8) { append(alphabet[random.nextInt(alphabet.length)]) } }
            val result = runtime.execute("/usr/bin/x11vnc", "-storepasswd", password, "$GUEST/vnc.passwd")
            checkLocalized(result.exitCode == 0) { AppText.get(R.string.desktop_access_failed) }
            secret.writeText(password); Os.chmod(secret.path, 384)
            Os.chmod(File(directory, "vnc.passwd").path, 384)
        }
        if (!File(directory, "Xauthority").isFile) {
            val cookie = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            val result = runtime.execute("/usr/bin/xauth", "-f", "$GUEST/Xauthority", "add", ":20", ".", cookie)
            checkLocalized(result.exitCode == 0) { AppText.get(R.string.desktop_access_failed) }
            Os.chmod(File(directory, "Xauthority").path, 384)
        }
    }

    fun password(): String = File(directory, "password").readText().trim().also { require(it.length == 8) }

    suspend fun installQq(progress: (String) -> Unit) = withContext(Dispatchers.IO) {
        checkLocalized(configuration().installed) { AppText.get(R.string.desktop_install_first) }
        checkLocalized(StatFs(context.filesDir.path).availableBytes >= 1024L * 1024 * 1024) { AppText.get(R.string.desktop_qq_space) }
        prepareAssets()
        val spec = source.getJSONObject("qq")
        val archive = File(directory, "download.deb")
        val resume = File(directory,"download-source.json")
        // Offline first: a deb shipped inside the APK, then a deb dropped into the desktop
        // workspace by the user. Network sources are only tried when neither exists.
        val bundled = bundledQqDeb()
        if (bundled != null) {
            progress(AppText.get(R.string.desktop_qq_bundled))
            archive.delete()
            context.assets.open("runtime/desktop/qq/$bundled").use { input ->
                archive.outputStream().use { output -> input.copyTo(output) }
            }
            if (plausibleDeb(archive)) {
                installQqArchive(progress)
                DurableFiles.removeRecord(resume)
                return@withContext
            }
            archive.delete()
            RuntimeStore.log(context, LogCategory.DESKTOP).append("[QQ] bundled asset rejected by the deb shape check")
        }
        val local = File(directory, "qq-local.deb")
        if (local.isFile && plausibleDeb(local)) {
            progress(AppText.get(R.string.desktop_qq_local))
            local.copyTo(archive, overwrite = true)
            installQqArchive(progress)
            DurableFiles.removeRecord(resume)
            return@withContext
        }
        val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.MINUTES).followRedirects(true).build()
        try {
            progress(AppText.get(R.string.desktop_qq_downloading))
            val pinned = QqSource(spec.getString("url"), spec.getLong("bytes"), spec.getString("sha256"))
            // Primary pinned source first (3.2.32-51802 mirror), then official backup sources
            // declared in sources[], then hosts discovered from the official release page.
            val candidates = (listOf(pinned) + qqMirrorSources() + qqReleaseSources()).distinctBy { it.url }
            var attempts = 0
            var lastError: String? = null
            var chosen: QqSource? = null
            for (candidate in candidates) {
                attempts++
                try {
                    val resolved = probeQqSource(client, candidate)
                    // Resume only inside one known digest; a different build starts from a clean file.
                    if (candidate.sha256 == null || DurableFiles.read(resume)?.optString("sha256") != candidate.sha256) archive.delete()
                    if (archive.length() > requireNotNull(resolved.bytes)) archive.delete()
                    // The guest installer re-checks this digest, so it must describe the file on disk.
                    DurableFiles.write(resume, JSONObject().put("sha256", candidate.sha256 ?: JSONObject.NULL)
                        .put("bytes", resolved.bytes).put("version", candidate.version ?: JSONObject.NULL)
                        .put("url", candidate.url))
                    DesktopDownload.download(client, resolved.url, archive, requireNotNull(resolved.bytes))
                    DesktopInstallStore.phase(DesktopInstallStage.VERIFYING)
                    // A published digest must hold for the whole file; a rotated official build with no
                    // known digest is only shape-checked here and fully verified inside the guest.
                    val verified = if (candidate.sha256 != null)
                        archive.length() == resolved.bytes && CpolarRepository.digest(archive) == candidate.sha256
                    else plausibleDeb(archive)
                    if (verified) { chosen = candidate; break }
                    lastError = AppText.get(R.string.desktop_integrity_failed)
                    archive.delete()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (stopped: DesktopInstallStopped) {
                    throw stopped
                } catch (failure: Throwable) {
                    archive.delete()
                    lastError = failure.message
                    RuntimeStore.log(context, LogCategory.DESKTOP).append("[QQ] source failed: ${candidate.url} (${failure.message})")
                }
            }
            checkLocalized(chosen != null) {
                AppText.get(R.string.desktop_qq_sources_failed, attempts, lastError ?: AppText.get(R.string.desktop_download_failed))
            }
            chosen?.takeIf { it.sha256 != null }?.let { picked ->
                RuntimeStore.log(context, LogCategory.DESKTOP).append("[QQ] verified ${picked.sha256} from ${picked.url}")
            }
            DesktopInstallStore.phase(DesktopInstallStage.INSTALLING)
            progress(AppText.get(R.string.desktop_qq_unpacking))
            rejectReason = null
            val exit = runInstaller("qq", 600)
            checkLocalized(exit == 0 && configuration().qqInstalled) { qqFailure(exit) }
            archive.delete(); DurableFiles.removeRecord(resume)
        } finally {
            client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll()
        }
    }

    /** Install a user-supplied arm64 deb through the same guest installer, without downloading. */
    suspend fun installQqArchive(progress: (String) -> Unit) = withContext(Dispatchers.IO) {
        checkLocalized(configuration().installed) { AppText.get(R.string.desktop_install_first) }
        checkLocalized(StatFs(context.filesDir.path).availableBytes >= 1024L * 1024 * 1024) { AppText.get(R.string.desktop_qq_space) }
        prepareAssets()
        val archive = File(directory, "download.deb")
        // A locally supplied package has no published digest: drop any expectation left by a download.
        DurableFiles.removeRecord(File(directory, "download-source.json"))
        checkLocalized(archive.isFile && plausibleDeb(archive)) { AppText.get(R.string.desktop_qq_deb_invalid) }
        DesktopInstallStore.phase(DesktopInstallStage.INSTALLING)
        progress(AppText.get(R.string.desktop_qq_unpacking))
        rejectReason = null
        val exit = runInstaller("qq", 600)
        checkLocalized(exit == 0 && configuration().qqInstalled) { qqFailure(exit) }
        archive.delete()
    }

    /** Copy a picked .deb into the desktop workspace, bounded by the same size window. */
    suspend fun stageQqDeb(uri: android.net.Uri): File = withContext(Dispatchers.IO) {
        val target = File(directory, "download.deb")
        val staged = File(directory, "download.deb.part")
        staged.delete()
        target.parentFile?.mkdirs()
        try {
            val input = checkNotNull(context.contentResolver.openInputStream(uri)) { AppText.get(R.string.desktop_qq_deb_invalid) }
            input.use { source ->
                java.io.FileOutputStream(staged).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = source.read(buffer)
                        if (count < 0) break
                        total += count
                        checkLocalized(total <= MAX_QQ_BYTES) { AppText.get(R.string.desktop_qq_deb_invalid) }
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            checkLocalized(staged.renameTo(target)) { AppText.get(R.string.desktop_qq_deb_invalid) }
            target
        } finally { staged.delete() }
    }

    /** A download candidate; [sha256] is present whenever the exact bytes are known in advance. */
    private data class QqSource(val url: String, val bytes: Long?, val sha256: String? = null, val version: String? = null)

    /**
     * Range probe: follows redirects, requires a 200/206 answer and a size inside the arm64
     * Linux QQ window, and returns the final URL plus the authoritative total length.
     */
    private fun probeQqSource(client: OkHttpClient, candidate: QqSource): QqSource {
        val request = Request.Builder().url(candidate.url).header("Range", "bytes=0-0").build()
        client.newCall(request).execute().use { response ->
            if (response.code != 200 && response.code != 206) throw java.io.IOException("HTTP ${response.code}")
            val total = response.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                ?: response.header("Content-Length")?.toLongOrNull()
                ?: candidate.bytes
                ?: throw java.io.IOException("size unknown")
            if (total !in MIN_QQ_BYTES..MAX_QQ_BYTES) throw java.io.IOException("implausible size $total")
            if (candidate.bytes != null && total != candidate.bytes) throw java.io.IOException("size changed: $total != ${candidate.bytes}")
            return QqSource(response.request.url.toString(), total, candidate.sha256)
        }
    }

    /** Tencent publishes the current arm64 file name; the same path is served by several hosts. */
    private fun qqReleaseSources(): List<QqSource> = runCatching {
        val probe = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS).followRedirects(true).build()
        try {
            val body = probe.newCall(Request.Builder().url(qqReleasePage).build()).execute().use { response ->
                if (response.isSuccessful) response.body?.string() else null
            } ?: return emptyList()
            val file = Regex("\"armDownloadUrl\"\\s*:\\s*\\{[^}]*\"deb\"\\s*:\\s*\"([^\"]+)\"")
                .find(body)?.groupValues?.get(1) ?: return emptyList()
            val name = file.substringAfterLast('/')
            QQ_HOSTS.map { QqSource("$it/qqfile/qq/QQNT/Linux/$name", null, null) }
        } finally {
            probe.dispatcher.executorService.shutdown()
            probe.connectionPool.evictAll()
        }
    }.getOrDefault(emptyList())

    /** Mirrors declared in sources.json; each one carries the digest of the exact package it serves. */
    private fun qqMirrorSources(): List<QqSource> = runCatching {
        val array = source.getJSONObject("qq").optJSONArray("sources") ?: return emptyList()
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val url = item.optString("url")
            val sha = item.optString("sha256")
            if (url.isBlank() || sha.length != 64) return@mapNotNull null
            QqSource(url, item.optLong("bytes").takeIf { it >= MIN_QQ_BYTES }, sha,
                item.optString("version").takeIf { it.isNotBlank() })
        }
    }.getOrDefault(emptyList())

    /** A deb optionally shipped in the APK under assets/runtime/desktop/qq/. */
    private fun bundledQqDeb(): String? = runCatching {
        context.assets.list("runtime/desktop/qq")?.firstOrNull { it.endsWith(".deb") }
    }.getOrNull()

    /** A real deb starts with the ar magic; Tencent's error pages are a few hundred bytes. */
    private fun plausibleDeb(archive: File): Boolean {
        if (archive.length() !in MIN_QQ_BYTES..MAX_QQ_BYTES) return false
        return runCatching {
            archive.inputStream().use { input ->
                val magic = ByteArray(8)
                var read = 0
                while (read < magic.size) {
                    val count = input.read(magic, read, magic.size - read)
                    if (count < 0) break
                    read += count
                }
                read == magic.size && String(magic, 0, read) == "!<arch>\n"
            }
        }.getOrDefault(false)
    }

    /** The guest installer exits with 65 when it refuses a package; the reason is already localized. */
    private fun qqFailure(exitCode: Int): String {
        val reason = rejectReason
        return if (exitCode == 65 && !reason.isNullOrBlank()) AppText.get(R.string.desktop_qq_deb_rejected, reason)
        else AppText.get(R.string.desktop_qq_failed)
    }

    private suspend fun runInstaller(mode: String, seconds: Long, progress: ((String) -> Unit)? = null): Int = coroutineScope {        val process = runtime.processBuilder("/usr/bin/python3", "$GUEST/install.py", mode).start()
        var packageTotal = 0
        val unpacked = mutableSetOf<String>()
        val configured = mutableSetOf<String>()
        val packageLine = Regex("^(Unpacking|Setting up|Processing triggers for) ([A-Za-z0-9.+:~-]+)(?: |$)")
        val output = launch(Dispatchers.IO) {
            runCatching { process.inputStream.bufferedReader().useLines { lines -> lines.forEach {
                if (it.startsWith("ASTRBOT_TRANSFER ")) runCatching {
                    DesktopInstallStore.guestProgress(JSONObject(it.removePrefix("ASTRBOT_TRANSFER ")))
                } else if (it.startsWith("ASTRBOT_DESKTOP ")) runCatching {
                    val item = JSONObject(it.removePrefix("ASTRBOT_DESKTOP "))
                    val label = when (item.getString("phase")) {
                        "VERIFYING" -> AppText.get(R.string.qq_desktop_verify, item.getInt("current"), item.getInt("total"), item.getString("package"))
                        "UNPACKING" -> {
                            packageTotal = item.getInt("total")
                            unpacked.clear(); configured.clear()
                            AppText.get(R.string.qq_desktop_install)
                        }
                        "RECOVERING" -> AppText.get(R.string.qq_desktop_recover)
                        "CONFIGURING" -> AppText.get(R.string.qq_desktop_configure)
                        "CHECKING" -> AppText.get(R.string.qq_desktop_check)
                        "COMPATIBILITY" -> AppText.get(R.string.qq_desktop_compat)
                        else -> null
                    }
                    label?.let { labelText -> progress?.invoke(labelText) }
                } else if (it.startsWith("ASTRBOT_QQ_ERROR ")) {
                    rejectReason = runCatching {
                        JSONObject(it.removePrefix("ASTRBOT_QQ_ERROR ")).optString("reason")
                    }.getOrNull()
                    RuntimeStore.log(context, LogCategory.DESKTOP).append("[QQ] rejected: ${rejectReason.orEmpty()}")
                } else {
                    RuntimeStore.log(context, LogCategory.DESKTOP).append(SecretRedactor.redact(it))
                    if (mode == "dependencies") packageLine.find(it)?.let { match ->
                        val name = match.groupValues[2]
                        val label = when (match.groupValues[1]) {
                            "Unpacking" -> { unpacked += name; AppText.get(R.string.qq_desktop_unpack_package, unpacked.size, packageTotal, name) }
                            "Setting up" -> {
                                configured += name
                                if (packageTotal > 0 && configured.size <= packageTotal)
                                    AppText.get(R.string.qq_desktop_configure_package, configured.size, packageTotal, name)
                                else AppText.get(R.string.qq_desktop_configure_name, name)
                            }
                            else -> AppText.get(R.string.qq_desktop_cache, name)
                        }
                        progress?.invoke(label)
                    }
                }
            } } }
        }
        try {
            var remaining = seconds * 1000
            var previous = android.os.SystemClock.elapsedRealtime()
            while (process.isAlive) {
                delay(250)
                val now = android.os.SystemClock.elapsedRealtime()
                if (DesktopInstallStore.state.value.stage != DesktopInstallStage.PAUSED) remaining -= now - previous
                previous = now
                checkLocalized(remaining > 0) { AppText.get(R.string.desktop_install_failed) }
            }
            output.join()
            if (process.exitValue() == 130) throw DesktopInstallStopped()
            process.exitValue()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (process.isAlive) {
                    process.destroy()
                    if (!process.waitFor(8, TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(3, TimeUnit.SECONDS) }
                }
                runCatching { process.inputStream.close() }; output.cancelAndJoin()
            }
        }
    }

    fun uninstall() {
        setDesired(false); setQqDesired(false)
        listOf("qq", "qq.installing", "qq.previous", "qq.json", "download.deb", "download-source.json", "download-control.json", "qq-runtime", "libguest-compat.so", "libguest-compat.so.new", "compat-profile.json").forEach { DurableFiles.delete(File(directory, it)) }
        DurableFiles.delete(marker)
        for ((name, script) in listOf("desktop-start" to "desktop.sh", "qq-desktop" to "qq.sh", "guest-compat" to "guest-compat")) {
            val link = File(runtime.rootfs, "usr/local/bin/$name")
            if (runCatching { Os.readlink(link.path) }.getOrNull() == "$GUEST/$script") link.delete()
        }
    }

    fun uninstallQq() {
        setQqDesired(false)
        listOf("qq", "qq.installing", "qq.previous", "qq.json", "download.deb", "download-source.json", "download-control.json", "qq-runtime")
            .forEach { DurableFiles.delete(File(directory, it)) }
    }

    fun diagnosticTail(): String = buildString {
        append(RuntimeStore.log(context, LogCategory.DESKTOP).tail())
        listOf("xvfb", "fluxbox", "vnc", "novnc").forEach { name ->
            val file = File(directory, "logs/$name.log")
            if (file.isFile && file.length() <= 2 * 1024 * 1024) {
                append("\n[$name]\n").append(SecretRedactor.redact(readLogTail(file, 8000)))
            }
        }
    }.let { SecretRedactor.redact(it) }.takeLast(60000)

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

    companion object {
        const val GUEST = "/manager/extensions/desktop"
        const val WEB_UI_URL = "http://127.0.0.1:6081/vnc.html?resize=scale&autoconnect=true"
        const val TERMINAL_ENVIRONMENT = "export DISPLAY=:20 XAUTHORITY=$GUEST/Xauthority HOME=$GUEST/qq-home XDG_CONFIG_HOME=$GUEST/qq-home/.config XDG_DATA_HOME=$GUEST/qq-home/.local/share XDG_CACHE_HOME=$GUEST/qq-home/.cache"
        /** Linux QQ arm64 debs are ~200 MiB; anything outside this window is an error page. */
        internal const val MIN_QQ_BYTES = 100L * 1024 * 1024
        internal const val MAX_QQ_BYTES = 600L * 1024 * 1024
        /** QQ builds this integration has been verified against: 3.2.32-51802, 3.2.34-53644, 3.2.36-55539/55723. */
        internal val VERIFIED_QQ_BUILDS = setOf(51802, 53644, 55539, 55723)
        /** Tencent serves the same release file from all of these official hosts. */
        private val QQ_HOSTS = listOf("https://dldir1v6.qq.com", "https://dldir1.qq.com", "https://qqdl.gtimg.cn")
    }
}
