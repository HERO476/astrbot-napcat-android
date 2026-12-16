package io.github.hero476.astrbot.core.storage

import java.io.File

/**
 * 所有运行时数据都放在应用私有目录下，不申请外部存储权限。
 */
class StorageLayout(filesDir: File) {
    val root: File = filesDir
    val runtimeData: File = File(filesDir, "runtime-data")
    val rootfs: File = File(runtimeData, "phase0-rootfs")
    val rootfsStaging: File = File(runtimeData, "phase0-rootfs.installing")
    val rootfsMarker: File = File(runtimeData, "phase0-rootfs.ready")
    val logDir: File = File(filesDir, "logs/phase0")
    val logFile: File = File(logDir, "runtime.log")
    val configDir: File = File(filesDir, "manager")
    val tmpDir: File = File(filesDir, "tmp")
}
