package io.astrbot.android.core

/** Global AI thinking strength. High is the safe product default for every chat type. */
enum class AiThinkingStrength(val storage: String, val label: String) {
    HIGH("high", "高（默认）"),
    MEDIUM("medium", "中"),
    LOW("low", "低"),
    OFF("off", "关闭");

    companion object {
        fun fromStorage(value: String?): AiThinkingStrength =
            entries.firstOrNull { it.storage == value?.trim()?.lowercase() } ?: HIGH
    }
}

data class AnthropicThinkingPatch(
    val type: String,
    val effort: String,
    val budget: Int,
)

/**
 * Provider/model capability mapping. Only writes a field when the model is known to understand it,
 * so unsupported models never receive an unknown request field that could trigger HTTP 400.
 */
data class ThinkingConfigPatch(
    val supported: Boolean,
    val downgraded: Boolean = false,
    val note: String = "",
    val openAiReasoningEffort: String? = null,
    val removeOpenAiReasoningEffort: Boolean = false,
    val anthropic: AnthropicThinkingPatch? = null,
    val geminiLevel: String? = null,
    val geminiBudget: Int? = null,
    val ollamaDisableThinking: Boolean? = null,
)

object ThinkingStrengthPolicy {
    private val OPENAI_REASONING_MODEL = Regex(
        "^(?:o1|o3|o4|gpt-5|codex)(?:$|[-._])",
        RegexOption.IGNORE_CASE,
    )
    private val ANTHROPIC_ADAPTIVE_MODEL = Regex(
        "claude-(?:(?:opus|sonnet|haiku)-)?(?:4[-.][67]|[5-9](?:[-.]|$))",
        RegexOption.IGNORE_CASE,
    )
    private val ANTHROPIC_BUDGET_MODEL = Regex(
        "claude-(?:3[-.](?:5|7)|(?:(?:opus|sonnet|haiku)-)?4[-.](?:0|1|5))",
        RegexOption.IGNORE_CASE,
    )

    fun evaluate(
        providerType: String,
        provider: String,
        apiBase: String,
        model: String,
        strength: AiThinkingStrength,
    ): ThinkingConfigPatch {
        val type = providerType.trim().lowercase()
        val providerId = provider.trim().lowercase()
        val base = apiBase.trim().lowercase()
        val modelId = model.trim()
        val lowerModel = modelId.lowercase()

        if (providerId == "ollama" || base.contains(":11434") || type.contains("ollama")) {
            return ThinkingConfigPatch(
                supported = true,
                note = "Ollama 保持思考开启（ollama_disable_thinking=false），具体强度由模型自身决定。",
                ollamaDisableThinking = false,
            )
        }

        if (type.contains("anthropic") || providerId == "anthropic" ||
            type.contains("token_plan") || type.contains("kimi_code")
        ) {
            if (ANTHROPIC_ADAPTIVE_MODEL.containsMatchIn(lowerModel)) {
                if (strength == AiThinkingStrength.OFF) {
                    return ThinkingConfigPatch(
                        supported = true,
                        note = "Anthropic adaptive 思考已关闭。",
                        anthropic = AnthropicThinkingPatch("", "", 0),
                    )
                }
                val effort = when (strength) {
                    AiThinkingStrength.HIGH -> "high"
                    AiThinkingStrength.MEDIUM -> "medium"
                    else -> "low"
                }
                return ThinkingConfigPatch(
                    supported = true,
                    note = "Anthropic adaptive 思考（effort=$effort）。",
                    anthropic = AnthropicThinkingPatch("adaptive", effort, 0),
                )
            }
            if (ANTHROPIC_BUDGET_MODEL.containsMatchIn(lowerModel)) {
                if (strength == AiThinkingStrength.OFF) {
                    return ThinkingConfigPatch(
                        supported = true,
                        note = "旧 Claude 模型已关闭思考。",
                        anthropic = AnthropicThinkingPatch("", "", 0),
                    )
                }
                val budget = when (strength) {
                    AiThinkingStrength.HIGH -> 3072
                    AiThinkingStrength.MEDIUM -> 2048
                    else -> 1024
                }
                return ThinkingConfigPatch(
                    supported = true,
                    downgraded = true,
                    note = "旧 Claude 模型不支持 adaptive，已降级为 budget=$budget。",
                    anthropic = AnthropicThinkingPatch("", "", budget),
                )
            }
            return ThinkingConfigPatch(
                supported = false,
                note = "该 Anthropic 模型不支持思考强度配置，保持原配置。",
            )
        }

        if (type.contains("googlegenai") || type.contains("gemini") ||
            providerId == "google" || lowerModel.startsWith("gemini")
        ) {
            if (lowerModel.startsWith("gemini-2.5")) {
                val pro = lowerModel.contains("pro")
                val budget = when (strength) {
                    AiThinkingStrength.HIGH -> 8192
                    AiThinkingStrength.MEDIUM -> 4096
                    AiThinkingStrength.LOW -> 1024
                    AiThinkingStrength.OFF -> if (pro) 128 else 0
                }
                val downgraded = strength == AiThinkingStrength.OFF && pro
                val note = if (downgraded) {
                    "Gemini 2.5 Pro 不支持完全关闭思考，已使用最低 budget=128。"
                } else {
                    "Gemini 2.5 使用 gm_thinking_config.budget=$budget（该系列不使用 level）。"
                }
                return ThinkingConfigPatch(
                    supported = true,
                    downgraded = downgraded,
                    note = note,
                    geminiBudget = budget,
                )
            }
            if (lowerModel.startsWith("gemini-3-") || lowerModel.startsWith("gemini-3.")) {
                var level = when (strength) {
                    AiThinkingStrength.HIGH -> "HIGH"
                    AiThinkingStrength.MEDIUM -> "MEDIUM"
                    AiThinkingStrength.LOW -> "LOW"
                    AiThinkingStrength.OFF -> "MINIMAL"
                }
                var downgraded = false
                if (lowerModel.startsWith("gemini-3.7") && level == "MINIMAL") {
                    // AstrBot's Gemini 3.7 handler rejects MINIMAL and falls back to MEDIUM.
                    level = "LOW"
                    downgraded = true
                }
                val note = if (downgraded) {
                    "Gemini 3.7 不支持 MINIMAL，已降级为 gm_thinking_config.level=LOW。"
                } else {
                    "Gemini 3 使用 gm_thinking_config.level=$level（该系列不使用 budget）。"
                }
                return ThinkingConfigPatch(
                    supported = true,
                    downgraded = downgraded,
                    note = note,
                    geminiLevel = level,
                )
            }
            return ThinkingConfigPatch(
                supported = false,
                note = "该 Gemini 版本不支持思考强度配置，保持原配置。",
            )
        }

        if (type.contains("openai") || type.contains("openai_responses")) {
            if (!OPENAI_REASONING_MODEL.containsMatchIn(lowerModel)) {
                return ThinkingConfigPatch(
                    supported = false,
                    note = "该模型不支持思考强度（未写入 reasoning_effort）。",
                )
            }
            if (strength == AiThinkingStrength.OFF) {
                return ThinkingConfigPatch(
                    supported = true,
                    note = "OpenAI 兼容 reasoning_effort 已移除。",
                    removeOpenAiReasoningEffort = true,
                )
            }
            val effort = when (strength) {
                AiThinkingStrength.HIGH -> "high"
                AiThinkingStrength.MEDIUM -> "medium"
                else -> "low"
            }
            return ThinkingConfigPatch(
                supported = true,
                note = "OpenAI 兼容 custom_extra_body.reasoning_effort=$effort。",
                openAiReasoningEffort = effort,
            )
        }

        return ThinkingConfigPatch(
            supported = false,
            note = "该模型提供商类型不支持思考强度配置，保持原配置。",
        )
    }
}
