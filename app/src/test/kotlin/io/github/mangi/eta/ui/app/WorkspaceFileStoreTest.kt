package io.github.mangi.eta.ui.app

import android.app.Application
import android.net.Uri
import io.github.mangi.eta.agent.terminal.FileToolBackend
import io.github.mangi.eta.agent.terminal.FileToolStat
import io.github.mangi.eta.agent.terminal.FileToolKind
import io.github.mangi.eta.agent.terminal.LocalFileToolBackend
import org.junit.Assert.assertArrayEquals
import io.github.mangi.eta.agent.terminal.TerminalPrivateStorage
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(EtaRobolectricTestRunner::class)
@Config(application = Application::class)
class WorkspaceFileStoreTest {
    @Test
    fun exportUsesThePrivilegedBackendForAnAppUnreadableArtifact() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val bytes = ByteArray(70_000) { (it % 256).toByte() }
        var reads = 0
        // 用命名参数传 backendFor：构造函数新增 rootPath 之后，尾随 lambda 会绑到最后一个参数，
        // 导致类型不匹配。
        val store = WorkspaceFileStore(context, backendFor = { root ->
            object : FileToolBackend by LocalFileToolBackend(root) {
                override val identity = "root"
                override fun stat(path: String) = FileToolStat(path, "root.bin", FileToolKind.FILE, bytes.size.toLong(), "revision")
                override fun readBytes(path: String, offset: Long, limit: Int): ByteArray {
                    reads++
                    return bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + limit))
                }
            }
        })
        val destination = File(context.cacheDir, "export.bin")
        store.exportFile("root.bin", Uri.fromFile(destination))
        assertArrayEquals(bytes, destination.readBytes())
        assertTrue(reads > 1)
    }

    @Test
    fun freshWorkspaceCanBeListedWithoutRuntimeInitialization() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        // 浏览根是 root 工作区（真机路径由 TerminalRuntime.ROOT_WORKSPACE_PATH 决定），
        // 纯 JVM 下不存在，因此注入一个临时目录来验证「空目录能列出来、且不抛异常」。
        val root = File(context.cacheDir, "workspace-root-${System.nanoTime()}").apply { mkdirs() }
        try {
            val store = WorkspaceFileStore(context, rootPath = root.absolutePath)
            assertTrue(store.list("").isEmpty())
        } finally {
            root.deleteRecursively()
        }
        assertTrue(TerminalPrivateStorage.workspace(context.filesDir).isDirectory)
    }

    @Test
    fun existingWorkspaceFilesRemainVisible() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val root = File(context.cacheDir, "workspace-root-${System.nanoTime()}").apply { mkdirs() }
        val saved = File(root, "saved.txt").apply { writeText("saved") }
        try {
            val entries = WorkspaceFileStore(context, rootPath = root.absolutePath).list("")

            assertEquals(listOf("saved.txt"), entries.map { it.path })
            assertEquals("saved", saved.readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
