package io.astrbot.android

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN")
class PersonaUpgradeTest {
    private fun fixture(test: (CompanionPersonaRepository, SQLiteDatabase) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val dir = File(app.filesDir, "persistent/astrbot/data").apply { mkdirs() }
        val dbFile = File(dir, "data_v4.db")
        val config = File(dir, "cmd_config.json")
        config.writeText("""{"agent_runner":{"runner_type":"local","config":{"persona":{"persona_id":"温柔"}}}}""")
        val before = config.readText()
        val state = File(dir, "persona_preset_state.json")
        state.writeText("""{"handled":["傲娇"]}""")
        val previous = JSONArray(checkNotNull(javaClass.getResourceAsStream("/preset_previous.json"))
            .bufferedReader().use { it.readText() })
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL("CREATE TABLE personas(persona_id TEXT PRIMARY KEY, system_prompt TEXT, begin_dialogs TEXT, " +
                "updated_at TEXT, tools TEXT, skills TEXT, sort_order INTEGER, folder_id TEXT)")
            for (i in 0 until previous.length()) {
                val p = previous.getJSONObject(i)
                db.execSQL("INSERT INTO personas VALUES(?,?,?,'old','tools','skills',73,'folder')",
                    arrayOf(p.getString("persona_id"), p.getString("system_prompt"), p.getJSONArray("begin_dialogs").toString()))
            }
            db.execSQL("INSERT INTO personas(persona_id,system_prompt) VALUES('自定义','只保留原文')")
            test(CompanionPersonaRepository(app), db)
            check(config.readText() == before)
            check(state.readText() == """{"handled":["傲娇"]}""")
        }
    }

    private fun eligible(repo: CompanionPersonaRepository) =
        repo.load().presets.filter { it.upgradeAvailable }.map { it.id }.toSet()

    @Test fun previousTextOnlyAndRepeatIsNoOp() = fixture { repo, db ->
        check(eligible(repo) == setOf("可爱", "温柔"))
        repo.upgradePresetsInDb(db, setOf("可爱","温柔","傲娇","自定义"))
        val snapshot = repo.load()
        check(snapshot.presets.size == 22 && snapshot.presets.all { it.examples.size == 3 && it.scenes.size == 3 })
        check(snapshot.presets.count { it.inDb } == 2)
        check(!snapshot.presets.first { it.id == "傲娇" }.inDb)
        check(snapshot.defaultId == "温柔" && snapshot.custom.single().prompt == "只保留原文")
        check(eligible(repo).isEmpty())
        snapshot.presets.filter { it.inDb }.forEach { p ->
            check(p.examples.all { it.first in p.prompt && it.second in p.prompt })
            check(p.beginDialogs.size == 2 && p.beginDialogs[1].isNotBlank())
        }
        db.rawQuery("SELECT count(*) FROM personas WHERE updated_at <> 'old' AND tools='tools' " +
            "AND skills='skills' AND sort_order=73 AND folder_id='folder'", null).use {
            check(it.moveToFirst() && it.getInt(0) == 2)
        }
        db.execSQL("CREATE TRIGGER block_repeat BEFORE UPDATE ON personas BEGIN SELECT RAISE(ABORT,'repeat'); END")
        repo.upgradePresetsInDb(db, setOf("可爱", "温柔"))
    }

    @Test fun recheckLateEditsAndIgnoreMalformedOrExtraLines() = fixture { repo, db ->
        val ids = eligible(repo)
        db.execSQL("UPDATE personas SET system_prompt=system_prompt || '自定义' WHERE persona_id='可爱'")
        db.execSQL("UPDATE personas SET begin_dialogs='[\"我的\",\"开场\"]' WHERE persona_id='温柔'")
        check(eligible(repo).isEmpty())
        repo.upgradePresetsInDb(db, ids)
        val list = repo.load().presets
        check(list.first { it.id=="可爱" }.prompt.endsWith("自定义"))
        check(list.first { it.id=="温柔" }.beginDialogs == listOf("我的","开场"))
        db.execSQL("UPDATE personas SET system_prompt=substr(system_prompt,1,length(system_prompt)-3), " +
            "begin_dialogs=replace(begin_dialogs,']',',\"\"]') WHERE persona_id='可爱'")
        db.execSQL("UPDATE personas SET begin_dialogs='malformed' WHERE persona_id='温柔'")
        check(eligible(repo).isEmpty())
    }

    @Test fun restrictToConfirmedRows() = fixture { repo, db ->
        repo.upgradePresetsInDb(db, setOf("温柔"))
        check(eligible(repo) == setOf("可爱"))
    }

    @Test fun batchRollsBackOnFailure() = fixture { repo, db ->
        db.execSQL("CREATE TRIGGER fail_second BEFORE UPDATE ON personas WHEN OLD.persona_id='温柔' " +
            "BEGIN SELECT RAISE(ABORT,'test failure'); END")
        check(runCatching { repo.upgradePresetsInDb(db, setOf("可爱","温柔")) }.isFailure)
        check(eligible(repo) == setOf("可爱","温柔"))
    }
}
