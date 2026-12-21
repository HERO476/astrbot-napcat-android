package io.astrbot.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class AiModelAutoTestMode { AUTO, MANUAL }

data class AiModelAutoTestProgress(
    val running: Boolean = false,
    val mode: AiModelAutoTestMode = AiModelAutoTestMode.AUTO,
    val total: Int = 0,
    val completed: Int = 0,
    val currentModelId: String? = null,
    val currentLabel: String? = null,
    val lastMessage: String? = null,
)

/**
 * Serial connectivity tester for the AI model page:
 * - automatic mode tests only models without a result that were not auto-tested in this page session;
 * - failed results stay recorded and are never auto-retried in the same session;
 * - manual mode (the supplemental "自动测试" button) retests all models serially on explicit request;
 * - one shared mutex keeps requests strictly sequential even across overlapping triggers.
 */
internal class AiModelAutoTester(
    private val testOne: suspend (ProviderModelItem) -> ProviderTestResult,
    private val testOneManual: (suspend (ProviderModelItem) -> ProviderTestResult)? = null,
    private val labelOf: (ProviderModelItem) -> String = { "${it.sourceId} · ${it.model.ifBlank { it.id }}" },
    private val onProgress: (AiModelAutoTestProgress) -> Unit = {},
) {
    private val mutex = Mutex()
    private val autoAttempted = mutableSetOf<String>()

    internal fun autoAttemptedIds(): Set<String> = synchronized(autoAttempted) { autoAttempted.toSet() }

    /** Lets config/Key changes invalidate old results and put the affected models back into the auto queue. */
    internal fun forgetAttempted(ids: Set<String>) {
        if (ids.isEmpty()) return
        synchronized(autoAttempted) { autoAttempted.removeAll(ids) }
    }

    /** Automatic mode only tests ENABLED models without a result (once per session); disabled models are skipped. */
    suspend fun runAuto(models: List<ProviderModelItem>, testedIds: Set<String>): Int = mutex.withLock {
        val queue = models
            .filter { it.enable && it.id !in testedIds && synchronized(autoAttempted) { it.id !in autoAttempted } }
            .distinctBy { it.id }
        if (queue.isEmpty()) return@withLock 0
        synchronized(autoAttempted) { autoAttempted += queue.map { it.id } }
        runQueue(queue, AiModelAutoTestMode.AUTO)
    }

    /** Explicit manual "自动测试": all models, one by one, ignoring the session auto-attempted set. */
    suspend fun runManual(models: List<ProviderModelItem>): Int = mutex.withLock {
        val queue = models.distinctBy { it.id }
        if (queue.isEmpty()) return@withLock 0
        runQueue(queue, AiModelAutoTestMode.MANUAL)
    }

    private suspend fun runQueue(queue: List<ProviderModelItem>, mode: AiModelAutoTestMode): Int {
        val total = queue.size
        for ((index, model) in queue.withIndex()) {
            onProgress(
                AiModelAutoTestProgress(
                    running = true,
                    mode = mode,
                    total = total,
                    completed = index,
                    currentModelId = model.id,
                    currentLabel = labelOf(model),
                    lastMessage = null,
                ),
            )
            try {
                if (mode == AiModelAutoTestMode.MANUAL) (testOneManual ?: testOne)(model) else testOne(model)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (t: Throwable) {
                // A failed model is recorded by the production test lambda; continue serially.
            }
        }
        val verb = if (mode == AiModelAutoTestMode.AUTO) "自动测试" else "手动测试"
        onProgress(
            AiModelAutoTestProgress(
                running = false,
                mode = mode,
                total = total,
                completed = total,
                lastMessage = "${verb}完成：共 $total 项",
            ),
        )
        return total
    }
}
