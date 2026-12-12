package io.github.mangi.eta.data.db

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class EtaDatabaseMigration38To39Test {

    /**
     * 38 → 39：`run_mode` 新增并按存量 `plan_mode` 回填（1 保留成 1、0 保持 0），目标字段默认空；
     * 幂等：同一份库上重复跑不抛 duplicate column。
     */
    @Test
    fun migration38To39BackfillsRunModeFromPlanModeAndStaysIdempotent() {
        val context = RuntimeEnvironment.getApplication() as Context
        val path = "migration-38-39-${UUID.randomUUID()}.db"
        try {
            val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(path)
                .callback(
                    object : SupportSQLiteOpenHelper.Callback(38) {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            db.execSQL(
                                "CREATE TABLE conversations (id TEXT NOT NULL PRIMARY KEY, " +
                                    "plan_mode INTEGER NOT NULL DEFAULT 0, " +
                                    "plan_steps_json TEXT NOT NULL DEFAULT '')",
                            )
                            db.execSQL("INSERT INTO conversations (id, plan_mode) VALUES ('planned', 1)")
                            db.execSQL("INSERT INTO conversations (id, plan_mode) VALUES ('normal', 0)")
                        }

                        override fun onUpgrade(
                            db: SupportSQLiteDatabase,
                            oldVersion: Int,
                            newVersion: Int,
                        ) = Unit
                    },
                )
                .build()

            FrameworkSQLiteOpenHelperFactory().create(configuration).use { helper ->
                val database = helper.writableDatabase
                EtaDatabase.MIGRATION_38_39.migrate(database)
                EtaDatabase.MIGRATION_38_39.migrate(database)

                val columns = database.query("PRAGMA table_info(conversations)").use { cursor ->
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    buildSet { while (cursor.moveToNext()) add(cursor.getString(nameIndex)) }
                }
                assertEquals(
                    setOf("id", "plan_mode", "plan_steps_json", "run_mode", "goal_text", "goal_steps_json"),
                    columns,
                )

                database.query(
                    "SELECT id, run_mode, goal_text, goal_steps_json FROM conversations ORDER BY id",
                ).use { cursor ->
                    val idIndex = cursor.getColumnIndexOrThrow("id")
                    val runModeIndex = cursor.getColumnIndexOrThrow("run_mode")
                    val goalTextIndex = cursor.getColumnIndexOrThrow("goal_text")
                    val goalStepsIndex = cursor.getColumnIndexOrThrow("goal_steps_json")
                    val rows = buildList {
                        while (cursor.moveToNext()) {
                            add(
                                listOf(
                                    cursor.getString(idIndex),
                                    cursor.getInt(runModeIndex),
                                    cursor.getString(goalTextIndex),
                                    cursor.getString(goalStepsIndex),
                                ),
                            )
                        }
                    }
                    assertEquals(
                        listOf(
                            listOf("normal", 0, "", ""),
                            listOf("planned", 1, "", ""),
                        ),
                        rows,
                    )
                }
            }
        } finally {
            context.deleteDatabase(path)
        }
    }
}
