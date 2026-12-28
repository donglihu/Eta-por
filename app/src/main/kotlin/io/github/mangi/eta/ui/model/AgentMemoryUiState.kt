package io.github.mangi.eta.ui.model

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import io.github.mangi.eta.data.mind.MindSettings
import io.github.mangi.eta.data.mind.MindVolume
import io.github.mangi.eta.data.repository.AgentMemoryStore

@Immutable
internal data class MindStructuredItemUi(
    val key: String,
    val sectionTitle: String,
    val text: String,
    val startLine: Int,
    val endLine: Int,
    val isBullet: Boolean = true,
)

@Immutable
internal data class MindStructuredSectionUi(
    val title: String,
    val level: Int = 2,
    val items: List<MindStructuredItemUi> = emptyList(),
    val isCanonical: Boolean = true,
)

@Immutable
internal data class MindVolumeUiState(
    val volume: MindVolume,
    val draft: String = "",
    val savedContent: String = "",
    val savedRevision: String = "",
    val draftBytes: Int = 0,
    val maxBytes: Int = volume.maxBytes,
    val updatedAtMs: Long = 0L,
    val isDefaultSkeleton: Boolean = false,
    val sections: List<MindStructuredSectionUi> = emptyList(),
    val hasConflict: Boolean = false,
) {
    val hasUnsavedChanges: Boolean
        get() = draft != savedContent
}

@Immutable
internal data class MindHistoryEntryUi(
    val snapshotId: String,
    val revision: String,
    val byteSize: Int,
    val lineCount: Int,
    val createdAtMs: Long,
    val reason: String,
)

@Immutable
internal sealed interface MindPulseUiState {
    data object Idle : MindPulseUiState

    data class Running(
        val stageLabel: String,
        val startedAtMs: Long,
    ) : MindPulseUiState

    data class Completed(
        val summary: String,
        val timestampMs: Long,
    ) : MindPulseUiState
}

@Stable
internal class MindStudioCallbacks(
    val onSelectVolume: (MindVolume) -> Unit = {},
    val onToggleRawMarkdownMode: () -> Unit = {},
    val onTriggerManualPulse: () -> Unit = {},
    val onAddItem: (volume: MindVolume, sectionTitle: String, text: String) -> Unit = { _, _, _ -> },
    val onEditItem: (volume: MindVolume, item: MindStructuredItemUi, newText: String) -> Unit = { _, _, _ -> },
    val onForgetItem: (volume: MindVolume, item: MindStructuredItemUi) -> Unit = { _, _ -> },
    val onRefreshHistory: (MindVolume) -> Unit = {},
    val onReadHistoryContent: suspend (volume: MindVolume, snapshotId: String) -> String? = { _, _ -> null },
    val onRollbackHistory: (volume: MindVolume, snapshotId: String) -> Unit = { _, _ -> },
    val onReloadLatestAfterConflict: (MindVolume) -> Unit = {},
    val onDismissConflict: (MindVolume) -> Unit = {},
    val onReadBrief: suspend (slug: String) -> MindBriefReaderUi? = { null },
    val onExportBrief: (slug: String) -> Unit = {},
    val onDeleteBrief: (slug: String) -> Unit = {},
    val onSetMindEnabled: (Boolean) -> Unit = {},
    val onSetMultiSourceEnabled: (Boolean) -> Unit = {},
    val onSetProactiveNotificationsEnabled: (Boolean) -> Unit = {},
    val onUpdateExcludedPackages: (Set<String>) -> Unit = {},
) {
    companion object {
        val Empty = MindStudioCallbacks()
    }
}

@Immutable
internal data class AgentMemoryUiState(
    val enabled: Boolean = true,
    val autoMemoryEnabled: Boolean = true,
    val autoCompactEnabled: Boolean = true,
    val autoSkillsEnabled: Boolean = true,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    val draft: String = "",
    val savedContent: String = "",
    val draftBytes: Int = 0,
    val maxBytes: Int = AgentMemoryStore.MAX_FILE_BYTES,
    /** 实际生效的核心注入字符数（滑杆值或自动计算值）。 */
    val coreBudgetChars: Int = 8_000,
    /** 用户自定义的核心预算；0 表示自动。 */
    val coreBudgetOverride: Int = 0,
    /** 实际生效的标题索引注入字符数。 */
    val headingBudgetChars: Int = 1_500,
    /** 用户自定义的索引预算；0 表示自动。 */
    val headingBudgetOverride: Int = 0,
    /** 记忆自动备份的最近状态摘要：成功显示路径，失败显示真实原因。 */
    val backupSummary: String? = null,
    val notice: String? = null,
    val activeVolume: MindVolume = MindVolume.FOCUS,
    val volumes: Map<MindVolume, MindVolumeUiState> = emptyMap(),
    val isRawMarkdownMode: Boolean = false,
    val briefs: List<MindBriefSummaryUi> = emptyList(),
    val historyEntries: List<MindHistoryEntryUi> = emptyList(),
    val mindSettings: MindSettings = MindSettings(),
    val pulseState: MindPulseUiState = MindPulseUiState.Idle,
    val callbacks: MindStudioCallbacks = MindStudioCallbacks.Empty,
) {
    val activeVolumeState: MindVolumeUiState?
        get() = volumes[activeVolume]

    val hasUnsavedChanges: Boolean get() = draft != savedContent
    val canSave: Boolean
        get() = !isLoading && !isSaving && hasUnsavedChanges &&
            draftBytes <= maxBytes
}
