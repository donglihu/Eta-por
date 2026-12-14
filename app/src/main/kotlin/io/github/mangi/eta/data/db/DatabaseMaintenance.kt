package io.github.mangi.eta.data.db

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.eta.core.AppLogLevel
import io.github.mangi.eta.core.EtaTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * SQLite 一致性体检与索引修复。
 *
 * 为什么要有它：索引 B 树损坏（典型报告是 `wrong # of entries in index`）不会让 App 崩，
 * 而是让**随机一条** UPDATE/INSERT 抛 `database disk image is malformed`——报出来的症状是
 * 「无法保存对话」这类和真实病因毫无关系的提示，用户与开发者都会被带偏。
 * `REINDEX` 只重建索引 B 树、不动任何表数据，是这类故障的最小修复面。
 */
internal object DatabaseMaintenance {
    enum class Verdict {
        /** 体检通过，没有任何异常行。 */
        HEALTHY,

        /** 发现异常并已重建索引，复检通过。 */
        REPAIRED,

        /** 重建索引后仍然异常：需要人工介入（导出备份后处理，而不是继续重建）。 */
        STILL_BROKEN,
    }

    data class Report(
        val verdict: Verdict,
        val problems: List<String>,
    )

    suspend fun checkAndRepair(context: Context): Report = withContext(Dispatchers.IO) {
        val database = EtaDatabase.get(context.applicationContext).openHelper.writableDatabase
        val before = integrityProblems(database)
        if (before.isEmpty()) return@withContext Report(Verdict.HEALTHY, emptyList())
        EtaTrace.log(
            "db.repair",
            "integrity_check 发现 ${before.size} 条异常，开始 REINDEX：${before.take(3).joinToString("；")}",
            AppLogLevel.WARN,
        )
        val reindexFailure = runCatching { database.execSQL("REINDEX") }.exceptionOrNull()
        if (reindexFailure != null) {
            EtaTrace.log(
                "db.repair",
                "REINDEX 失败：type=${reindexFailure.javaClass.simpleName}",
                AppLogLevel.ERROR,
            )
            return@withContext Report(Verdict.STILL_BROKEN, before + "REINDEX 失败：${reindexFailure.message.orEmpty()}")
        }
        val after = integrityProblems(database)
        if (after.isEmpty()) {
            EtaTrace.log("db.repair", "REINDEX 完成，复检通过（修复前 ${before.size} 条异常）")
            Report(Verdict.REPAIRED, before)
        } else {
            EtaTrace.log(
                "db.repair",
                "REINDEX 后仍有 ${after.size} 条异常：${after.take(3).joinToString("；")}",
                AppLogLevel.ERROR,
            )
            Report(Verdict.STILL_BROKEN, after)
        }
    }

    /**
     * 取 integrity_check 的异常行。
     *
     * `Page N: never used` 是空闲页残留，SQLite 自己也只当提示（后续 VACUUM 才回收），
     * 把它算成「有问题」会让每次体检都报异常，等于把真正的一致性错误埋掉。
     */
    private fun integrityProblems(database: SupportSQLiteDatabase): List<String> {
        val problems = mutableListOf<String>()
        runCatching {
            database.query("PRAGMA integrity_check").use { cursor ->
                while (cursor.moveToNext()) {
                    val line = cursor.getString(0).orEmpty().trim()
                    if (line.isEmpty() || line.equals("ok", ignoreCase = true)) continue
                    if (line.contains("never used", ignoreCase = true)) continue
                    problems += line
                }
            }
        }.onFailure { failure ->
            problems += "integrity_check 无法执行：${failure.message.orEmpty()}"
        }
        return problems
    }
}
