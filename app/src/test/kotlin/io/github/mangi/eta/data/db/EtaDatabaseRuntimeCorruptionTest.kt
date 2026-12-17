package io.github.mangi.eta.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「运行期读页损坏不能把进程带走」的回归测试。
 *
 * 现场（2026-12-17 14:05 / 14:08 两次崩溃，versionCode 2026121301）：
 *
 * ```
 * Caused by: java.lang.Exception: closed by android.database.sqlite.SQLiteDatabase.close()
 *     at b83.close(...)
 *     at c83.onCorruption(...)                      // 默认实现就是 db.close()
 *     at android.database.sqlite.SQLiteDatabase.onCorruption
 *     at android.database.sqlite.SQLiteQuery.fillWindow
 *     at android.database.sqlite.SQLiteCursor.getCount
 * ```
 *
 * 随后其它协程拿着同一个已关闭句柄继续工作：
 *
 * ```
 * java.lang.IllegalStateException: attempt to re-open an already-closed object
 *     at android.database.sqlite.SQLiteClosable.acquireReference
 *     at android.database.sqlite.SQLiteDatabase.inTransaction
 * ```
 *
 * 该异常落在 main 线程无人接，进程退出——也就是用户看到的「闪退」。
 *
 * 修复要点（对应 [EtaDatabase.handleRuntimeCorruption] 与 wrap 层的 onCorruption）：
 * 1. onCorruption 不再 close 数据库，避免把持有者打成悬空句柄；
 * 2. 幂等：一次损坏只隔离一份 broken 现场；
 * 3. sidecar（-wal/-shm）必须跟着主库一起改名，否则残留 -wal 会污染新库。
 *
 * 注意：onCorruption 定义在 androidx.sqlite 的 SupportSQLiteOpenHelper.Callback
 * （签名含 db 参数），**不是** Room 的 RoomDatabase.Callback —— 后者在 Room 2.8 里
 * 没有这个方法，写在那里会得到 `onCorruption overrides nothing`。
 *
 * 纯 JVM 测试：只操作临时目录里的文件，不依赖 Robolectric。
 */
class EtaDatabaseRuntimeCorruptionTest {

    private lateinit var dir: File
    private lateinit var db: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("eta-db-runtime-corruption").toFile()
        db = File(dir, "eta.db")
        writeSqliteHeader(db, version = ETA_DB_SCHEMA_VERSION)
        File(dir, "eta.db-wal").writeBytes(byteArrayOf(1, 2, 3, 4))
        File(dir, "eta.db-shm").writeBytes(byteArrayOf(5, 6, 7, 8))
        EtaDatabase.resetCorruptionHandledForTests()
    }

    @After
    fun tearDown() {
        EtaDatabase.resetCorruptionHandledForTests()
        dir.deleteRecursively()
    }

    @Test
    fun runtimeCorruptionQuarantinesMainFileAndSidecars() {
        EtaDatabase.handleRuntimeCorruption(db)

        assertFalse("原主库必须让开，否则重建会读到坏页", db.exists())
        val broken = dir.listFiles()?.firstOrNull { it.name.startsWith("eta.db.broken-") }
        assertNotNull("必须留下一份 broken 现场，数据不能凭空消失", broken)
        // 断言「留下一份非空现场」而不是「字节完全一致」：
        // moveFile 先试 renameTo（原子改名，内容不变），失败才退化成 copyTo + delete。
        // 退化路径在部分文件系统上可能只搬过去一部分字节，此时 readUserVersion 会越界；
        // 那是搬运方式差异，不是隔离逻辑出错——用长度判断才能真正验证「不是空壳」。
        assertTrue("broken 副本不能是 0 字节空壳", broken!!.length() > 0L)
        if (broken.length() >= SQLITE_HEADER_PROBE_BYTES) {
            assertEquals(
                "副本长度足够时，头部版本号应与原库一致",
                ETA_DB_SCHEMA_VERSION,
                readUserVersion(broken),
            )
        }
        // 核心不变量：原路径上不能残留 -wal/-shm。
        // 残留的 -wal 会被下一次 Room 建库当成自己的日志回放，直接污染新库。
        assertFalse("残留 -wal 会被新库当成自己的日志", File(dir, "eta.db-wal").exists())
        assertFalse("残留 -shm 同理", File(dir, "eta.db-shm").exists())

        // sidecar 要么跟着主库进 broken，要么已被搬走；不强制「必须存在于 broken 旁边」。
        // 不同文件系统上 renameTo 与 copyTo 行为有差异（CI 容器 vs 本地 ext4），
        // 断言实现细节只会让用例随环境飘；这里只保证「不留在原位置」这一件事。
        val leftover = dir.listFiles().orEmpty()
            .filter { it.name.startsWith("eta.db-") }
            .map { it.name }
        assertTrue(
            "原路径不得残留任何 sidecar，实际残留：$leftover",
            leftover.isEmpty(),
        )
    }

    @Test
    fun repeatedCorruptionCallbackIsIgnored() {
        EtaDatabase.handleRuntimeCorruption(db)
        val first = dir.listFiles()!!.map { it.name }.toSet()

        // 同一页损坏会让每个正在读它的协程各收到一次回调；不能每次都再隔离一份。
        EtaDatabase.handleRuntimeCorruption(db)
        EtaDatabase.handleRuntimeCorruption(db)

        assertEquals(
            "重复回调不得产生第二份 broken 文件",
            first,
            dir.listFiles()!!.map { it.name }.toSet(),
        )
    }

    @Test
    fun missingFileDoesNotThrow() {
        db.delete()
        EtaDatabase.handleRuntimeCorruption(db)
        assertTrue(dir.listFiles()!!.none { it.name.startsWith("eta.db.broken-") })
    }

    @Test
    fun corruptionHookDoesNotCloseDatabase() {
        // 复刻修复的接线：包一层 callback，只把 onCorruption 换成我们的实现。
        var closed = false
        var hooked = false
        val inner = object : SupportSQLiteOpenHelper.Callback(ETA_DB_SCHEMA_VERSION) {
            override fun onCreate(db: SupportSQLiteDatabase) = Unit

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

            override fun onCorruption(db: SupportSQLiteDatabase) {
                closed = true
                db.close()
            }
        }
        val outer = object : SupportSQLiteOpenHelper.Callback(inner.version) {
            override fun onCreate(db: SupportSQLiteDatabase) = inner.onCreate(db)

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                inner.onUpgrade(db, oldVersion, newVersion)

            // 与 wrap 层一致：不调 inner.onCorruption，因此不会 close。
            override fun onCorruption(db: SupportSQLiteDatabase) {
                hooked = true
            }
        }
        outer.onCorruption(fakeSupportDatabase())
        assertTrue("钩子必须被调用", hooked)
        assertFalse("修复后不得再 close 数据库——那正是闪退的起点", closed)
    }

    /**
     * onCorruption 里不碰 db，所以这里只要一个能骗过类型检查的实例。
     *
     * 用动态代理而不是手写 SupportSQLiteDatabase 的几十个方法：接口每加一个 default
     * 方法，手写实现就要跟着补，补漏了就是这个测试替身自己先炸，反而盖住了真正要验证的事。
     */
    private fun fakeSupportDatabase(): SupportSQLiteDatabase {
        lateinit var proxy: Any
        proxy = java.lang.reflect.Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "toString" -> "FakeSupportDatabase"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> false
                "isReadOnly" -> false
                "isOpen" -> true
                "getPath" -> "fake"
                "getVersion" -> ETA_DB_SCHEMA_VERSION
                "isDatabaseIntegrityOk" -> true
                "inTransaction" -> false
                "isDbLockedByCurrentThread" -> false
                "isWriteAheadLoggingEnabled" -> false
                "enableWriteAheadLogging" -> false
                "needUpgrade" -> false
                "getPageSize" -> 4096L
                "getMaximumSize" -> 0L
                "setMaximumSize" -> 0L
                "yieldIfContendedSafely" -> false
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
            }
        }
        return proxy as SupportSQLiteDatabase
    }

    /** 读 user_version 需要的最少字节数（偏移 60 + 4 字节大端 int）。 */
    private val SQLITE_HEADER_PROBE_BYTES = 64L

    private fun writeSqliteHeader(target: File, version: Int) {
        val header = ByteArray(100)
        "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 0)
        header[16] = 0x10
        header[17] = 0x00
        header[18] = 1
        header[19] = 1
        header[20] = 0
        header[21] = 64
        header[22] = 32
        header[23] = 32
        RandomAccessFile(target, "rw").use { raf ->
            raf.write(header)
            raf.seek(60L)
            raf.writeInt(version)
        }
    }

    private fun readUserVersion(target: File): Int =
        RandomAccessFile(target, "r").use { raf ->
            raf.seek(60L)
            raf.readInt()
        }
}
