package io.astrbot.android

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.astrbot.android.core.LocalEndpoint
import io.astrbot.android.core.SecretRedactor
import io.astrbot.android.runtime.DesktopRepository
import io.astrbot.android.runtime.DesktopStore
import io.astrbot.android.runtime.LogCategory
import io.astrbot.android.runtime.NapCatRepository
import io.astrbot.android.runtime.NapCatStore
import io.astrbot.android.runtime.RuntimeService
import io.astrbot.android.runtime.RuntimeStore
import kotlinx.coroutines.*

/**
 * Local noVNC client. Credentials stay out of URLs, browser storage and logs.
 * The recovery overlay stays visible until noVNC reports a real WebSocket/VNC
 * connection; a blank/black page therefore shows explicit status, retry and logs.
 */
class DesktopWebUiActivity : LocalizedActivity() {
    private lateinit var webView: WebView
    private lateinit var scale: BrowserScale
    private lateinit var progress: ProgressBar
    private lateinit var recovery: LinearLayout
    private lateinit var message: TextView
    private lateinit var retry: Button
    private lateinit var logsButton: Button
    private lateinit var statusText: TextView
    private val endpoint = LocalEndpoint(6081)
    private var pageDeadline: Job? = null
    private var connectDeadline: Job? = null
    private var loading = false
    private var pageLoaded = false
    private var failure = false
    private var failureDetail = ""
    private var noVncState = "loading"
    private var noVncDetail = ""
    private var webMessagesSupported = false
    private var diagnosticsLoading = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scale = BrowserScale(this, "desktop")
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        val dark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val foreground = android.graphics.Color.parseColor(if (dark) "#E9EBF1" else "#202536")
        val background = android.graphics.Color.parseColor(if (dark) "#1B1F28" else "#FFFFFF")
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setBackgroundColor(background)
        }
        val toolbar = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        fun icon(label: String, drawable: Int, action: (ImageButton) -> Unit) = ImageButton(this).apply {
            contentDescription = label; setImageResource(drawable)
            imageTintList = android.content.res.ColorStateList.valueOf(foreground)
            val attribute = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, attribute, true)
            setBackgroundResource(attribute.resourceId); setPadding(dp(13), dp(13), dp(13), dp(13))
            setOnClickListener { action(this) }
            toolbar.addView(this, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        icon(AppText.get(R.string.ui_back), R.drawable.ic_back) { onBackPressedDispatcher.onBackPressed() }
        val heading = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        heading.addView(TextView(this).apply {
            text = AppText.get(R.string.desktop_name); textSize = 16f; setTextColor(foreground)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        statusText = TextView(this).apply { text = endpoint.origin; textSize = 11f; setTextColor(foreground) }
        heading.addView(statusText)
        toolbar.addView(heading, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        icon(AppText.get(R.string.ui_refresh), R.drawable.ic_restart) { reload() }
        icon(AppText.get(R.string.ui_close), R.drawable.ic_close) { finish() }
        icon(AppText.get(R.string.ui_more_actions), R.drawable.ic_more) { anchor ->
            PopupMenu(this, anchor).apply {
                menu.add(0, 1, 0, AppText.get(R.string.ui_page_zoom_b29fc, scale.percent))
                menu.add(0, 2, 1, AppText.get(R.string.ui_open_in_browser))
                menu.add(0, 3, 2, "刷新二维码 / 重连 VNC")
                menu.add(0, 4, 3, "聚焦 QQ 登录窗口")
                menu.add(0, 5, 4, "查看诊断日志")
                setOnMenuItemClickListener {
                    when (it.itemId) {
                        1 -> scale.choose(webView)
                        2 -> openExternal(DesktopRepository.WEB_UI_URL)
                        3 -> reload()
                        4 -> {
                            lifecycleScope.launch {
                                val result = runCatching { RuntimeService.command(this@DesktopWebUiActivity, "napcat-focus-window") }
                                if (result.isFailure) toast(this@DesktopWebUiActivity, result.exceptionOrNull()?.message ?: "QQ 登录窗口尚未出现")
                                reload()
                            }
                        }
                        5 -> showDiagnostics()
                    }
                    true
                }
                show()
            }
        }
        layout.addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60)))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { visibility = View.GONE }
        layout.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))
        val content = FrameLayout(this)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            isVerticalScrollBarEnabled = false; isHorizontalScrollBarEnabled = false
            webMessagesSupported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
            if (webMessagesSupported) {
                WebViewCompat.addWebMessageListener(this, "CompanionNoVnc", setOf(endpoint.origin)) { _, message, sourceOrigin, isMainFrame, _ ->
                    if (isMainFrame && endpoint.acceptsNavigation(sourceOrigin.toString())) {
                        val data = message.data
                        if (data != null && data.length <= 512) {
                            val json = runCatching { org.json.JSONObject(data) }.getOrNull()
                            if (json != null) {
                                val state = json.optString("state")
                                val detail = json.optString("detail")
                                runOnUiThread {
                                    val current = this@DesktopWebUiActivity.webView.url.orEmpty()
                                    if (endpoint.acceptsNavigation(current)) handleNoVncState(state, detail)
                                }
                            }
                        }
                    }
                }
            } else {
                addJavascriptInterface(object {
                    @JavascriptInterface
                    fun onState(state: String, detail: String, origin: String, topFrame: Boolean) {
                        if (!topFrame || origin != endpoint.origin) return
                        runOnUiThread {
                            val current = this@DesktopWebUiActivity.webView.url.orEmpty()
                            if (endpoint.acceptsNavigation(current)) handleNoVncState(state, detail)
                        }
                    }
                }, "CompanionNoVnc")
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (endpoint.acceptsNavigation(request.url.toString())) return false
                    if (request.isForMainFrame && request.hasGesture()) openExternal(request.url.toString())
                    return true
                }
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    if (url != null && !endpoint.acceptsNavigation(url)) return
                    failure = false; failureDetail = ""; loading = true; pageLoaded = false
                    noVncState = "loading"; noVncDetail = ""
                    pageDeadline?.cancel(); connectDeadline?.cancel()
                    pageDeadline = lifecycleScope.launch {
                        delay(45000)
                        if (!pageLoaded && !failure) showFailure("noVNC 页面加载超时")
                    }
                    updateRecovery()
                }
                override fun onPageCommitVisible(view: WebView, url: String?) { committed(view) }
                override fun onPageFinished(view: WebView, url: String?) {
                    committed(view)
                    startConnectDeadline()
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) showFailure("页面加载失败：${error.description}")
                }
                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    if (request.isForMainFrame) showFailure("noVNC 返回 HTTP ${response.statusCode}")
                }
                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: android.net.http.SslError) {
                    handler.cancel(); showFailure("noVNC SSL 校验失败")
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, value: Int) {
                    this@DesktopWebUiActivity.progress.progress = value
                    this@DesktopWebUiActivity.progress.visibility = if (value < 100 && !failure) View.VISIBLE else View.GONE
                }
                override fun onPermissionRequest(request: PermissionRequest) { request.deny() }
            }
        }
        scale.attach(webView)
        content.addView(webView, FrameLayout.LayoutParams(-1, -1))
        recovery = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24)); setBackgroundColor(background)
        }
        message = TextView(this).apply { setTextColor(foreground); gravity = android.view.Gravity.CENTER; textSize = 15f }
        recovery.addView(message, LinearLayout.LayoutParams(-1, -2))
        retry = Button(this).apply {
            setOnClickListener { retryAction() }
        }
        recovery.addView(retry, LinearLayout.LayoutParams(-2, -2))
        logsButton = Button(this).apply {
            text = "查看诊断日志"
            setOnClickListener { showDiagnostics() }
        }
        recovery.addView(logsButton, LinearLayout.LayoutParams(-2, -2))
        content.addView(recovery, FrameLayout.LayoutParams(-1, -1))
        layout.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(layout)
        savedInstanceState?.getBundle("browser")?.let { webView.restoreState(it) }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (recovery.visibility != View.VISIBLE && webView.canGoBack()) webView.goBack() else finish()
            }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DesktopStore.state.collect { state ->
                        if (!state.running) {
                            pageLoaded = false; loading = false; noVncState = "loading"; noVncDetail = ""
                            connectDeadline?.cancel(); webView.stopLoading()
                        }
                        if (state.webUiReady && !pageLoaded && !loading && !failure) reload()
                        updateRecovery()
                    }
                }
                launch { NapCatStore.state.collect { updateRecovery() } }
            }
        }
        updateRecovery()
    }

    private fun committed(view: WebView) {
        if (failure || !endpoint.acceptsNavigation(view.url.orEmpty())) return
        pageLoaded = true; loading = false
        pageDeadline?.cancel()
        scale.apply(view)
        injectNoVncScript(view)
        updateRecovery()
    }

    private fun handleNoVncState(state: String, detail: String) {
        val normalized = state.lowercase().take(24)
        if (noVncState != normalized || noVncDetail != detail) {
            noVncState = normalized
            noVncDetail = detail.take(200)
            log("[noVNC] state=$normalized${if (noVncDetail.isNotBlank()) " detail=$noVncDetail" else ""}")
        }
        when (normalized) {
            "connected" -> {
                failure = false; failureDetail = ""; connectDeadline?.cancel()
                if (progress.visibility == View.VISIBLE) progress.visibility = View.GONE
            }
            "empty" -> {
                failure = false; failureDetail = ""
            }
            "error" -> showFailure("noVNC 连接失败：${detail.take(180).ifBlank { "未知错误" }}")
            "auth", "connecting", "loading" -> Unit
        }
        updateRecovery()
    }

    private fun injectNoVncScript(view: WebView) {
        val password = runCatching { DesktopRepository(this).password() }.getOrNull()
        if (password == null) {
            showFailure("VNC 密码文件缺失或不可读，请返回 QQ 页面重启桌面")
            return
        }
        view.evaluateJavascript("""
            (() => {
                const password = ${org.json.JSONObject.quote(password)};
                const report = (state, detail) => {
                    if (window.top !== window) return;
                    try {
                        if (window.CompanionNoVnc && typeof window.CompanionNoVnc.postMessage === 'function') {
                            window.CompanionNoVnc.postMessage(JSON.stringify({state, detail: detail || ''}));
                        } else if (window.CompanionNoVnc && typeof window.CompanionNoVnc.onState === 'function') {
                            window.CompanionNoVnc.onState(state, detail || '', window.location.origin, true);
                        }
                    } catch (_) {}
                };
                if (window.__companionNoVncTimer) clearInterval(window.__companionNoVncTimer);
                window.__companionNoVncAuthSince = 0;
                const fill = () => {
                    const input = document.getElementById('noVNC_password_input');
                    const button = document.getElementById('noVNC_credentials_button');
                    const dialog = document.getElementById('noVNC_credentials_dlg');
                    if (!input || !button || !dialog?.classList.contains('noVNC_open')) return false;
                    if (input.value !== password) input.value = password;
                    input.dispatchEvent(new Event('input', {bubbles: true}));
                    button.click();
                    return true;
                };
                const tick = () => {
                    try {
                        const errorEl = document.querySelector('.noVNC_status_error');
                        const errorText = errorEl && errorEl.offsetParent !== null ? (errorEl.textContent || '').trim() : '';
                        if (errorText) { report('error', errorText.slice(0, 180)); return; }
                        if (fill()) {
                            if (!window.__companionNoVncAuthSince) window.__companionNoVncAuthSince = Date.now();
                            if (Date.now() - window.__companionNoVncAuthSince > 15000) {
                                report('error', 'VNC 密码认证超时，请重试');
                                return;
                            }
                            report('auth', '正在自动填写 VNC 密码');
                            return;
                        }
                        window.__companionNoVncAuthSince = 0;
                        const canvas = document.querySelector('canvas');
                        if (canvas && canvas.width > 0 && canvas.height > 0 &&
                            canvas.offsetWidth > 0 && canvas.offsetHeight > 0) {
                            let hasFrame = false;
                            try {
                                const probe = document.createElement('canvas');
                                probe.width = 32; probe.height = 32;
                                const ctx = probe.getContext('2d', {willReadFrequently: true});
                                ctx.drawImage(canvas, 0, 0, 32, 32);
                                const data = ctx.getImageData(0, 0, 32, 32).data;
                                let lit = 0;
                                for (let i = 0; i < data.length; i += 4) {
                                    if (data[i + 3] > 0 && (data[i] + data[i + 1] + data[i + 2]) > 18) {
                                        if (++lit >= 6) { hasFrame = true; break; }
                                    }
                                }
                            } catch (_) { hasFrame = false; }
                            if (hasFrame) { report('connected', ''); return; }
                            report('empty', '画面尚未渲染，请稍候或点击重试');
                            return;
                        }
                        const status = document.getElementById('noVNC_status');
                        report('connecting', ((status && status.textContent) || '正在连接 VNC 桌面').trim().slice(0, 140));
                    } catch (e) {
                        report('error', String(e));
                    }
                };
                window.__companionNoVncTimer = setInterval(tick, 400);
                tick();
            })();
        """.trimIndent(), null)
    }

    private fun startConnectDeadline() {
        if (failure || noVncState == "connected") return
        connectDeadline?.cancel()
        connectDeadline = lifecycleScope.launch {
            delay(25000)
            if (!failure && noVncState != "connected") {
                val message = if (noVncState == "empty") {
                    "noVNC 已连接，但画面尚未渲染（等待超时），请点击重试"
                } else {
                    "noVNC 连接超时：页面已加载但未建立 VNC 连接（${noVncDetail.ifBlank { noVncState }}）"
                }
                showFailure(message)
            }
        }
    }

    private fun reload() {
        pageDeadline?.cancel(); connectDeadline?.cancel()
        failure = false; failureDetail = ""; pageLoaded = false; loading = false
        noVncState = "loading"; noVncDetail = ""
        val state = DesktopStore.state.value
        if (state.running && state.webUiReady) {
            loading = true
            webView.loadUrl(DesktopRepository.WEB_UI_URL)
        }
        updateRecovery()
    }

    private fun showFailure(detail: String? = null) {
        failure = true
        failureDetail = detail ?: AppText.get(R.string.desktop_unavailable)
        loading = false; pageLoaded = false
        pageDeadline?.cancel(); connectDeadline?.cancel()
        progress.visibility = View.GONE
        log("[noVNC] failure: $failureDetail")
        updateRecovery()
    }

    private fun retryAction() {
        val state = DesktopStore.state.value
        val napcat = NapCatStore.state.value
        lifecycleScope.launch {
            when {
                !state.running -> runCatching { RuntimeService.command(this@DesktopWebUiActivity, "desktop-start") }
                state.error != null -> {
                    runCatching { RuntimeService.command(this@DesktopWebUiActivity, "desktop-stop") }
                    runCatching { RuntimeService.command(this@DesktopWebUiActivity, "desktop-start") }
                }
                !state.webUiReady -> {
                    // Readiness monitor is still waiting for Xvfb/x11vnc/noVNC; retry the page once ready.
                    reload()
                }
                !napcat.running -> runCatching { RuntimeService.command(this@DesktopWebUiActivity, "napcat-start") }
                noVncState != "connected" || failure -> {
                    runCatching { RuntimeService.command(this@DesktopWebUiActivity, "napcat-focus-window") }
                    reload()
                }
                else -> {
                    runCatching { RuntimeService.command(this@DesktopWebUiActivity, "napcat-focus-window") }
                    reload()
                }
            }
        }
    }

    private fun updateRecovery() {
        val state = DesktopStore.state.value
        val napcat = NapCatStore.state.value
        val busy = state.busy || napcat.busy
        val desktopStarting = state.running && !state.webUiReady && state.error == null
        val shouldShow = !state.configuration.installed || !state.running || !state.webUiReady || state.error != null ||
            failure || noVncState != "connected" || !napcat.running
        recovery.visibility = if (shouldShow) View.VISIBLE else View.GONE
        message.text = when {
            !state.configuration.installed -> AppText.get(R.string.desktop_install_first)
            !state.running -> AppText.get(R.string.ui_stopped)
            state.error != null -> "${AppText.get(R.string.desktop_unavailable)}（${state.error}）"
            desktopStarting -> "桌面启动中：等待 Xvfb / x11vnc 5920 / noVNC 6081 全部就绪…"
            !state.webUiReady -> "等待桌面服务就绪…"
            failure -> failureDetail.ifBlank { AppText.get(R.string.desktop_unavailable) }
            noVncState == "error" -> "noVNC 连接失败：${noVncDetail.ifBlank { "未知错误" }}"
            noVncState == "auth" -> "正在自动填写 VNC 密码…"
            noVncState == "empty" -> "noVNC 已连接，画面尚未渲染…请稍候或点击重试"
            noVncState != "connected" -> "noVNC 连接中… ${noVncDetail}".trim()
            !napcat.running -> if (napcat.error != null) "QQ 未运行：${napcat.error}\n桌面可能为空白，请点击重试重启 QQ。"
                else "QQ 尚未运行或登录窗口未显示，桌面可能为空白。请点击重试启动 QQ。"
            else -> "正在等待 QQ 登录窗口显示二维码…"
        }
        retry.text = when {
            !state.running -> AppText.get(R.string.desktop_start)
            desktopStarting -> "桌面启动中"
            state.error != null -> "重启桌面"
            !state.webUiReady -> "等待桌面就绪"
            !napcat.running -> "启动 QQ"
            else -> AppText.get(R.string.ui_refresh)
        }
        retry.isEnabled = state.configuration.installed && !busy && !state.paused && !desktopStarting
        statusText.text = buildString {
            append("noVNC: ")
            append(when (noVncState) {
                "connected" -> "已连接"
                "auth" -> "认证中"
                "error" -> "连接失败"
                "empty" -> "已连接（画面未渲染）"
                else -> if (state.webUiReady) "连接中" else "等待桌面"
            })
            append(" · QQ: "); append(if (napcat.running) "运行中" else "未运行")
            append(" · 桌面: "); append(if (state.webUiReady) "就绪" else "启动中")
        }
    }

    private fun showDiagnostics() {
        if (diagnosticsLoading) return
        diagnosticsLoading = true
        logsButton.isEnabled = false
        val state = noVncState
        val detail = noVncDetail
        lifecycleScope.launch {
            val logs = withContext(Dispatchers.IO) {
                val desktopLogs = runCatching { DesktopRepository(this@DesktopWebUiActivity).diagnosticTail() }.getOrDefault("")
                val napcatLogs = runCatching { NapCatRepository(this@DesktopWebUiActivity).diagnosticTail() }.getOrDefault("")
                limitUtf8(SecretRedactor.redact(buildString {
                    append("noVNC 状态: "); append(state); if (detail.isNotBlank()) { append(" · "); append(detail) }
                    append("\n"); append(desktopLogs); append("\n"); append(napcatLogs)
                }), 32 * 1024)
            }
            diagnosticsLoading = false
            logsButton.isEnabled = true
            if (isFinishing || isDestroyed) return@launch
            android.app.AlertDialog.Builder(this@DesktopWebUiActivity)
                .setTitle("二维码诊断日志")
                .setMessage(logs.ifBlank { "暂无日志" })
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制") { _, _ ->
                    runCatching {
                        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                            .setPrimaryClip(ClipData.newPlainText("diagnostics", logs))
                        toast(this@DesktopWebUiActivity, "已复制诊断日志")
                    }
                }
                .show()
        }
    }

    private fun limitUtf8(text: String, maxBytes: Int): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        return String(bytes, bytes.size - maxBytes, maxBytes, Charsets.UTF_8)
    }

    private fun log(line: String) {
        runCatching { RuntimeStore.log(this, LogCategory.DESKTOP).append(line) }
    }

    private fun openExternal(url: String) {
        if (Uri.parse(url).scheme !in setOf("http", "https")) return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBundle("browser", Bundle().also { webView.saveState(it) })
        super.onSaveInstanceState(outState)
    }

    override fun onPause() { CookieManager.getInstance().flush(); webView.onPause(); super.onPause() }
    override fun onResume() { super.onResume(); webView.onResume() }
    override fun onDestroy() {
        pageDeadline?.cancel(); connectDeadline?.cancel(); webView.stopLoading()
        (webView.parent as? ViewGroup)?.removeView(webView); webView.destroy()
        super.onDestroy()
    }
}
