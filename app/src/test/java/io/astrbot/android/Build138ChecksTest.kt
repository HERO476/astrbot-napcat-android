@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
package io.astrbot.android

import android.app.Application
import android.content.*
import android.database.sqlite.SQLiteDatabase
import android.os.*
import android.view.*
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import io.astrbot.android.runtime.*
import io.astrbot.android.core.ProcessState
import io.astrbot.android.core.ServiceId
import io.astrbot.android.core.ServiceStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import org.json.JSONObject
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.TimeUnit

// Linux directory fsync has no equivalent in Robolectric's Windows RandomAccessFile.
// Simulate the directory handle only. Application file writes still go through AtomicFile.
@org.robolectric.annotation.Implements(android.system.Os::class)
class DirectoryHandle {
    companion object {
        private val d=java.io.FileDescriptor()
        @JvmStatic @org.robolectric.annotation.Implementation
        fun open(path:String,flags:Int,mode:Int):java.io.FileDescriptor {
            if(File(path).isDirectory) return d
            return org.robolectric.shadow.api.Shadow.directlyOn(android.system.Os::class.java, "open",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java,path),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType,flags),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType,mode))
        }
        @JvmStatic @org.robolectric.annotation.Implementation
        fun fsync(fd:java.io.FileDescriptor) {
            if(fd!==d) fd.sync()
        }
        @JvmStatic @org.robolectric.annotation.Implementation
        fun close(fd:java.io.FileDescriptor) {
            if(fd!==d) org.robolectric.shadow.api.Shadow.directlyOn<Any,android.system.Os>(android.system.Os::class.java, "close",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(java.io.FileDescriptor::class.java,fd))
        }
    }
}

// Match AtomicFile's rename-over-existing semantics on a Windows host.
@org.robolectric.annotation.Implements(android.util.AtomicFile::class)
class RenameOnWindows {
    companion object {
        @JvmStatic @org.robolectric.annotation.Implementation
        fun rename(from:File, to:File) {
            if (!from.renameTo(to)) java.nio.file.Files.move(from.toPath(),to.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(shadows=[DirectoryHandle::class,RenameOnWindows::class], application = Application::class, sdk = [35], qualifiers = "zh-rCN-w1280dp-h800dp-land-mdpi")
class Build138ChecksTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val data get() = File(app.filesDir, "persistent/astrbot/data").apply { mkdirs() }
    private val config get() = File(data, "cmd_config.json")
    private val id = ServiceId.ASTRBOT
    @Before fun init() {
        AppText.initialize(app)
        RuntimeStore.state.value = ManagerState()
        config.writeText("""{"provider_sources":[{"id":"sample","api_base":"https://example.invalid","timeout":30,"proxy":"","key":[]}],"provider":[{"id":"m1","provider_source_id":"sample","model":"alpha","enable":false}],"agent_runner":{"runner_type":"local","config":{"persona":{"persona_id":"可爱"}}}}""")
        SQLiteDatabase.openOrCreateDatabase(File(data, "data_v4.db"),null).use { db ->
            db.execSQL("CREATE TABLE personas(persona_id TEXT PRIMARY KEY,system_prompt TEXT,begin_dialogs TEXT,updated_at TEXT)")
            for (name in listOf("可爱","温柔","临时")) {
                db.execSQL("INSERT INTO personas VALUES(?,?,'[]','')",arrayOf(name, "原始内容"+name))
            }
        }
    }

    private val operations = mutableListOf<String>()
    private fun fakeService(failRestart:Boolean = false, onStop:()->Unit = {}): Context {
        RuntimeStore.state.value = ManagerState(services = mapOf(id to ServiceStatus(id,true, ProcessState.RUNNING)))
        return object: ContextWrapper(app) {
            override fun startForegroundService(intent: Intent): ComponentName {
                val op = intent.getStringExtra("operation")!!
                operations.add(op)
                if (op == "stop") onStop()
                val running = op == "start" && !failRestart
                RuntimeStore.state.value = ManagerState(
                    completedOperation = intent.getStringExtra("requestId"),
                    error = if (op == "start" && failRestart) "模拟启动失败" else null,
                    services = mapOf(id to ServiceStatus(id,running,
                        if (running) ProcessState.RUNNING else ProcessState.STOPPED))
                )
                return intent.component!!
            }
        }
    }

    @Test fun normalEditAndRestart() = runBlocking {
        val repo = CompanionPersonaRepository(fakeService())
        repo.savePersona("可爱","新内容",listOf("你好","好久不见")).getOrThrow()
        check(operations==listOf("stop","start"))
        check(RuntimeStore.state.value.services[id]?.process==ProcessState.RUNNING)
        val row=repo.load().presets.first { it.id=="可爱" }
        check(row.prompt=="新内容" && row.beginDialogs==listOf("你好","好久不见"))
    }
    @Test fun restartFailureMustReachCaller() = runBlocking {
        val repo=CompanionPersonaRepository(fakeService(failRestart=true))
        val result=repo.savePersona("可爱","写入成功",emptyList())
        check(operations==listOf("stop","start"))
        check(repo.load().presets.first { it.id=="可爱" }.prompt=="写入成功")
        check(RuntimeStore.state.value.error=="模拟启动失败")
        check(result.isFailure) { "RESTART: save reports success though restart failed and service is stopped" }
    }
    @Test fun preserveExternalChangeWhileServiceStops() = runBlocking {
        val repo=CompanionProviderRepository(fakeService {
            val doc=JSONObject(config.readText())
            doc.getJSONObject("agent_runner").getJSONObject("config").getJSONObject("persona").put("persona_id","温柔")
            config.writeText(doc.toString())
        })
        repo.addModel("sample","beta",false).getOrThrow()
        check(operations==listOf("stop","start"))
        val doc=JSONObject(config.readText())
        check(doc.getJSONArray("provider").length()==2)
        val current=doc.getJSONObject("agent_runner").getJSONObject("config").getJSONObject("persona").getString("persona_id")
        check(current=="温柔") { "STALE_CONFIG: expected 温柔 saved during stop, got $current" }
    }
    @Test fun preventMissingPersonaDefault()=ui(false){
        click("自定义人格 1")
        click("设为默认")
        val dlg=dialog()
        check("设为默认人格" in labels(dlg))
        runBlocking { repo.deletePersona("临时").getOrThrow() }
        check(repo.load().custom.isEmpty())
        click("设为默认",dlg)
        for (attempt in 0..40) {
            if(message.isNotEmpty()) break
            Thread.sleep(20)
            frames()
        }
        check(message.isNotEmpty())
        check(repo.load().defaultId=="可爱" && !message.startsWith("已设为默认")) {
            "MISSING_DEFAULT: "+message+"; current="+repo.load().defaultId+"; custom rows="+repo.load().custom.size
        }
    }
    @Test fun modelRoundTrip() = runBlocking {
        val repo=CompanionProviderRepository(app)
        repo.refresh()
        check(repo.snapshot.value.models.single().model=="alpha")
        val second=repo.ensureModelAdded("sample","beta",false).getOrThrow()
        repo.saveModelEdit("sample", second, "gamma", "https://example.invalid", 32, "", false, null).getOrThrow()
        check(repo.snapshot.value.models.single{it.id==second}.model=="gamma")
        repo.deleteModel(second).getOrThrow()
        check(repo.snapshot.value.models.single().model=="alpha")
        check(repo.snapshot.value.sources.single().timeout==32)
    }
    @Test fun checkActualDeleteAndRestore() = runBlocking {
        val repo=CompanionPersonaRepository(app)
        check(repo.deletePersona("可爱").isFailure)
        repo.setDefault("温柔").getOrThrow()
        check(repo.load().defaultId=="温柔")
        repo.deletePersona("可爱").getOrThrow()
        check(!repo.load().presets.first { it.id=="可爱" }.inDb)
        repo.restoreDefault("可爱").getOrThrow()
        val row=repo.load().presets.first { it.id=="可爱" }
        check(row.inDb && row.beginDialogs.size==2 && row.prompt.contains("角色"))
    }
    private inner class Ui(private val wide:Boolean){
        val ctrl=Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity=ctrl.get()
        val view=ComposeView(activity)
        val clock=BroadcastFrameClock()
        val scope=CoroutineScope(SupervisorJob()+Handler(Looper.getMainLooper()).asCoroutineDispatcher().immediate+clock)
        val recomposer=Recomposer(scope.coroutineContext)
        val repo=CompanionPersonaRepository(activity)
        var snapshot by mutableStateOf(repo.load().let { it.copy(presets=it.presets.take(2)) })
        var expanded by mutableStateOf(wide)
        var message=""
        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            activity.setContentView(view)
            view.setContent {
                ManagerTheme {
                    PersonaScreen(activity,repo,snapshot,
                        if(expanded) CompanionWidthClass.EXPANDED else CompanionWidthClass.COMPACT,
                        { snapshot=repo.load() },{ message=it })
                }
            }
            frames()
        }
        fun frames(){
            val w=if(expanded)1280 else 390
            repeat(5) {
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(64,TimeUnit.MILLISECONDS)
                clock.sendFrame(SystemClock.elapsedRealtimeNanos())
                view.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.EXACTLY))
                view.layout(0,0,w,800)
            }
        }
        fun all(root:View=view):List<SemanticsNode> {
            fun nodes(n: SemanticsNode):List<SemanticsNode> = listOf(n) + n.children.flatMap { nodes(it) }
            fun visit(v: View):List<SemanticsNode> = when(v){
                is RootForTest -> nodes(v.semanticsOwner.rootSemanticsNode)
                is ViewGroup -> (0 until v.childCount).flatMap{visit(v.getChildAt(it))}
                else -> emptyList()
            }
            return visit(root)
        }
        fun labels(root:View=view)=all(root).flatMap { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().map{it.text} }
        fun click(label:String,root:View=view) {
            val node=all(root).firstOrNull{ n ->
                n.config.getOrNull(SemanticsActions.OnClick)!=null &&
                    n.config.getOrNull(SemanticsProperties.Text).orEmpty().any {it.text==label}
            } ?: error("not found: "+label+" in "+labels(root).take(30))
            check(node.config[SemanticsActions.OnClick].action!!.invoke())
            frames()
        }
        fun type(text:String,root:View=view) {
            val node=all(root).first { it.config.getOrNull(SemanticsActions.SetText)!=null }
            check(node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text)))
            frames()
        }
        fun firstField(root:View=view):String = all(root).first { it.config.getOrNull(SemanticsActions.SetText)!=null }
            .config[SemanticsProperties.EditableText].text
        fun dialog():View {
            val dialog=checkNotNull(ShadowDialog.getLatestDialog())
            check(dialog.isShowing)
            return dialog.window!!.decorView
        }
        fun finish(){
            ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.dismiss()
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            ctrl.pause().stop().destroy()
        }
    }
    private fun ui(wide:Boolean, block:Ui.()->Unit){
        val screen=Ui(wide)
        try { screen.block() } finally { screen.finish() }
    }
    @Test fun keepWideDraftAcrossResize()=ui(true){
        check(firstField()=="原始内容可爱")
        type("平板编辑稿")
        check(firstField()=="平板编辑稿")
        expanded=false
        frames()
        expanded=true
        frames()
        check(firstField()=="平板编辑稿")
    }
    @Test fun useSameDraftWhenNarrowEditorOpens()=ui(true){
        check(firstField()=="原始内容可爱")
        type("平板编辑稿")
        check(firstField()=="平板编辑稿")
        expanded=false
        frames()
        click("编辑")
        val dlg=dialog()
        val phoneText=firstField(dlg)
        click("取消",dlg)
        expanded=true
        frames()
        val restored=firstField()
        check(restored=="平板编辑稿" && phoneText=="平板编辑稿") {
            "RESIZE: draft before=平板编辑稿; narrow="+phoneText+"; back="+restored
        }
    }
    @Test fun failedPhoneEditShouldKeepDraft()=ui(false){
        click("编辑")
        val dlg=dialog()
        type("手机编辑稿",dlg)
        check(firstField(dlg)=="手机编辑稿")
        SQLiteDatabase.openDatabase(File(data,"data_v4.db").path,null,SQLiteDatabase.OPEN_READWRITE).use {
            check(it.delete("personas","persona_id=?",arrayOf("可爱"))==1)
        }
        click("保存",dlg)
        for (attempt in 0..40) {
            if(message.isNotEmpty())break
            Thread.sleep(20)
            frames()
        }
        check(message.startsWith("保存失败")) { "Unexpected response "+message }
        val showing=ShadowDialog.getLatestDialog()?.isShowing==true
        if(!showing) click("编辑")
        val present=firstField(dialog())
        check(present=="手机编辑稿") { "FAILED_SAVE: $message; edit dialog still showing=$showing; reopened=$present" }
    }
    @Test fun deletingLastCustomShouldResetFilter()=ui(false){
        click("自定义人格 1")
        check("临时" in labels())
        click("删除")
        click("删除",dialog())
        for (attempt in 0..40) {
            if(snapshot.custom.isEmpty())break
            Thread.sleep(20)
            frames()
        }
        frames()
        check(snapshot.custom.isEmpty() && snapshot.presets.isNotEmpty())
        val display=labels()
        click("全部")
        check("温柔" in labels())
        check("温柔" in display || display.any { it.contains("没有人格") }) { "EMPTY_FILTER: no visible rows or placeholder; tabs="+display.take(17) }
    }

    @Test fun sameSourceTimeoutSurvivesRenamingModel() = runBlocking {
        val repo = CompanionProviderRepository(fakeService {
            val doc = JSONObject(config.readText())
            doc.getJSONArray("provider_sources").getJSONObject(0).put("timeout", 89)
            config.writeText(doc.toString())
        })
        repo.refresh()
        repo.saveModelEdit("sample", "m1", "renamed", "https://example.invalid", 30, "", false, null).getOrThrow()
        check(repo.snapshot.value.models.single().model == "renamed")
        check(repo.snapshot.value.sources.single().timeout == 89)
    }

    @Test fun recheckDefaultAfterServiceStop() = runBlocking {
        val repo = CompanionPersonaRepository(fakeService {
            val doc = JSONObject(config.readText())
            doc.getJSONObject("agent_runner").getJSONObject("config")
                .getJSONObject("persona").put("persona_id", "临时")
            config.writeText(doc.toString())
        })
        check(repo.deletePersona("临时").isFailure)
        check(repo.load().custom.single().id == "临时")
        check(operations == listOf("stop", "start"))
    }

    @Test fun retryOnlyRestartsAndNeverReplaysWrite() = runBlocking {
        val repo = CompanionProviderRepository(fakeService(failRestart = true))
        val result = repo.ensureModelAdded("sample", "beta", false)
        check(result.exceptionOrNull() is SavedRestartFailure)
        check(CompanionRuntimeControl.restartWarning.value?.contains("已保存") == true)
        val added = repo.snapshot.value.models.single { it.model == "beta" }
        check(added.id in repo.snapshot.value.addedModelIds)
        val previous = config.readText()
        val retry = fakeService()
        RuntimeStore.state.value = ManagerState()
        CompanionRuntimeControl.retryStart(retry).getOrThrow()
        check(operations == listOf("stop", "start", "start"))
        check(CompanionRuntimeControl.restartWarning.value == null)
        check(config.readText() == previous)
    }

    @Test fun preserveWriteErrorIfRestartAlsoFails() = runBlocking {
        val repo = CompanionPersonaRepository(fakeService(failRestart = true))
        val result = repo.savePersona("已不存在", "新内容", emptyList())
        check(!result.writeCommitted)
        check(result.exceptionOrNull()?.message?.contains("未找到人格") == true)
        check(CompanionRuntimeControl.restartWarning.value?.contains("写入失败") == true)
    }

    @Test fun differentSettingsUseOneStopWriteRestartAtATime() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val context = fakeService()
        val writer = async(Dispatchers.Default) {
            CompanionRuntimeControl.withAstrBotStopped(context) {
                entered.complete(Unit)
                release.await()
            }
        }
        withTimeout(5000) { entered.await() }
        val other = async(start = CoroutineStart.UNDISPATCHED) {
            CompanionPersonaRepository(context).setDefault("温柔")
        }
        try {
            check(!other.isCompleted)
            check(operations == listOf("stop"))
        } finally { release.complete(Unit) }
        writer.await()
        other.await().getOrThrow()
        check(operations == listOf("stop", "start", "stop", "start"))
        check(CompanionPersonaRepository(app).load().defaultId == "温柔")
    }

    @Test fun failedPhoneSaveCanRetryWithSameDraft() = ui(false) {
        fun db(sql: String) {
            SQLiteDatabase.openDatabase(File(data, "data_v4.db").path, null, SQLiteDatabase.OPEN_READWRITE)
                .use { it.execSQL(sql) }
        }
        db("CREATE TRIGGER pause_edit BEFORE UPDATE ON personas BEGIN SELECT RAISE(ABORT,'busy'); END")
        click("编辑")
        val editor = dialog()
        type("重试后应当保留", editor)
        click("保存", editor)
        for (attempt in 0..40) {
            if (message.startsWith("保存失败")) break
            Thread.sleep(20)
            frames()
        }
        check(message.startsWith("保存失败"))
        check(firstField(dialog()) == "重试后应当保留")
        check(labels(dialog()).any { it.contains("草稿已保留") })
        db("DROP TRIGGER pause_edit")
        click("保存", dialog())
        for (attempt in 0..40) {
            if (message.startsWith("已保存")) break
            Thread.sleep(20)
            frames()
        }
        frames()
        check(message.startsWith("已保存"))
        check(ShadowDialog.getLatestDialog()?.isShowing != true)
        check(repo.load().presets.first { it.id == "可爱" }.prompt == "重试后应当保留")
    }

    @Test fun cancelNarrowChangesRestoresBothWideFields() = ui(true) {
        type("平板内容")
        val fields = all().filter { it.config.getOrNull(SemanticsActions.SetText) != null }
        check(fields[1].config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("第一行\n第二行")))
        frames()
        expanded = false
        frames()
        click("编辑")
        check(firstField(dialog()) == "平板内容")
        check(all(dialog()).filter { it.config.getOrNull(SemanticsActions.SetText) != null }[1]
            .config[SemanticsProperties.EditableText].text == "第一行\n第二行")
        type("临时编辑", dialog())
        click("取消", dialog())
        expanded = true
        frames()
        check(firstField() == "平板内容")
        check(all().filter { it.config.getOrNull(SemanticsActions.SetText) != null }[1]
            .config[SemanticsProperties.EditableText].text == "第一行\n第二行")
    }
}
