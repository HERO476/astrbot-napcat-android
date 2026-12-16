package io.github.hero476.astrbot.core.runtime

import android.content.Context
import io.github.hero476.astrbot.core.storage.StorageLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File

class RealGuestProcess(private val process: Process) : GuestProcess {
    override val output: Flow<String> = flow {
        process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line -> emit(line) }
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun awaitExit(): Int = withContext(Dispatchers.IO) { process.waitFor() }

    override fun terminate() {
        runCatching { process.destroy() }
    }

    override fun kill() {
        runCatching { process.destroyForcibly() }
    }
}

/**
 * 使用原生 libproot.so + libprocess-runner.so 在应用私有目录启动 guest 命令。
 * 全部为 arm64-v8a 原生库，不使用转译层。
 */
class ProotGuestLauncher(
    private val context: Context,
    private val layout: StorageLayout,
) : GuestLauncher {
    override suspend fun launch(script: String): GuestProcess = withContext(Dispatchers.IO) {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val prootTmp = File(context.cacheDir, "proot-tmp").apply { mkdirs() }
        val command = buildList {
            add(File(nativeDir, "libprocess-runner.so").absolutePath)
            add(File(nativeDir, "libproot.so").absolutePath)
            add("--kill-on-exit")
            add("--link2symlink")
            add("-0")
            add("-r")
            add(layout.rootfs.absolutePath)
            add("-b"); add("/dev")
            add("-b"); add("/proc")
            add("-b"); add("/sys")
            add("-w"); add("/root")
            add("/usr/bin/env")
            add("-i")
            add("HOME=/root")
            add("USER=root")
            add("TMPDIR=/tmp")
            add("PATH=/manager/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            add("LANG=C.UTF-8")
            add("TERM=xterm-256color")
            add("/bin/sh")
            add("-c")
            add(script)
        }
        val builder = ProcessBuilder(command).apply {
            directory(context.filesDir)
            redirectErrorStream(true)
            environment().apply {
                remove("LD_PRELOAD")
                put("LD_LIBRARY_PATH", nativeDir.absolutePath)
                put("PROOT_LOADER", File(nativeDir, "libproot-loader.so").absolutePath)
                put("PROOT_LOADER_32", File(nativeDir, "libproot-loader32.so").absolutePath)
                put("PROOT_TMP_DIR", prootTmp.absolutePath)
                put("TMPDIR", "/tmp")
                put("HOME", "/root")
                put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
                put("LANG", "C.UTF-8")
                put("TERM", "xterm-256color")
            }
        }
        RealGuestProcess(builder.start())
    }
}
