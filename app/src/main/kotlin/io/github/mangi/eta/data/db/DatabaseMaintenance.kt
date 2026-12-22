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
     * 关闭 SQLite 的 auto_vacuum（FULL）。
     *
     * 本机三次损坏（12-17 / 12-18 / 12-22）全部是 pointer-map 错乱
     * （`Bad ptr map entry` / `2nd reference to page`），而 ptrmap 只在 auto_vacuum != NONE
     * 时存在：FULL 模式每次提交都可能搬页并改写 ptrmap，遇到外部 root shell 或不同版本
     * sqlite3 同时写 WAL 时最先被打坏。PRAGMA 改完必须 VACUUM 才落盘，所以只在检测到
     * 非 NONE 时执行一次；之后启动只做一次 PRAGMA 查询，无额外开销。
     *
     * 同一连接上 PRAGMA + VACUUM 才会改写文件头：实测（sqlite3 3.50.1 + 本机 83MB 真实库副本）
     * 分两个连接调用时 auto_vacuum 仍是 1，同一连接里才降到 0。所以执行后必须回读校验，
     * 没生效就重试一次并报错，不能「跑完就当成功」。
     *
     * 返回 true 表示本次确实完成了迁移；失败只记日志，不影响启动。
     */
    suspend fun disableAutoVacuumOnce(context: Context): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val database = EtaDatabase.get(context.applicationContext).openHelper.writableDatabase
            val current = readAutoVacuum(database)
            if (current == 0) return@runCatching false
            if (current < 0) error("无法读取 auto_vacuum")
            // VACUUM 要排他锁：启动期其它协程可能正开着读写连接，先等锁再动手。
            database.execSQL("PRAGMA busy_timeout = 5000")
            repeat(2) {
                database.execSQL("PRAGMA auto_vacuum = NONE")
                database.execSQL("VACUUM")
                if (readAutoVacuum(database) == 0) {
                    EtaTrace.log(
                        "db.repair",
                        "auto_vacuum=$current 已关闭为 NONE 并完成 VACUUM，消除页搬移导致的 ptrmap 损坏风险",
                        AppLogLevel.WARN,
                    )
                    return@runCatching true
                }
            }
            error("VACUUM 后 auto_vacuum 仍为 ${readAutoVacuum(database)}")
        }.getOrElse { error ->
            EtaTrace.log(
                "db.repair",
                "关闭 auto_vacuum 失败：type=${error.javaClass.simpleName} message=${error.message.orEmpty()}",
                AppLogLevel.WARN,
            )
            false
        }
    }

    /** 读当前 auto_vacuum 模式；读不出返回 -1。 */
    private fun readAutoVacuum(database: SupportSQLiteDatabase): Int =
        database.query("PRAGMA auto_vacuum").use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else -1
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
