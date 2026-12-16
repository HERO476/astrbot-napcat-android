package io.github.hero476.astrbot.core.model

sealed interface RuntimeCommand {
    data object StartTest : RuntimeCommand
    data object Stop : RuntimeCommand
    data object Reset : RuntimeCommand
}

data class OperationOutcome(
    val ok: Boolean,
    val message: String,
)

data class DeviceInfo(
    val supportedAbis: List<String>,
    val androidRelease: String,
    val sdkInt: Int,
    val pageSizeBytes: Int?,
    val deviceModel: String,
) {
    val abiSummary: String
        get() = if (supportedAbis.isEmpty()) "未知（无法读取）" else supportedAbis.joinToString(" / ")

    val pageSizeLabel: String
        get() = when (pageSizeBytes) {
            null -> "未知（无法读取）"
            16384 -> "16384 B (16 KB)"
            else -> "$pageSizeBytes B (${pageSizeBytes / 1024} KB)"
        }

    val is16KbPage: Boolean get() = pageSizeBytes == 16384
}
