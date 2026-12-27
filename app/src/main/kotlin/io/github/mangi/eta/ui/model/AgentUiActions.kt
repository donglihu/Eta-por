package io.github.mangi.eta.ui.model

import io.github.mangi.eta.data.model.ReasoningEffort

sealed interface AgentHomeAction {
    data object ResumeInterruptedRun : AgentHomeAction
    data object DismissInterruptedRun : AgentHomeAction
    data object CompactContext : AgentHomeAction
    data class ReasoningEffortChanged(val effort: ReasoningEffort) : AgentHomeAction
    /** 会话框开关：切 Plan 模式（先规划再执行）。 */
    data class PlanModeChanged(val enabled: Boolean) : AgentHomeAction
    /** 会话运行模式循环：0=普通、1=计划、2=目标；面板上三态点按。 */
    data class RunModeChanged(val runMode: Int) : AgentHomeAction
    /** 任务清单右上角叉号：清掉本会话的计划，不删消息。 */
    data object ClearPlan : AgentHomeAction
    /** 目标面板右上角叉号：清掉本会话的目标描述与目标步骤，runMode 不变，不删消息。 */
    data object ClearGoal : AgentHomeAction
    /** 目标编辑弹窗保存：目标描述与验收条件一起写回当前会话（runMode 不变）。 */
    data class GoalEdited(val goalText: String, val criteriaLines: List<String>) : AgentHomeAction
    data class ModelSelected(val modelId: String) : AgentHomeAction
    data class SubmitMessage(val text: String) : AgentHomeAction

    /** 跳到指定会话：别的会话有卡在等时，点提示直接过去。 */
    data class OpenConversation(val conversationKey: String) : AgentHomeAction
    data class InterruptAndSubmitMessage(val text: String) : AgentHomeAction
    data class QueueMessage(val text: String) : AgentHomeAction
    data class SteerQueuedMessage(val id: String) : AgentHomeAction
    data class RecallQueuedMessage(val id: String, val currentDraftText: String) : AgentHomeAction
    data class RemoveQueuedMessage(val id: String) : AgentHomeAction
    data object StopRun : AgentHomeAction
    data object PauseRun : AgentHomeAction
    data object ResumeRun : AgentHomeAction
    data class ImageAttached(val uri: String) : AgentHomeAction
    data class RemoveImage(val id: String) : AgentHomeAction
    data class FilesAttached(val uris: List<String>) : AgentHomeAction
    data class FolderAttached(val uri: String) : AgentHomeAction
    data class FilePathAttached(val path: String) : AgentHomeAction
    data class RemoveFileReference(val id: String) : AgentHomeAction
    data class EditMessage(val id: String) : AgentHomeAction
    data object CancelMessageEdit : AgentHomeAction
    data object SearchJumpConsumed : AgentHomeAction
    /** 会话框上方小白条上滑：打开会话导航面板。 */
    data object OpenConversationNavigator : AgentHomeAction
    /** 命令确认卡：确认执行 / 收起。 */
    data object ConfirmAgentCommand : AgentHomeAction
    /** 面板里点了一条（命令 / 技能 / 模型），按条目 key 回查。 */
    data class PickPaletteEntry(val entryKey: String) : AgentHomeAction
    data object CloseCommandPalette : AgentHomeAction
    /** 长按面板条目：摊开完整描述。 */
    data class ShowPaletteEntryDetail(val entryKey: String) : AgentHomeAction
    data object DismissCommandResult : AgentHomeAction
    /** 工具与技能面板：切换某个 MCP 服务器 / 技能的启用状态。 */
    data class ToggleMcpServer(val serverId: String, val enabled: Boolean) : AgentHomeAction
    data class ToggleSkill(val skillId: String, val enabled: Boolean) : AgentHomeAction
    /** @ 引用：挂上 / 去掉一条历史消息。 */
    data class AttachMessageReference(val reference: MessageReferenceUi) : AgentHomeAction
    data class RemoveMessageReference(val messageId: String) : AgentHomeAction
    /** 技能引用：长按技能栏加入会话引用；skillId 用于加载 SKILL.md 正文块。 */
    data class AttachSkillReference(val skillId: String, val name: String) : AgentHomeAction
    data class RemoveSkillReference(val skillId: String) : AgentHomeAction
    /** MCP 服务器引用：长按 MCP 行加入会话引用。 */
    data class AttachMcpReference(val serverId: String, val name: String) : AgentHomeAction
    data object DismissAgentCommandConfirm : AgentHomeAction
    data class DeleteMessage(val id: String) : AgentHomeAction
    data class RegenerateMessage(val id: String) : AgentHomeAction
    data class SelectReplyCandidate(val id: String, val index: Int) : AgentHomeAction
    /** 以这条消息为分叉点，复制出一条新会话。 */
    data class ForkMessage(val id: String) : AgentHomeAction
    data object OpenTools : AgentHomeAction
    data object OpenSkills : AgentHomeAction
    data object OpenPermissions : AgentHomeAction
    data object OpenSystemEnhance : AgentHomeAction
    data object OpenSettings : AgentHomeAction
    data object OpenBrowser : AgentHomeAction
    data object ExpandRunTrace : AgentHomeAction
}

sealed interface PermissionHealthAction {
    data class OpenItemAction(val itemId: String) : PermissionHealthAction
    data object NavigateBack : PermissionHealthAction
}

sealed interface AgentToolsAction {
    data object OpenEnhancements : AgentToolsAction
    data object OpenPermissions : AgentToolsAction
    data object NavigateBack : AgentToolsAction
    data object OpenBrowser : AgentToolsAction
    data object OpenWebToolsSettings : AgentToolsAction
    data object OpenImageGenSettings : AgentToolsAction
    /** 单个工具开关；enabled = false 表示写入禁用集合。下一轮对话才生效。 */
    data class ToggleTool(val toolId: String, val enabled: Boolean) : AgentToolsAction
    /** 整组批量开关；只作用于该组内可开关的工具。 */
    data class ToggleGroup(val groupId: String, val enabled: Boolean) : AgentToolsAction
}

sealed interface AgentSkillsAction {
    data object NavigateBack : AgentSkillsAction
    data class ImportZip(val uri: String) : AgentSkillsAction
    data object ConfirmZipReplacement : AgentSkillsAction
    data object CancelZipReplacement : AgentSkillsAction
    data object DismissNotice : AgentSkillsAction
    data class ToggleSkill(val skillId: String, val enabled: Boolean) : AgentSkillsAction
    data class DeleteSkill(val skillId: String) : AgentSkillsAction
    data class ReinstallBuiltin(val skillId: String) : AgentSkillsAction
    data object OpenStore : AgentSkillsAction
}

sealed interface AgentSystemEnhanceAction {
    data object NavigateBack : AgentSystemEnhanceAction
    data object RequestRoot : AgentSystemEnhanceAction
    data object RefreshRoot : AgentSystemEnhanceAction
}

sealed interface AgentMemoryAction {
    data object NavigateBack : AgentMemoryAction
    data class ToggleEnabled(val enabled: Boolean) : AgentMemoryAction
    data class ToggleAutoMemory(val enabled: Boolean) : AgentMemoryAction
    data class ToggleAutoSkills(val enabled: Boolean) : AgentMemoryAction
    data class ToggleAutoCompact(val enabled: Boolean) : AgentMemoryAction
    /** 自定义核心记忆注入预算；0 表示恢复自动。 */
    data class SetCoreBudget(val chars: Int) : AgentMemoryAction
    /** 自定义标题索引注入预算；0 表示恢复自动。 */
    data class SetHeadingBudget(val chars: Int) : AgentMemoryAction
    /** 两项预算一起恢复自动（跟随上下文窗口）。 */
    data object ResetBudgets : AgentMemoryAction
    /** 立即把 MEMORY.md 镜像备份到工作区 memory/。 */
    data object BackupNow : AgentMemoryAction
    data class DraftChanged(val content: String) : AgentMemoryAction
    data object Save : AgentMemoryAction
    data object Clear : AgentMemoryAction
    data object DismissNotice : AgentMemoryAction
}
