package io.github.mangi.eta.agent.terminal

import java.io.File
import org.json.JSONObject

/**
 * 同一次运行固定目录和 Linux 环境；Android 默认身份为普通应用身份（user），
 * root 须显式 identity="root"；Linux 身份由后端决定（chroot=root / proot=user）。
 *
 * 工作区规则唯一来源在 [androidWorkspaceFor]、[linuxWorkspacePath] 与 [linuxHostWorkspacePath]：
 * Root 身份的 Android 工作区与 chroot 后端的 Linux `/workspace` 是同一物理目录，App 身份只能使用私有工作区。
 */
internal data class TerminalExecutionContext(
    val linuxEnvironment: TerminalEnvironment,
    val linuxRootfsPath: String?,
    val userWorkspacePath: String = TerminalRuntime.userWorkspacePath,
    /** 当前共享文件夹配置；双向路径换算（linuxPathOf/androidPathOf）优先按它解析。 */
    val sharedMounts: List<SharedFolderMount> = emptyList(),
    /** 所有文件访问权限；null 表示按当前系统授权实时判断，只在换算 PRoot 共享存储路径时读取。 */
    val publicStorageGranted: Boolean? = null,
) {
    init {
        require(linuxEnvironment.isLinux)
    }

    /** App 私有工作区；Root 身份的默认目录走 [androidWorkspaceFor]。 */
    val androidWorkspacePath: String
        get() = userWorkspacePath

    val linuxBackend: LinuxExecutionBackend
        get() = LinuxEnvironmentPaths.backendOf(linuxRootfsPath)

    val linuxIdentity: String
        get() = if (linuxBackend == LinuxExecutionBackend.PROOT) "user" else "root"

    val linuxWorkspacePath: String
        get() = TerminalRuntime.LINUX_WORKSPACE_PATH

    /** Linux 中能否看到宿主共享存储：chroot 始终挂载，PRoot 仅在授予所有文件访问权限后挂载。 */
    val sharedStorageVisible: Boolean
        get() = linuxBackend == LinuxExecutionBackend.CHROOT ||
            (publicStorageGranted ?: TerminalRuntime.publicStorageGranted)

    /** Linux `/workspace` 绑定的宿主物理目录：chroot 且已配置 rootfs 时是 Root 工作区，否则是 App 私有工作区。 */
    val linuxHostWorkspacePath: String
        get() = if (linuxBackend == LinuxExecutionBackend.CHROOT && !linuxRootfsPath.isNullOrBlank()) {
            TerminalRuntime.ROOT_WORKSPACE_PATH
        } else {
            userWorkspacePath
        }

    /**
     * Android Shell 的默认工作区。
     *
     * Root 身份与 Linux `/workspace`（chroot）共用同一物理目录，两个环境始终看到同一份文件；
     * App 身份无权访问 Root 工作区，只能使用私有工作区。PRoot 后端只能以 user 身份进入，
     * 其 `/workspace` 绑定的正是私有工作区，因此两侧结论一致。
     */
    fun androidWorkspaceFor(identity: String): String =
        if (identity == "root") TerminalRuntime.ROOT_WORKSPACE_PATH else userWorkspacePath

    val linuxReady: Boolean
        get() = LinuxEnvironmentPaths.rootfsReady(linuxRootfsPath)

    /** 常用工具（curl/git/jq/rg/fd/sqlite3/wget/ps 等）是否已安装，供提示词说明。 */
    val linuxCommonToolsReady: Boolean
        get() = AlpineEnvironmentPaths.commonToolsReady(linuxRootfsPath)

    /** 已安装的可选组件（python/node/ssh/kimi/apk_analysis 等）。 */
    val linuxInstalledProfiles: List<String>
        get() {
            if (!linuxReady || linuxRootfsPath.isNullOrBlank()) return emptyList()
            val rootfs = File(linuxRootfsPath)
            return buildList {
                LinuxPackageProfiles.ALL.forEach { profile ->
                    if (linuxPackageProfileReady(rootfs, profile)) add(profile.id)
                }
                if (linuxApkAnalysisReady(rootfs)) add(APK_ANALYSIS_PROFILE_ID)
            }
        }

    /**
     * 缺省身份：Linux 由后端决定，Android 一律 user（[rootAvailable] 保留入参
     * 兼容既有调用点，但不再决定缺省身份；显式 identity="root" 仍可用，
     * 且在 Agent 侧逐条审批）。
     */
    fun identityFor(environment: TerminalEnvironment, rootAvailable: Boolean): String =
        if (environment.isLinux) linuxIdentity else "user"

    fun description(rootAvailable: Boolean): String = buildString {
        val androidIdentity = identityFor(TerminalEnvironment.ANDROID, rootAvailable)
        val androidCwd = androidWorkspaceFor(androidIdentity)
        append("本次运行的命令和文件工具共用默认执行上下文。")
        append("environment=linux 使用已选择的 ")
        append(linuxEnvironment.wireName)
        append("，backend=")
        append(linuxBackend.wireName)
        append("，identity=")
        append(linuxIdentity)
        append("，ready=")
        append(linuxReady)
        append("，common_tools=")
        append(linuxCommonToolsReady)
        append("，profiles=")
        append(linuxInstalledProfiles.ifEmpty { listOf("none") }.joinToString("/"))
        append("，默认 cwd=")
        append(JSONObject.quote(linuxWorkspacePath))
        append("。environment=android（工具默认）identity=")
        append(androidIdentity)
        append("，默认 cwd=")
        append(JSONObject.quote(androidCwd))
        append("；Android 缺省为 App 身份（user），需要 Root 时显式 identity=root（逐条审批），不要缺省假定 root。\n")
        append("工作区：Linux ")
        append(JSONObject.quote(linuxWorkspacePath))
        append(" 与 Android ")
        append(JSONObject.quote(linuxHostWorkspacePath))
        append(" 是同一物理文件夹（bind mount，双向实时同步）")
        if (linuxHostWorkspacePath != userWorkspacePath) {
            append("，Android 侧需 Root 身份访问；identity=user 的默认目录是 App 私有工作区 ")
            append(JSONObject.quote(userWorkspacePath))
            append("，与工作区不互通")
        }
        append("。")
        if (sharedMounts.isEmpty()) {
            append("当前未配置共享文件夹（/workspace/mounts 仅在配置后出现）。")
        } else {
            append("共享文件夹（Linux 挂载点 <-> Android 源目录，同一物理文件夹，Android 侧请使用源目录）：")
            append(
                sharedMounts.joinToString("，") { mount ->
                    "${JSONObject.quote("${SharedFolderMounts.LINUX_MOUNTS_ROOT}/${mount.name}")} <-> ${JSONObject.quote(mount.sourcePath)}"
                },
            )
            append("。")
        }
        if (linuxBackend == LinuxExecutionBackend.CHROOT) {
            append("chroot 下宿主 \"/storage/emulated/0\"（及符号链接 \"/sdcard\"）与 \"/data/local/tmp\" 已挂载至 Linux 同路径。")
        } else {
            append("PRoot 下若已授予所有文件访问权限，宿主 \"/storage/emulated/0\" 也会挂载至 Linux 同路径。")
        }
        append("Linux 路径按 Linux 环境解释。")
    }

    private companion object {
        const val APK_ANALYSIS_PROFILE_ID = "apk_analysis"
    }
}
