package io.astrbot.android

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.astrbot.android.core.AiThinkingStrength
import io.astrbot.android.runtime.AiSecurityRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun AiSecuritySettings(context: Context, onMessage: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val repo = remember { AiSecurityRepository(context) }
    var selected by remember { mutableStateOf(repo.strength()) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var notes by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(selected) {
        notes = withContext(Dispatchers.IO) { repo.modelNotes(selected) }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ManagerSection("AI 思考强度（全局，默认高）") {
            Text("所有聊天（私聊/群聊）统一继承，不因会话类型降低；智能参与的“是否该接话”判断同样使用全局强度。按模型能力映射，不支持参数的模型不会写入字段，避免 400。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AiThinkingStrength.entries.forEach { option ->
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !busy) { selected = option }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected == option, onClick = { if (!busy) selected = option })
                    Spacer(Modifier.width(8.dp))
                    Text(option.label, style = MaterialTheme.typography.bodyMedium)
                }
            }
            ManagerActionButton(if (busy) "正在应用…" else "保存并应用思考强度", {
                if (!busy) {
                    scope.launch {
                        busy = true
                        notice = null
                        val result = repo.setThinkingStrength(selected)
                        val feedback = result.getOrElse {
                            if (it is SavedRestartFailure) it.message.orEmpty()
                            else "保存失败：${it.message ?: it.javaClass.simpleName}"
                        }
                        notice = feedback
                        onMessage(feedback)
                        notes = repo.modelNotes(selected)
                        busy = false
                    }
                }
            }, Modifier.fillMaxWidth(), ActionTone.PRIMARY, enabled = !busy)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            Text("修改思考强度需要重写 AstrBot 模型配置：AstrBot 运行中会自动停止、写入并重启使配置生效；未运行则在下次启动生效。高思考会增加延迟与费用。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("映射：OpenAI 兼容仅对 o1/o3/o4/gpt-5/codex 等确认支持的模型写 custom_extra_body.reasoning_effort；Anthropic 新模型写 anth_thinking_config(type=adaptive, effort)，旧 Claude 降级为 anth_thinking_config.budget（高 3072/中 2048/低 1024）；Gemini 2.5 写 gm_thinking_config.budget（高 8192/中 4096/低 1024/关闭 0，Pro 关闭最低 128），Gemini 3 写 gm_thinking_config.level（关闭=MINIMAL，3.7 降级 LOW）；Ollama 仅强制 ollama_disable_thinking=false，强度由模型自身决定。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (notes.isEmpty()) {
                Text("尚未读取到模型配置；保存或启动 AstrBot 后可查看每个模型的映射结果。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text("当前模型映射结果", style = MaterialTheme.typography.titleSmall)
                notes.forEach { line ->
                    Text("· $line", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        ManagerSection("AI 安全（默认拒绝）") {
            listOf(
                "AI 不能安装应用、不能修改系统设置、不能读取短信/通讯录/定位，也不能访问本 App 外部存储之外的数据。",
                "AI 不能控制屏幕、点击/输入或调用设备桥；android-device 仅用户在 App 终端手动执行可用，即使设备访问已开启，AstrBot/AI 调用会被拒绝标志拦截。",
                "AI 不能执行系统命令、代码执行或写入文件；缺失配置默认写入 computer_use_runtime=none 等安全值，已有用户配置字段不静默覆盖，且每次请求都会被安全插件剥离危险工具；不提供一键开启危险能力。",
                "升级/启动迁移只补缺失字段：已有 provider、密钥、模型、人格、聊天设置、权限、更新偏好与 QQ 登录态保持不变；不 clear data、不 uninstall。",
                "每次 LLM 请求前由内置安全插件按白名单仅保留聊天、联网搜索、知识库读取工具；命令/代码/文件/安装/主动消息/定时任务/第三方与 MCP 工具一律移除。",
                "群聊智能参与默认先判断是否该接话，判断失败/超时/解析异常一律沉默；不主动发起话题、问候或续聊。",
                "仍存在的风险：PRoot 不是安全边界；第三方插件自身可在 PRoot 中执行代码，安装第三方插件需用户自行评估并自负风险。",
            ).forEach { line ->
                Text("· $line", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
