package io.github.mangi.eta.agent.runtime

import android.app.Application
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.AgentOverlayStatus
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 通知卡文案：标题写任务、正文写当前动作、胶囊写状态；锁屏字段不含任务原文。 */
@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ExecutionNotificationContentTest {
    private val resources get() = RuntimeEnvironment.getApplication().resources

    @Test
    fun singleRunUsesTaskAsTitleAndActionAsText() {
        val content = ExecutionNotificationContent.of(
            resources,
            AgentOverlayStatus.GeneratingAnswer,
            taskCount = 1,
            taskTitle = TASK_TITLE,
        )
        assertEquals(TASK_TITLE, content.title)
        val expectedText = resources.getString(R.string.overlay_generating_answer)
        assertEquals(expectedText, content.text)
        // 对齐上游 fdd71fe81：Agent run 卡片不含用户原文，public* 与亮屏同源。
        assertEquals(TASK_TITLE, content.publicTitle)
        assertEquals(expectedText, content.publicText)
        assertEquals(resources.getString(R.string.execution_chip_answering), content.chipText)
    }

    @Test
    fun multipleRunsUseTaskCountAsTitle() {
        val content = ExecutionNotificationContent.of(
            resources,
            AgentOverlayStatus.Reasoning,
            taskCount = 3,
            taskTitle = TASK_TITLE,
        )
        val expected = resources.getQuantityString(R.plurals.execution_title_tasks, 3, 3)
        assertEquals(expected, content.title)
        assertEquals(expected, content.publicTitle)
        assertEquals(resources.getString(R.string.overlay_reasoning), content.text)
        // 胶囊口径以上游实现为准（f1227440e 与 source tip 一致）：只有
        // RunningTool / HostedToolRunning 走 execution_chip_running，其余状态落 else → overlay_reasoning。
        // 移植时这条断言误把「工具在跑」的胶囊套到了 Reasoning 上，实际胶囊与正文同词。
        assertEquals(resources.getString(R.string.overlay_reasoning), content.chipText)
    }

    @Test
    fun blankTaskTitleFallsBackToGenericTitle() {
        val content = ExecutionNotificationContent.of(resources, AgentOverlayStatus.Paused, 1, taskTitle = "  ")
        assertEquals(resources.getString(R.string.execution_title), content.title)
        assertEquals(resources.getString(R.string.overlay_paused), content.text)
        assertEquals(resources.getString(R.string.overlay_paused), content.publicText)
    }

    @Test
    fun idleNotificationHasNoChip() {
        val content = ExecutionNotificationContent.of(resources, status = null, taskCount = 2, taskTitle = TASK_TITLE)
        assertEquals(resources.getString(R.string.execution_title), content.title)
        assertEquals(resources.getQuantityString(R.plurals.execution_summary, 2, 2), content.text)
        assertNull(content.chipText)
    }

    @Test
    fun taskSummaryUsesFirstLineCollapsedAndTruncatedByCodePoint() {
        assertEquals("", executionTaskSummary(" \n\t "))
        assertEquals("帮我 订票", executionTaskSummary("\n  帮我\t  订票 \n第二行细节"))
        val long = "😀".repeat(60)
        assertEquals("😀".repeat(48) + "…", executionTaskSummary(long))
    }

    private companion object {
        const val TASK_TITLE = "帮我订明天去上海的高铁"
    }
}
