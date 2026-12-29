package io.github.mangi.eta.ui.app

import io.github.mangi.eta.ui.model.AgentChatHomeUiState

/**
 * 占位会话补载完成时的合并口径。
 *
 * messages / journal / history 以库里读到的 [loaded] 为真值；其余分两类：
 *
 * 1. 瞬时 UI 状态（草稿、待发送图片、排队消息、编辑态等）只在内存里，补载必须留住；
 * 2. **用户在补载窗口内手改的会话元数据**（runMode、计划清单、目标三件套）同样以内存
 *    [base] 为准。旧实现只留第 1 类，于是「打开会话后立刻在目标面板保存」会被随后
 *    落地的补载结果冲回库里的旧值（通常是空），表现就是保存不回显、再打开编辑为空。
 *    库内目标只由 UI 持久化写入，补载读到的值不可能比内存更新——内存里要么是占位
 *    元数据（与库一致），要么是用户刚保存的新值，所以 base 胜出是安全的。
 */
internal fun mergeLoadedConversationState(
    loaded: AgentChatHomeUiState,
    base: AgentChatHomeUiState?,
    placeholderInput: String,
): AgentChatHomeUiState {
    if (base == null) return loaded
    return loaded.copy(
        input = base.input.ifBlank { placeholderInput },
        isStreaming = base.isStreaming,
        isCompacting = base.isCompacting,
        thinkingEnabled = base.thinkingEnabled,
        reasoningEffort = base.reasoningEffort,
        availableReasoningEfforts = base.availableReasoningEfforts,
        pendingImages = base.pendingImages,
        pendingFileReferences = base.pendingFileReferences,
        queuedMessages = base.queuedMessages,
        inputSyncVersion = base.inputSyncVersion,
        messageEdit = base.messageEdit,
        searchJump = base.searchJump,
        resumableRun = base.resumableRun,
        commandConfirm = base.commandConfirm,
        inputResetToken = base.inputResetToken,
        pendingMessageRefs = base.pendingMessageRefs,
        runMode = base.runMode,
        planSteps = base.planSteps,
        goalText = base.goalText,
        goalSteps = base.goalSteps,
        goalCriteria = base.goalCriteria,
    )
}
