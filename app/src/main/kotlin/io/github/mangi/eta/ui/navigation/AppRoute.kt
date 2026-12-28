package io.github.mangi.eta.ui.navigation

import kotlinx.serialization.Serializable
import top.yukonga.miuix.kmp.nav.core.NavKey

@Serializable
sealed interface AppRoute : NavKey {
    @Serializable
    data object Home : AppRoute

    @Serializable
    data object Browser : AppRoute

    @Serializable
    data object Terminal : AppRoute

    /** 内置代码编辑器（自 aicode 移植）：[path] 为工作区相对路径，[line] 为打开后要跳到的行（1 起）。 */
    @Serializable
    data class FileEditor(val path: String, val line: Int = 0) : AppRoute

    /**
     * Git 全屏页（完全克隆 aicode GitScreen，2026-11-28 改造）：顶栏胶囊第四段推入。
     * 仓库绑定根固定为工作区 projects 目录（EtaGitRepository），这是与 aicode 的唯一差异。
     */
    @Serializable
    data object Git : AppRoute

    /** Git diff 全屏页（下一批实现）：[filePath] 仓库相对路径，[staged] 是否查看暂存区差异。 */
    @Serializable
    data class GitDiff(val filePath: String, val staged: Boolean = false) : AppRoute


    /** Git 凭据与署名独立页（署名 git config + 凭据 /root/.git-credentials 多 host 存储）。 */
    @Serializable
    data object GitCredentials : AppRoute

    @Serializable
    data object Tools : AppRoute

    @Serializable
    data object WebToolsSettings : AppRoute

    @Serializable
    data object ImageGenSettings : AppRoute

    @Serializable
    data object ImageGenGallery : AppRoute

    @Serializable
    data object ConversationTitleSettings : AppRoute

    @Serializable
    data object Skills : AppRoute

    @Serializable
    data object SkillStore : AppRoute

    @Serializable
    data object Subagents : AppRoute

    @Serializable
    data object Characters : AppRoute

    @Serializable
    data object ExpertCenter : AppRoute

    @Serializable
    data class ExpertDetail(val expertName: String) : AppRoute

    @Serializable
    data class CharacterDetail(val characterId: String) : AppRoute

    @Serializable
    data class CharacterEditor(val characterId: String? = null) : AppRoute

    @Serializable
    data object CharacterPersona : AppRoute

    @Serializable
    data class CharacterMemory(val characterId: String) : AppRoute

    @Serializable
    data object Permissions : AppRoute

    @Serializable
    data object SystemEnhance : AppRoute

    @Serializable
    data object Settings : AppRoute

    @Serializable
    data object AppearanceSettings : AppRoute

    @Serializable
    data object SpeechSettings : AppRoute

    @Serializable
    data object SpeechRecognition : AppRoute

    @Serializable
    data object SpeechSynthesis : AppRoute

    @Serializable
    data object DataBackup : AppRoute

    @Serializable
    data object Memory : AppRoute
    /** 定时任务列表页。 */
    @Serializable
    data object ScheduledTasks : AppRoute

    /** 定时任务详情页：[taskId] 为目标任务。 */
    @Serializable
    data class ScheduledTaskDetail(val taskId: String) : AppRoute

    /** 定时任务新建/编辑页：[taskId] 为空表示新建，[presetId] 用于从灵感模板起稿。 */
    @Serializable
    data class ScheduledTaskEditor(
        val taskId: String? = null,
        val presetId: String? = null,
    ) : AppRoute

    @Serializable
    data object SelfCheck : AppRoute

    @Serializable
    data object DiagnosticsCenter : AppRoute

    @Serializable
    data object DiagnosticsPatrol : AppRoute

    @Serializable
    data object McpServerHost : AppRoute

    @Serializable
    data object McpServerCalls : AppRoute

    @Serializable
    data object MemoryDocument : AppRoute

    @Serializable
    data object PromptStudio : AppRoute

    @Serializable
    data object PromptEditor : AppRoute

    @Serializable
    data object PromptVersions : AppRoute

    @Serializable
    data object PromptTools : AppRoute

    @Serializable
    data object PromptPresets : AppRoute

    @Serializable
    data object PromptSnapshots : AppRoute

    @Serializable
    data class PromptSnapshotDetail(val fileName: String) : AppRoute

    @Serializable
    data class PromptPresetEditor(val name: String? = null) : AppRoute

    @Serializable
    data object PromptIntegrity : AppRoute

    @Serializable
    data object PromptEffective : AppRoute

    /** segment = -1 表示工具清单，>=0 表示第 N 段 system 消息。 */
    @Serializable
    data class PromptEffectiveItem(val segment: Int) : AppRoute

    @Serializable
    data object PromptToolGroups : AppRoute

    @Serializable
    data object ConversationCategories : AppRoute

    @Serializable
    data object LinuxEnvironment : AppRoute

    @Serializable
    data object LocalMagpie : AppRoute

    @Serializable
    data object SharedFolders : AppRoute

    @Serializable
    data object Workspace : AppRoute

    @Serializable
    data class LinuxFiles(val distribution: String) : AppRoute

    @Serializable
    data object ModelProviders : AppRoute

    @Serializable
    data object CommunityCatalog : AppRoute

    @Serializable
    data class CommunityCatalogProvider(val catalogId: String) : AppRoute

    @Serializable
    data object McpServers : AppRoute

    @Serializable
    data object GitHubAccount : AppRoute

    @Serializable
    data class McpServerDetail(val serverId: String) : AppRoute

    @Serializable
    data class ModelProviderDetail(val providerId: String) : AppRoute

    @Serializable
    data class ModelProviderNew(val providerType: NewProviderType) : AppRoute

    @Serializable
    data class ModelEditor(val providerId: String, val modelId: String? = null) : AppRoute
}

@Serializable
enum class NewProviderType { OpenAiCompatible, Anthropic, Gemini }
