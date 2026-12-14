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
class EtaDatabaseMigration39To40Test {

    /**
     * 39 → 40：新增 `goal_criteria_json`，存量会话默认空串（＝尚未填写验收条件）。
     *
     * 幂等同样要过：addColumnIfMissing 必须能承受重复执行，否则用户从旧版本切回来
     * （降级安装后又升级）会在启动路径上直接撞 duplicate column 崩库。
     */
    @Test
    fun migration39To40AddsGoalCriteriaColumnAndStaysIdempotent() {
        val context = RuntimeEnvironment.getApplication() as Context
        val path = "migration-39-40-${UUID.randomUUID()}.db"
        try {
            val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(path)
                .callback(
                    object : SupportSQLiteOpenHelper.Callback(39) {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            db.execSQL(
                                "CREATE TABLE conversations (id TEXT NOT NULL PRIMARY KEY, " +
                                    "run_mode INTEGER NOT NULL DEFAULT 0, " +
                                    "goal_text TEXT NOT NULL DEFAULT '', " +
                                    "goal_steps_json TEXT NOT NULL DEFAULT '')",
                            )
                            db.execSQL(
                                "INSERT INTO conversations (id, run_mode, goal_text) " +
                                    "VALUES ('goal', 2, '把目标模式补上验收条件')",
                            )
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
                EtaDatabase.MIGRATION_39_40.migrate(database)
                EtaDatabase.MIGRATION_39_40.migrate(database)

                val columns = database.query("PRAGMA table_info(conversations)").use { cursor ->
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    buildSet { while (cursor.moveToNext()) add(cursor.getString(nameIndex)) }
                }
                assertEquals(
                    setOf("id", "run_mode", "goal_text", "goal_steps_json", "goal_criteria_json"),
                    columns,
                )

                database.query(
                    "SELECT id, run_mode, goal_text, goal_criteria_json FROM conversations",
                ).use { cursor ->
                    cursor.moveToFirst()
                    assertEquals("goal", cursor.getString(cursor.getColumnIndexOrThrow("id")))
                    assertEquals(2, cursor.getInt(cursor.getColumnIndexOrThrow("run_mode")))
                    assertEquals(
                        "把目标模式补上验收条件",
                        cursor.getString(cursor.getColumnIndexOrThrow("goal_text")),
                    )
                    // 存量目标没有验收条件：默认空串，面板按「尚未填写」处理，不能读成 null。
                    assertEquals("", cursor.getString(cursor.getColumnIndexOrThrow("goal_criteria_json")))
                }
            }
        } finally {
            context.deleteDatabase(path)
        }
    }
}
