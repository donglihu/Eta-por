package io.github.mangi.eta.data.repository

import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 全量包还原不得用坏库覆盖现有的好库。
 *
 * 事故链：备份里的 eta.db 已经损坏/为空 -> 直接铺回 dataDir -> 当前库与最新 MCP 被一起盖掉。
 * 现在先校验暂存库（文件头 + PRAGMA quick_check），不通过就整单拒绝并保留暂存区。
 */
@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class EtaFullBackupRestoreSafetyTest {

    @Test
    fun corruptStagedDatabaseIsRejectedAndLiveDatabaseIsKept() {
        val context = RuntimeEnvironment.getApplication()
        val live = context.getDatabasePath("eta.db")
        live.parentFile?.mkdirs()
        live.writeText("live-db-sentinel")
        val stagingRoot = File(context.filesDir, "restore-staging")
        val staged = File(stagingRoot, "private/databases/eta.db")
        staged.parentFile?.mkdirs()
        staged.writeText("not a sqlite database")
        try {
            assertFalse(EtaFullBackupArchive.applyPendingRestore(context))
            assertEquals("live-db-sentinel", live.readText())
            assertTrue("坏备份暂存区应保留供排查", staged.isFile)
        } finally {
            stagingRoot.deleteRecursively()
            live.delete()
        }
    }
}
