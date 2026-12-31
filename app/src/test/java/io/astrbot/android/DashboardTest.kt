package io.astrbot.android

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.astrbot.android.runtime.*
import io.astrbot.android.core.ProcessState
import io.astrbot.android.core.ServiceId
import io.astrbot.android.core.ServiceStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class DashboardTest {
    @Test fun windowPolicy() {
        val targets = CompanionScreen.phoneDestinations
        check(targets.distinct().size == 5 && targets.count { it.isChat } == 1)
        check(starWindow(599.dp, 1f).navigation == StarNavigationMode.BOTTOM)
        check(starWindow(600.dp, 1f).navigation == StarNavigationMode.RAIL)
        check(starWindow(800.dp, 1f).splitSettings && !starWindow(800.dp, 1f).twoPanes)
        check(starWindow(840.dp, 1f).twoPanes)
        check(!starWindow(840.dp, 1.45f).twoPanes)
        check(starWindow(1099.dp, 1f).navigation == StarNavigationMode.RAIL)
        check(starWindow(1100.dp, 1f).navigation == StarNavigationMode.SIDEBAR)
        for (scale in listOf(1f, 1.2f, 1.5f, 2f)) {
            var splitFound = false
            for (width in 320..1800) {
                val window = starWindow(width.dp, scale)
                if (splitFound) check(window.twoPanes)
                splitFound = window.twoPanes
                check(window.contentWidth + window.navigation.width <= width.dp)
                if (window.twoPanes) check(window.contentWidth >= 752.dp && window.splitSettings)
            }
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w1280dp-h800dp-land-mdpi")
    fun loginPanelResizes() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val panel = QrLoginPanel(controller.get(), android.graphics.Color.BLACK, android.graphics.Color.WHITE)
        panel.status.text = "请用手机 QQ 扫描本页二维码并确认。"
        panel.logs.text = (1..20).joinToString("\n") { "示例诊断记录 $it" }
        controller.get().setContentView(panel)
        fun measure(width: Int, height: Int) {
            panel.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            panel.layout(0,0,width,height)
            check(panel.image.width == panel.image.height && panel.image.width <= width)
            for (button in listOf(panel.refresh, panel.desktop, panel.direct)) {
                check(button.width in 1..width && button.height >= 48)
            }
        }
        fun bounds(view: View) = android.graphics.Rect().also {
            view.getDrawingRect(it)
            panel.offsetDescendantRectToMyCoords(view, it)
        }
        measure(1280, 700)
        check(bounds(panel.image).right < bounds(panel.refresh).left)
        measure(800, 1150)
        check(bounds(panel.image).bottom <= bounds(panel.status).top)
        measure(360, 360)
        check(panel.canScrollVertically(1))
        check(bounds(panel.image).bottom <= bounds(panel.refresh).top)
        measure(960, 480)
        check(bounds(panel.image).right < bounds(panel.refresh).left)
        controller.pause().stop().destroy()
    }

    @Test fun settings() = render("settings", 390, 844, screen = CompanionScreen.SETTINGS)
    @Test fun chats() = render("chats", 390, 844, screen = CompanionScreen.CHAT_SETTINGS_GROUP)
    @Test fun qq() = render("qq", 390, 844, screen = CompanionScreen.QQ)
    @Test fun models() = render("models", 390, 844, screen = CompanionScreen.AI)
    @Test fun light() = render("home", 390, 844)
    @Test @Config(qualifiers = "zh-rCN-w390dp-h844dp-night-xhdpi")
    fun dark() = render("night", 390, 844, active = true)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
    fun largeText() = render("small", 320, 640, scale = 1.45f)
    @Test @Config(qualifiers = "zh-rCN-w920dp-h720dp-land-mdpi")
    fun wide() = render("wide", 920, 720, active = true)
    @Test @Config(qualifiers = "zh-rCN-w1280dp-h800dp-land-mdpi")
    fun landscape() = render("tablet", 1280, 800)
    @Test @Config(qualifiers = "zh-rCN-w1280dp-h800dp-land-night-mdpi")
    fun nightTablet() = render("tablet-night", 1280, 800, active = true)
    @Test @Config(qualifiers = "zh-rCN-w800dp-h1280dp-port-mdpi")
    fun portrait() = render("portrait", 800, 1280, active = true)
    @Test @Config(qualifiers = "zh-rCN-w800dp-h1100dp-port-mdpi")
    fun portraitSettings() = render("portrait-settings", 800, 1100, screen = CompanionScreen.SETTINGS)
    @Test @Config(qualifiers = "zh-rCN-w1024dp-h700dp-land-mdpi")
    fun tabletSettings() = render("tablet-settings", 1024, 700, screen = CompanionScreen.SETTINGS, section = "运行")
    @Test @Config(qualifiers = "zh-rCN-w1280dp-h800dp-land-mdpi")
    fun tabletQq() = render("tablet-qq", 1280, 800, screen = CompanionScreen.QQ)
    @Test @Config(qualifiers = "zh-rCN-w1024dp-h720dp-land-mdpi")
    fun tabletEditor() = render("tablet-editor", 1024, 720, active = true, screen = CompanionScreen.AI)
    @Test @Config(qualifiers = "zh-rCN-w1024dp-h720dp-land-mdpi")
    fun tabletAi() = render("tablet-models", 1024, 720, screen = CompanionScreen.AI)
    @Test @Config(qualifiers = "zh-rCN-w1024dp-h720dp-land-mdpi")
    fun tabletChat() = render("tablet-chat", 1024, 720, screen = CompanionScreen.CHAT_SETTINGS_GROUP)
    @Test @Config(qualifiers = "zh-rCN-w1280dp-h800dp-land-mdpi")
    fun tabletPersona() = render("tablet-persona", 1280, 800, screen = CompanionScreen.PERSONA)
    @Test @Config(qualifiers = "zh-rCN-w390dp-h844dp-port-mdpi")
    fun phonePersona() = render("phone-persona", 390, 844, screen = CompanionScreen.PERSONA)
    @Test @Config(qualifiers = "zh-rCN-w500dp-h800dp-port-mdpi")
    fun narrow() = render("split", 500, 800)
    @Test @Config(qualifiers = "zh-rCN-w840dp-h640dp-land-mdpi")
    fun tabletLarge() = render("tablet-large", 840, 640, scale = 1.45f)
    @Test @Config(qualifiers = "zh-rCN-w1280dp-h800dp-land-mdpi")
    fun resizeAndNavigate() = render("resize", 1280, 800, resize = true)

    private fun render(name: String, w: Int, h: Int, active: Boolean = false, scale: Float = 1f,
        screen: CompanionScreen = CompanionScreen.HOME, section: String? = null, resize: Boolean = false) {
        AppText.initialize(RuntimeEnvironment.getApplication())
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.applicationInfo.nativeLibraryDir = File(activity.cacheDir, "arm64-v8a").absolutePath
        val density = activity.resources.displayMetrics.density
        val view = ComposeView(activity)
        // A fresh frame clock per activity prevents a previous Robolectric window
        // from retaining the frame callbacks needed for live resize.
        val clock = BroadcastFrameClock()
        val dispatcher = android.os.Handler(Looper.getMainLooper()).asCoroutineDispatcher().immediate
        val scope = CoroutineScope(SupervisorJob() + dispatcher + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        view.setParentCompositionContext(recomposer)
        activity.setContentView(view)
        val manager = if (active) ManagerState(componentsReady = true, environmentInstalled = true,
            services = mapOf(ServiceId.ASTRBOT to ServiceStatus(ServiceId.ASTRBOT, true, ProcessState.RUNNING)))
            else ManagerState()
        val personas = if (screen == CompanionScreen.PERSONA) {
            val items = CompanionPersonaRepository(activity).load().presets
            check(items.size == 22)
            CompanionPersonaSnapshot(presets = items.map { it.copy(inDb = true, upgradeAvailable = it.id == "温柔") },
                defaultId = "可爱", dbReady = true)
        } else CompanionPersonaSnapshot(dbReady = active)
        val provider = if (active) ProviderSnapshot(
            sources = listOf(ProviderSourceItem("local", "示例服务", "openai_chat_completion",
                "https://example.invalid/v1", 60, "", false, org.json.JSONObject())),
            models = listOf(ProviderModelItem("local/chat", "local", "chat", true, false, org.json.JSONObject())),
            configReady = true
        ) else ProviderSnapshot()
        val current = mutableStateOf(screen)
        val detail = mutableStateOf(section)
        val insets = mutableIntStateOf(0)
        var observed: StarWindow? = null
        var composedScreen: CompanionScreen? = null
        var pageWidth = 0
        view.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density, scale)) {
                ManagerTheme {
                    StarFrame(current.value, detail.value, false,
                        onBack = { if (detail.value != null) detail.value = null else current.value = CompanionScreen.HOME },
                        onSelect = { current.value = it; detail.value = null },
                        systemInsets = WindowInsets(insets.intValue, 0, insets.intValue, 0),
                    ) { layout ->
                        val window = LocalStarWindow.current
                        val visibleScreen = current.value
                        SideEffect { observed = window; composedScreen = visibleScreen }
                        Box(Modifier.fillMaxSize().onSizeChanged { pageWidth = it.width }) {
                            when (current.value) {
                                CompanionScreen.SETTINGS -> SettingsScreen(activity, manager, ProviderSnapshot(),
                                    personas, CompanionUpdateUiState(), layout, detail.value, { detail.value = it }, {}, {}, {})
                                CompanionScreen.QQ -> QqScreen(activity, manager, NapCatState(), DesktopState(), layout,
                                    {}, {}, {}, {})
                                CompanionScreen.AI -> AiScreen(activity, remember { CompanionProviderRepository(activity) },
                                    provider, layout, {})
                                CompanionScreen.PERSONA -> PersonaScreen(activity, remember { CompanionPersonaRepository(activity) },
                                    personas, layout, {}, {})
                                CompanionScreen.CHAT_SETTINGS_GROUP, CompanionScreen.CHAT_SETTINGS_PRIVATE ->
                                    ChatSettingsScreen(activity, manager, NapCatState(),
                                        if (current.value == CompanionScreen.CHAT_SETTINGS_GROUP) io.astrbot.android.core.ChatKind.GROUP
                                        else io.astrbot.android.core.ChatKind.PRIVATE, {}, {})
                                else -> HomeScreen(layout, manager,
                                    NapCatState(running = active, onlineUin = if (active) "100000" else null,
                                        oneBotListening = active, astrBotListening = active,
                                        configuration = NapCatConfiguration(programInstalled = active, qqInstalled = active)),
                                    DesktopState(), provider, personas, {}, {}, {})
                            }
                        }
                    }
                }
            }
        }
        fun layout(width: Int, height: Int) {
            val wp = (width * density).toInt()
            val hp = (height * density).toInt()
            repeat(4) {
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(75, TimeUnit.MILLISECONDS)
                clock.sendFrame(SystemClock.elapsedRealtimeNanos())
                view.measure(View.MeasureSpec.makeMeasureSpec(wp, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(hp, View.MeasureSpec.EXACTLY))
                view.layout(0,0,wp,hp)
            }
            check(composedScreen == current.value) { "Frame still displaying $composedScreen for ${current.value}" }
            val expected = starWindow(((wp - 2*insets.intValue) / density).dp, scale)
            check(observed == expected) { "$name: $observed expected $expected" }
            check(pageWidth in 1..(expected.contentWidth.value * density + 1).toInt()) { "Invalid width $pageWidth" }
        }
        fun tap(x: Int, y: Int) {
            val time = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val e = MotionEvent.obtain(time, time + 15L*action, action, x*density, y*density, 0)
                check(view.dispatchTouchEvent(e)) { "Tap at $x, $y was not handled" }
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
                e.recycle()
            }
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(120, TimeUnit.MILLISECONDS)
        }
        layout(w,h)
        if (resize) {
            tap(70, 284)
            check(current.value.isChat) { "Sidebar touch reached ${current.value}" }
            layout(w,h)
            tap(1170, 34)
            check(current.value == CompanionScreen.CHAT_SETTINGS_GROUP) { "Chat tab did not switch" }
            layout(800, 1280)
            insets.intValue = 24
            layout(630, 720)
            check(observed?.navigation == StarNavigationMode.BOTTOM)
            check(current.value == CompanionScreen.CHAT_SETTINGS_GROUP)
            insets.intValue = 0
            layout(w,h)
            check(current.value == CompanionScreen.CHAT_SETTINGS_GROUP)
        }
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val colors = mutableSetOf<Int>()
        for (x in 0 until view.width step 15) for (y in 0 until view.height step 15) colors.add(bitmap.getPixel(x,y))
        check(colors.size > 10)
        val output = File("build/screenshots/$name.png")
        output.parentFile!!.mkdirs()
        output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
        view.disposeComposition()
        recomposer.cancel()
        scope.cancel()
        controller.pause().stop().destroy()
    }
}
