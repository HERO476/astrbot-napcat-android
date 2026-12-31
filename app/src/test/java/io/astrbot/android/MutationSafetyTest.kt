package io.astrbot.android

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN")
class MutationSafetyTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val dataDir get() = File(app.filesDir, "persistent/astrbot/data")
    private val snapshots get() = File(app.filesDir, "persistent/astrbot/auto-backups")

    @After
    fun cleanup() {
        File(app.filesDir, "persistent/astrbot").deleteRecursively()
    }

    @Test
    fun noUserDataMeansNoSnapshot() = runBlocking {
        check(MutationSafety.createConfigSnapshot(app, "empty") == null)
    }

    @Test
    fun snapshotCopiesConfigAndPrunesOldEntries() = runBlocking {
        dataDir.mkdirs()
        File(dataDir, "cmd_config.json").writeText("{\"version\":1}")
        File(dataDir, "data_v4.db").writeText("db")
        repeat(7) { index ->
            File(dataDir, "cmd_config.json").writeText("{\"version\":$index}")
            val snapshot = checkNotNull(MutationSafety.createConfigSnapshot(app, "edit-$index"))
            check(File(snapshot, "cmd_config.json").isFile)
            check(File(snapshot, "data_v4.db").isFile)
        }
        check(snapshots.listFiles { file -> file.isDirectory }!!.size == 5)
    }
}
