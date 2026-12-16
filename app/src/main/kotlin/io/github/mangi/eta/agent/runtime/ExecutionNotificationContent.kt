package io.github.mangi.eta.agent.runtime

import android.content.res.Resources
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.AgentOverlayStatus
import io.github.mangi.eta.agent.overlay.localizedText

/**
 * 执行通知的展示内容（对齐上游 v4.0.2 `fdd71fe81`）：
 * 标题展示当前模型名（定时任务展示任务名），正文展示当前动作，胶囊只放状态词。
 * 卡片不再包含用户提问原文，亮屏与锁屏展示一致。
 *
 * 正文必须始终非空：ColorOS 流体云按字段重排，但 HyperOS、MagicOS 等直接使用 AOSP 模板，
 * 仅有标题的提升态卡片在这些系统上会让左侧图标压住操作按钮。
 */
internal data class ExecutionNotificationContent(
    val title: String,
    val text: String,
    val publicTitle: String,
    val publicText: String,
    /** 状态栏胶囊短文本；null 表示当前没有 Agent run，不申请提升。 */
    val chipText: String?,
) {
    companion object {
        fun of(
            resources: Resources,
            status: AgentOverlayStatus?,
            taskCount: Int,
            taskTitle: String,
        ): ExecutionNotificationContent {
            val defaultTitle = resources.getString(R.string.execution_title)
            if (status == null) {
                val summary = resources.getQuantityString(R.plurals.execution_summary, taskCount, taskCount)
                return ExecutionNotificationContent(defaultTitle, summary, defaultTitle, summary, chipText = null)
            }
            val chip = status.chipText(resources)
            val title = if (taskCount > 1) {
                resources.getQuantityString(R.plurals.execution_title_tasks, taskCount, taskCount)
            } else {
                taskTitle.ifBlank { defaultTitle }
            }
            val text = status.localizedText(resources)
            return ExecutionNotificationContent(
                title = title,
                text = text,
                // public* 与亮屏展示同源：卡片本身已不含用户原文，无需再另做一套脱敏文案。
                publicTitle = title,
                publicText = text,
                chipText = chip,
            )
        }

        /** 状态栏胶囊约 7 个字符可完整显示；工具名等具体动作只留在正文。 */
        private fun AgentOverlayStatus.chipText(resources: Resources): String = when (this) {
            is AgentOverlayStatus.RunningTool, is AgentOverlayStatus.HostedToolRunning ->
                resources.getString(R.string.execution_chip_running)
            AgentOverlayStatus.Paused -> resources.getString(R.string.overlay_paused)
            AgentOverlayStatus.Stopping -> resources.getString(R.string.overlay_stopping)
            AgentOverlayStatus.GeneratingAnswer -> resources.getString(R.string.execution_chip_answering)
            else -> resources.getString(R.string.overlay_reasoning)
        }
    }
}

/** 优先展示用户可见的模型显示名；未配置时取模型 ID 末段（去掉 provider/ 前缀）。 */
internal fun executionModelLabel(modelDisplayName: String, model: String): String {
    val preferred = executionTaskSummary(modelDisplayName)
    if (preferred.isNotEmpty()) return preferred
    return executionTaskSummary(model.trim().substringAfterLast('/'))
}

/** 取首个非空行并折叠空白，按码点截断；通知标题单行展示，过长原文没有意义且会放大刷新签名。 */
internal fun executionTaskSummary(text: String): String {
    val line = text.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty) ?: return ""
    val collapsed = line.replace(WHITESPACE, " ")
    if (collapsed.codePointCount(0, collapsed.length) <= MAX_TASK_SUMMARY_CODE_POINTS) return collapsed
    return collapsed.substring(0, collapsed.offsetByCodePoints(0, MAX_TASK_SUMMARY_CODE_POINTS)).trimEnd() + "…"
}

private const val MAX_TASK_SUMMARY_CODE_POINTS = 48
private val WHITESPACE = Regex("\\s+")
