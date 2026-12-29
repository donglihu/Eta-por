package io.github.mangi.eta.config

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.service.XposedService
import io.github.mangi.eta.data.model.ReasoningEffort

/**
 * 模块配置中枢。
 *
 * - Hook 进程（system_server / SystemUI / Google / 系统助手等）在模块加载时调用
 *   [attachRemote]，缓存框架提供的只读 [SharedPreferences]；之后所有拦截回调用 [isEnabled]
 *   读取当前进程持有的 remote preferences。
 * - Eta Runtime 自己消费的开关保存在 App 私有配置中，不依赖 Xposed Service。
 * - Hook 消费的开关通过 [remotePreferencesForUi] 写入 RemotePreferences；
 *   XposedService 未就绪时不提供本地假 fallback。
 *
 * 基于 libxposed API 102 的 [io.github.libxposed.api.XposedInterface.getRemotePreferences]
 * 与 service 102 的 [XposedService.getRemotePreferences]，两端共用同一 group。
 */
internal object Prefs {

    /** 远程配置组名，UI 写入与 Hook 读取必须一致。 */
    const val GROUP = "eta_prefs"

    private const val LOCAL_AGENT_GROUP = "eta_agent_preferences"

    /** 所有功能开关 key。默认值按功能风险独立定义。 */
    object Keys {
        const val POWER_KEY_ASSISTANT_TARGET = "power_key_assistant_target"
        // 兼容旧版布尔协议；新 UI 不再写入，缺少三态配置时 true 仍表示 Gemini。
        const val POWER_KEY_TAKEOVER = "power_key_takeover"
        const val ASSISTANT_AUTO_CONFIG = "assistant_auto_config"
        const val HOTWORD_SELF_HEAL = "hotword_self_heal"
        const val GESTURE_BAR_CIRCLE_TO_SEARCH = "gesture_bar_circle_to_search"
        const val DOUBLE_FINGER_CIRCLE_TO_SEARCH = "double_finger_circle_to_search"
        const val LOCKSCREEN_VOICE_COMMAND = "lockscreen_voice_command"
        const val SCREEN_ON_VOICE_COMMAND = "screen_on_voice_command"
        /**
         * 「流体云通知降级」：打开后 Eta 各处通知不再申请 promoted ongoing，
         * Hook 侧（vivo Copilot 进程）也不再渲染 Eta 任务灵动岛。默认 false。
         */
        const val OVERLAY_FLUID_DOWNGRADE = "overlay_fluid_downgrade"
        const val AGENT_CUSTOM_MODEL = "agent_custom_model"
        const val AGENT_REQUIRE_PREFIX = "agent_require_prefix"
        /** 借用小布自身模型：只读旁路小布下行的 StreamTextCard，不改小布行为。 */
        const val AGENT_BORROW_BREENO = "agent_borrow_breeno"
        // 旧版小 V Hook 仍会读取这些 key；与厂商助手公共开关同步，不再单独展示。
        const val VIVO_CUSTOM_MODEL = "vivo_custom_model"
        const val VIVO_REQUIRE_PREFIX = "vivo_require_prefix"
        const val AGENT_TERMINAL_TOOLS = "agent_terminal_tools"
        const val AGENT_BROWSER_TOOLS = "agent_browser_tools"
        const val AGENT_DEVICE_DIRECT_TOOLS = "agent_device_direct_tools"
        const val AGENT_DEVICE_SENSITIVE_READ_TOOLS = "agent_device_sensitive_read_tools"
        const val AGENT_DEVICE_SENSITIVE_ACTION_TOOLS = "agent_device_sensitive_action_tools"
        /**
         * 工具能力页的逐工具禁用集合（StringSet）。
         *
         * 默认空集合 = 全开；集合内的工具名在模型目录与执行侧同时被拒绝。
         * 它不在 [BOOLEAN_DEFAULTS] 里：布尔默认值表只覆盖布尔键，混进来会在遍历时按
         * getBoolean 读同名字符串键直接抛 ClassCastException。
         */
        const val AGENT_DISABLED_TOOLS = "agent_disabled_tools"
        /**
         * 工具按需加载档位（`off` / `group`），默认 `group`。
         *
         * 与 [AGENT_DISABLED_TOOLS] 一样是字符串键，不放进 [BOOLEAN_DEFAULTS]。
         * 写 `off` 是全量声明的回滚开关：目录回到改动前的样子，字节级不变。
         */
        const val AGENT_TOOL_GROUP_LOADING = "agent_tool_group_loading"

        /** [AGENT_TOOL_GROUP_LOADING] 的取值：全量声明（回滚开关）。 */
        const val TOOL_GROUP_LOADING_OFF = "off"

        /** [AGENT_TOOL_GROUP_LOADING] 的取值：按组加载（默认）。 */
        const val TOOL_GROUP_LOADING_GROUP = "group"

        /**
         * [AGENT_TOOL_GROUP_LOADING] 的取值：按工具搜索加载。
         *
         * 与 `group` 档的差别只在 `tools_search` 命中后的放行粒度：默认仍整组解锁（对齐 expressive），
         * 开启 [TOOL_SEARCH_NARROW_TO_HITS] 后才只放行命中的工具名。
         */
        const val TOOL_GROUP_LOADING_SEARCH = "search"

        /**
         * 搜索命中后是否只放行命中的工具而非整组。
         *
         * 默认 false：expressive 的原子单位是「组」，把粒度降到工具是 por 原创，
         * 必须由用户显式开启；关掉即回到整组解锁，字节级与今天一致。
         * 与 [AGENT_DISABLED_TOOLS] 一样是布尔键但不在 [BOOLEAN_DEFAULTS] 里：
         * 它只在 Agent Runtime 内消费，登记进默认值表会连带改动设置页的默认值快照。
         */
        const val TOOL_SEARCH_NARROW_TO_HITS = "agent_tool_search_narrow_to_hits"

        /**
         * MCP 工具是否按需暴露（渐进暴露）。
         *
         * 三态：**未设置** = 跟随 [AgentToolGroupLoadingPolicy] 的档位裁决；
         * `true` / `false` = 显式覆盖。写 `false` 是回滚开关：MCP schema 每轮全量下发（改动前行为）。
         */
        const val AGENT_MCP_EXPOSURE_DEFERRED = "agent_mcp_exposure_deferred"

        /**
         * 跨 run 恢复开组状态：从压缩摘要的标记里恢复已打开的组与组内工具名。
         *
         * 默认 false。开启后 [io.github.mangi.eta.agent.model.AgentToolGroups.openedGroupsFromMarkers]
         * 才被读取，且**只从 assistant 的压缩摘要消息**取标记（见
         * [io.github.mangi.eta.agent.model.AgentToolGroups.trustedMarkerContents]）；
         * 关掉即完全不读标记，行为与改动前一致。
         */
        const val AGENT_TOOL_RESTORE_FROM_HISTORY = "agent_tool_restore_from_history"
        const val AGENT_THINKING_ENABLED = "agent_thinking_enabled"
        const val AGENT_DEFAULT_REASONING_EFFORT = "agent_default_reasoning_effort"
        const val AGENT_AUTO_COMPACTION_ENABLED = "agent_auto_compaction_enabled"
        const val AGENT_MIND_ENABLED = "agent_mind_enabled"
        const val AGENT_MIND_MULTI_SOURCE_ENABLED = "agent_mind_multi_source_enabled"
        const val AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED = "agent_mind_proactive_notifications_enabled"
        const val AGENT_MIND_EXCLUDED_PACKAGES_JSON = "agent_mind_excluded_packages_json"
        /**
         * 自动压缩上下文阈值：上下文窗口占用百分比，0 表示关闭。
         *
         * 取代原来的纯布尔开关：旧键仍保留作为迁移来源与旧 Hook 的兼容读点，
         * 但新 UI 只写这一项，读一律走 [Prefs.autoCompactionTriggerPercent]。
         */
        const val AGENT_AUTO_COMPACTION_TRIGGER_PERCENT = "agent_auto_compaction_trigger_percent"
        /** 阈值可选档位；0 = 关闭（只能手动压缩）。 */
        val AUTO_COMPACTION_TRIGGER_PERCENT_CHOICES: List<Int> = listOf(0, 20, 30, 40, 50, 80, 90)
        /** 默认阈值：模型窗口用掉 80% 时触发自动压缩。 */
        const val AUTO_COMPACTION_TRIGGER_PERCENT_DEFAULT = 80
        /** 上限：留 10% 给摘要请求本身与下一轮回复，避免刚压缩完又立刻超限。 */
        const val AUTO_COMPACTION_TRIGGER_PERCENT_MAX = 90
        const val AGENT_SUBAGENT_ENABLED = "agent_subagent_enabled"
        /**
         * 资源域闸门（AgentResourceGate）总开关。
         *
         * 默认 `true`（走按域排队）；写成 `false` 退回旧的全局锁 AgentToolGate，作为线上回滚手段——
         * 不需要重出包。读取点只有 [io.github.mangi.eta.agent.model.AgentResourceGate.refreshEnabledFromPrefs]，
         * 读失败一律按 `true`。本轮不提供设置页开关，手动切法见该类的 KDoc。
         */
        const val AGENT_RESOURCE_GATE_ENABLED = "agent_resource_gate_enabled"
        /**
         * Runtime 配置的非敏感投影（provider/model/baseUrl 等，不含 apiKey 与
         * customHeaders）：供 Hook 进程组装触发请求，凭据由 App 进程按 id 回填。
         */
        const val AGENT_RUNTIME_CONFIG_JSON = "agent_runtime_config_json"
        const val AGENT_VIRTUAL_DISPLAY_ENABLED = "agent_virtual_display_enabled"
        /**
         * 应用运行时透视：需 Root，经内置 artseek 零注入只读目标应用 ART 堆与原生 View 树。
         * 默认关闭；关闭时工具目录不暴露 runtime_inspect，执行侧也拒绝。
         */
        const val AGENT_RUNTIME_INSPECTOR_ENABLED = "agent_runtime_inspector_enabled"

        /**
         * 计划模式「批准后执行」：交清单后暂停发确认卡，用户确认才执行副作用动作。
         * 默认关＝交清单即执行的历史行为；现有用户已习惯该节奏，默认开启会让每轮
         * 多一次打断（含连贯执行），所以由用户在设置里显式开启。
         */
        const val AGENT_PLAN_APPROVAL_REQUIRED = "agent_plan_approval_required"

        /**
         * Magpie 本机网关「随 Eta 启动」：打开后 Eta 主进程启动时若 Magpie 已安装，
         * 自动启动网关。默认 `false`，只在 Magpie 设置页由用户显式开启。
         *
         * 与 [TOOL_SEARCH_NARROW_TO_HITS] 同口径：布尔键但不在 [BOOLEAN_DEFAULTS] /
         * [LOCAL_AGENT_KEYS] 里——它只在 App 主进程消费，Hook 进程不读、无需同步到
         * RemotePreferences，登记进默认值表还会连带改动设置页的默认值快照。
         * 因此**不要**用 [isEnabled] 读它（未登记键回退 `true`），一律走
         * [Prefs.magpieAutoStartWithEta]。
         */
        const val MAGPIE_AUTO_START_WITH_ETA = "magpie_auto_start_with_eta"

        /**
         * 悬浮胶囊的窗口坐标（像素）；-1 表示还没拖动过，用默认的「状态栏下方居中」。
         *
         * 拖动只在收起态生效，位置跨进程重启保留：下次建窗直接落在用户放手的地方，
         * 不会每次都跳回顶部（上游 21922a96 同一语义）。
         */
        const val AGENT_CAPSULE_X = "agent_capsule_x"
        const val AGENT_CAPSULE_Y = "agent_capsule_y"

        /** 胶囊是否被用户拖到屏幕边缘收成了小窗（贴边态）；跨重建保留。 */
        const val AGENT_CAPSULE_EDGE = "agent_capsule_edge"

        /** 全部布尔开关及其默认值。 */
        val BOOLEAN_DEFAULTS: Map<String, Boolean> = mapOf(
            POWER_KEY_TAKEOVER to false,
            ASSISTANT_AUTO_CONFIG to false,
            HOTWORD_SELF_HEAL to false,
            GESTURE_BAR_CIRCLE_TO_SEARCH to true,
            DOUBLE_FINGER_CIRCLE_TO_SEARCH to false,
            LOCKSCREEN_VOICE_COMMAND to false,
            SCREEN_ON_VOICE_COMMAND to false,
            AGENT_CUSTOM_MODEL to true,
            AGENT_REQUIRE_PREFIX to false,
            AGENT_BORROW_BREENO to false,
            VIVO_CUSTOM_MODEL to true,
            VIVO_REQUIRE_PREFIX to true,
            AGENT_TERMINAL_TOOLS to true,
            AGENT_BROWSER_TOOLS to true,
            AGENT_DEVICE_DIRECT_TOOLS to true,
            AGENT_DEVICE_SENSITIVE_READ_TOOLS to true,
            AGENT_DEVICE_SENSITIVE_ACTION_TOOLS to true,
            AGENT_THINKING_ENABLED to true,
            AGENT_AUTO_COMPACTION_ENABLED to true,
            AGENT_SUBAGENT_ENABLED to true,
            AGENT_MIND_ENABLED to true,
            AGENT_MIND_MULTI_SOURCE_ENABLED to true,
            AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED to true,
            // 默认关：后台虚拟屏会把常规 launch_app 的画面搬到独立 display，属于改变用户所见的行为，
            // 必须由用户在设置页显式开启。坐标工具已按 activeDisplayId 跟随该屏，开启后 AI 可正常操作。
            AGENT_VIRTUAL_DISPLAY_ENABLED to false,
            // 默认关：读取其他应用进程内存属于高权限能力，需用户在设置页显式开启并已授权 Root。
            AGENT_RUNTIME_INSPECTOR_ENABLED to false,
            // 计划批准默认关：保持交清单即执行，开启后每轮清单需用户确认（见键注释）。
            AGENT_PLAN_APPROVAL_REQUIRED to false,
            // 必须显式登记默认值：isEnabled 对未登记键回退 true，漏登记会让「降级」默认全开。
            OVERLAY_FLUID_DOWNGRADE to false,
        )

        /** 由 Eta Runtime 最终裁决、不要求 Xposed 框架在线的开关。 */
        val LOCAL_AGENT_KEYS: Set<String> = setOf(
            AGENT_TERMINAL_TOOLS,
            AGENT_BROWSER_TOOLS,
            AGENT_DEVICE_DIRECT_TOOLS,
            AGENT_DEVICE_SENSITIVE_READ_TOOLS,
            AGENT_DEVICE_SENSITIVE_ACTION_TOOLS,
            AGENT_THINKING_ENABLED,
            AGENT_AUTO_COMPACTION_ENABLED,
            AGENT_SUBAGENT_ENABLED,
            AGENT_MIND_ENABLED,
            AGENT_MIND_MULTI_SOURCE_ENABLED,
            AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED,
            AGENT_VIRTUAL_DISPLAY_ENABLED,
            AGENT_RUNTIME_INSPECTOR_ENABLED,
            AGENT_PLAN_APPROVAL_REQUIRED,
            // 「流体云通知降级」同口径：设置页写本地、reconcile 推送到 RemotePreferences，
            // hook 侧（vivo Copilot 进程）Prefs.fluidDowngradeEnabled 才读得到。
            OVERLAY_FLUID_DOWNGRADE,
        )
    }

    /** Hook 进程缓存的只读 remote preferences，由 ModuleMain 在 onModuleLoaded 注入。 */
    @Volatile
    private var remote: SharedPreferences? = null

    @Volatile
    private var localAgent: SharedPreferences? = null

    /** App 进程调用：初始化不依赖 Xposed Service 的 Agent 配置。 */
    fun initLocal(context: Context) {
        if (localAgent == null) {
            synchronized(this) {
                if (localAgent == null) {
                    localAgent = context.applicationContext.getSharedPreferences(
                        LOCAL_AGENT_GROUP,
                        Context.MODE_PRIVATE,
                    )
                }
            }
        }
    }

    /** Hook 进程调用：缓存框架提供的只读 SharedPreferences。 */
    fun attachRemote(prefs: SharedPreferences?) {
        remote = prefs
    }

    /** Hook 进程监听框架下发的配置变化；listener 必须由调用方在进程生命周期内强引用。 */
    fun registerRemoteListener(listener: SharedPreferences.OnSharedPreferenceChangeListener): Boolean {
        val preferences = remote ?: return false
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return true
    }

    /**
     * 读取布尔开关。remote 不可用（框架未注入或调用失败）时回退各功能自己的默认值；
     * 默认值与设置页展示保持一致。
     */
    fun isEnabled(key: String): Boolean {
        val default = Keys.BOOLEAN_DEFAULTS[key] ?: true
        val preferences = if (key in Keys.LOCAL_AGENT_KEYS) localAgent ?: remote else remote
        return preferences?.getBoolean(key, default) ?: default
    }

    /** 「流体云通知降级」是否开启（Hook 进程据此停止渲染 Eta 任务灵动岛）。 */
    fun fluidDowngradeEnabled(): Boolean = isEnabled(Keys.OVERLAY_FLUID_DOWNGRADE)

    fun getString(key: String): String {
        return remote?.getString(key, "") ?: ""
    }

    /**
     * 工具按需加载档位：`off`、`group`，或空串表示「未设置」。
     *
     * 未设置**不等于** `group`：档位裁决交给
     * [io.github.mangi.eta.agent.model.AgentToolGroupLoadingPolicy]，由它按 `providerType`
     * 灰度（`custom` 这类自建中转先不放开）。若这里把未设置归一成 `group`，
     * 灰度白名单就永远走不到，等于对所有 provider 一起改行为。
     *
     * 读本地 Agent 配置（不依赖 Xposed 远程配置），因为这是 Runtime 侧的行为开关；
     * 读失败按「未设置」处理，不让一次读盘失败改变裁决结果。
     */
    fun toolGroupLoadingMode(preferences: SharedPreferences? = localAgent ?: remote): String =
        runCatching {
            preferences?.getString(Keys.AGENT_TOOL_GROUP_LOADING, null)
        }.getOrNull()?.trim()?.lowercase().orEmpty()

    /**
     * 搜索命中后是否只放行命中的工具而非整组。
     *
     * 读本地 Agent 配置（Runtime 侧行为开关）；读失败按 `false`，即退回「整组解锁」这个
     * expressive 语义，不会因为一次读盘失败把放行粒度意外降到工具级。
     */
    fun toolSearchNarrowToHits(preferences: SharedPreferences? = localAgent ?: remote): Boolean =
        runCatching {
            preferences?.getBoolean(Keys.TOOL_SEARCH_NARROW_TO_HITS, false) ?: false
        }.getOrDefault(false)

    /**
     * Magpie 网关是否「随 Eta 启动」。默认 `false`；读本地 Agent 配置，
     * 读失败按 `false`，不让一次读盘失败在进程启动时擅自拉起网关。
     */
    fun magpieAutoStartWithEta(preferences: SharedPreferences? = localAgent ?: remote): Boolean =
        runCatching {
            preferences?.getBoolean(Keys.MAGPIE_AUTO_START_WITH_ETA, false) ?: false
        }.getOrDefault(false)

    /** 写入「随 Eta 启动」开关；返回是否真的提交成功，写失败时 UI 不能假装已生效。 */
    fun putMagpieAutoStartWithEta(preferences: SharedPreferences, enabled: Boolean): Boolean =
        runCatching {
            preferences.edit().putBoolean(Keys.MAGPIE_AUTO_START_WITH_ETA, enabled).commit()
        }.getOrDefault(false)

    /**
     * MCP 工具是否按需暴露：`null` = 跟随档位裁决，`true` / `false` = 显式覆盖。
     *
     * 键不存在时返回 null 而不是 false：由调用方按 [io.github.mangi.eta.agent.model.AgentToolGroupLoadingPolicy]
     * 的档位结果兜底，避免把「用户没表态」误读成「用户要求全量下发」。
     */
    fun mcpToolExposureDeferred(preferences: SharedPreferences? = localAgent ?: remote): Boolean? =
        runCatching {
            val prefs = preferences ?: return@runCatching null
            if (!prefs.contains(Keys.AGENT_MCP_EXPOSURE_DEFERRED)) null
            else prefs.getBoolean(Keys.AGENT_MCP_EXPOSURE_DEFERRED, true)
        }.getOrNull()

    /** 跨 run 恢复开组状态是否开启；读失败按 `false`（不读标记）。 */
    fun toolGroupRestoreFromHistory(preferences: SharedPreferences? = localAgent ?: remote): Boolean =
        runCatching {
            preferences?.getBoolean(Keys.AGENT_TOOL_RESTORE_FROM_HISTORY, false) ?: false
        }.getOrDefault(false)

    /**
     * 自动压缩阈值（上下文窗口占用百分比，0 = 关闭）。
     *
     * 迁移规则：新键存在就直接用，并把任意历史值吸附到当前合法档位
     * （旧档位 60/70/85/95 收敛到 20/30/40/50/80/90，不会因为档位改版就静默关闭压缩）；
     * 只有旧布尔开关的存量用户按 true → 80%、false → 0 折算。结果夹到 0..[Keys.AUTO_COMPACTION_TRIGGER_PERCENT_MAX]。
     */
    fun autoCompactionTriggerPercent(
        preferences: SharedPreferences? = localAgent ?: remote,
    ): Int {
        val stored = runCatching {
            preferences?.getInt(Keys.AGENT_AUTO_COMPACTION_TRIGGER_PERCENT, -1)
        }.getOrNull()
        if (stored != null && stored >= 0) {
            return normalizeAutoCompactionPercent(stored)
        }
        val legacyDefault = Keys.BOOLEAN_DEFAULTS.getValue(Keys.AGENT_AUTO_COMPACTION_ENABLED)
        val legacyEnabled = runCatching {
            preferences?.getBoolean(Keys.AGENT_AUTO_COMPACTION_ENABLED, legacyDefault)
        }.getOrNull() ?: legacyDefault
        return if (legacyEnabled) Keys.AUTO_COMPACTION_TRIGGER_PERCENT_DEFAULT else 0
    }

    /**
     * 把任意百分比吸附到最近的合法档位。
     *
     * 档位只允许 [Keys.AUTO_COMPACTION_TRIGGER_PERCENT_CHOICES] 里的值，0 永远表示关闭；
     * 旧版本写过的 60/70/85/95 与手改值都按最近档位收敛，UI 下拉因此永远能命中一项。
     */
    fun normalizeAutoCompactionPercent(percent: Int): Int {
        if (percent <= 0) return 0
        return Keys.AUTO_COMPACTION_TRIGGER_PERCENT_CHOICES
            .filter { it > 0 }
            .minByOrNull { kotlin.math.abs(it - percent) }
            ?: Keys.AUTO_COMPACTION_TRIGGER_PERCENT_DEFAULT
    }

    /**
     * 写入自动压缩阈值，并同步旧布尔键（0 = 关闭）。
     *
     * 同步旧键的原因：仍在运行的旧 Hook 进程与旧版入口只认布尔键，不回写会让两边口径打架。
     */
    fun putAutoCompactionTriggerPercent(preferences: SharedPreferences, percent: Int): Boolean =
        runCatching {
            val clamped = normalizeAutoCompactionPercent(percent)
            preferences.edit()
                .putInt(Keys.AGENT_AUTO_COMPACTION_TRIGGER_PERCENT, clamped)
                .putBoolean(Keys.AGENT_AUTO_COMPACTION_ENABLED, clamped > 0)
                .commit()
        }.getOrDefault(false)

    fun defaultReasoningEffort(
        preferences: SharedPreferences? = localAgent ?: remote,
    ): ReasoningEffort {
        val raw = runCatching {
            preferences?.getString(Keys.AGENT_DEFAULT_REASONING_EFFORT, null)
        }.getOrNull()
        val parsed = ReasoningEffort.fromWireValue(raw)
        return if (parsed != null && parsed != ReasoningEffort.OFF) parsed else ReasoningEffort.DEFAULT
    }

    fun powerAssistantTarget(): PowerAssistantTarget = powerAssistantTarget(remote)

    fun powerAssistantTarget(preferences: SharedPreferences?): PowerAssistantTarget {
        val persistedValue = runCatching {
            preferences?.getString(Keys.POWER_KEY_ASSISTANT_TARGET, null)
        }.getOrNull()
        val legacyDefault = Keys.BOOLEAN_DEFAULTS.getValue(Keys.POWER_KEY_TAKEOVER)
        val legacyTakeover = runCatching {
            preferences?.getBoolean(Keys.POWER_KEY_TAKEOVER, legacyDefault)
        }.getOrNull() ?: legacyDefault
        return PowerAssistantTarget.resolve(persistedValue, legacyTakeover)
    }

    /**
     * UI 进程获取可写的 RemotePreferences。
     *
     * [XposedService.getRemotePreferences] 的 commit 会同步等待 binder 提交到 LSPosed
     * 数据库，失败返回 false；service 未就绪时返回 null，让 UI 保持不可写。
     */
    fun remotePreferencesForUi(service: XposedService?): SharedPreferences? =
        runCatching { service?.getRemotePreferences(GROUP) }.getOrNull()

    /** 合并旧版小 V 设置，并让仍在运行的旧 Hook 同步读取公共开关。 */
    fun reconcileVendorAssistantPreferences(service: XposedService?) {
        val preferences = remotePreferencesForUi(service) ?: return
        runCatching {
            val editor = preferences.edit()
            var changed = false
            vendorAssistantAliases.forEach { (key, legacyKey) ->
                val default = Keys.BOOLEAN_DEFAULTS.getValue(key)
                val value = if (!preferences.contains(key) && preferences.contains(legacyKey)) {
                    preferences.getBoolean(legacyKey, default)
                } else {
                    preferences.getBoolean(key, default)
                }
                listOf(key, legacyKey).forEach { target ->
                    if (!preferences.contains(target) || preferences.getBoolean(target, default) != value) {
                        editor.putBoolean(target, value)
                        changed = true
                    }
                }
            }
            if (changed) editor.commit()
        }
    }

    /**
     * 读取逐工具禁用集合。local 配置未初始化或读失败时按「全开」处理，不让一次读盘失败
     * 把所有工具一起关掉。
     */
    fun disabledTools(preferences: SharedPreferences? = localAgent ?: remote): Set<String> =
        runCatching {
            preferences?.getStringSet(Keys.AGENT_DISABLED_TOOLS, emptySet())?.toSet() ?: emptySet()
        }.getOrDefault(emptySet())

    /**
     * 批量写入逐工具开关：enabled = true 移出禁用集合，false 加入。
     *
     * 返回是否真的提交成功——写失败时 UI 不能假装开关已生效（下一轮仍按旧集合声明工具）。
     */
    fun putDisabledTools(preferences: SharedPreferences, toolNames: Collection<String>, enabled: Boolean): Boolean {
        val targets = toolNames.filter { it.isNotBlank() }.toSet()
        if (targets.isEmpty()) return true
        return runCatching {
            // getStringSet 返回的是共享实例，直接改会污染内存里的那份，先复制。
            val current = preferences.getStringSet(Keys.AGENT_DISABLED_TOOLS, emptySet()).orEmpty().toMutableSet()
            val changed = if (enabled) current.removeAll(targets) else current.addAll(targets)
            if (!changed) return@runCatching true
            preferences.edit().putStringSet(Keys.AGENT_DISABLED_TOOLS, current).commit()
        }.getOrDefault(false)
    }

    /** 公共开关与旧版小 V 别名一次提交，兼容尚未重启的助手进程。 */
    fun putBooleanForUi(preferences: SharedPreferences, key: String, value: Boolean): Boolean =
        runCatching {
            val editor = preferences.edit().putBoolean(key, value)
            vendorAssistantAliases[key]?.let { editor.putBoolean(it, value) }
            editor.commit()
        }.getOrDefault(false)

    private val vendorAssistantAliases = mapOf(
        Keys.AGENT_CUSTOM_MODEL to Keys.VIVO_CUSTOM_MODEL,
        Keys.AGENT_REQUIRE_PREFIX to Keys.VIVO_REQUIRE_PREFIX,
    )

    /** Eta 设置页与 Runtime 使用的本地 Agent 配置，不依赖 LSPosed。 */
    fun localAgentPreferences(): SharedPreferences? = localAgent

    /**
     * 首次升级优先把已有 RemotePreferences 值迁入本地；之后本地值是事实源，并在框架
     * 可用时回写远端，让仍在目标进程中组装请求的 Hook 入口拿到一致的初始配置。
     */
    fun reconcileAgentPreferences(service: XposedService?) {
        val remotePreferences = remotePreferencesForUi(service) ?: return
        // 旧版本曾把含明文 apiKey/customHeaders 的完整配置写进 RemotePreferences；
        // service 一连接就主动 scrub，不等下一次配置同步才覆盖。
        scrubRemoteRuntimeSecrets(remotePreferences)
        val local = localAgent ?: return
        val localEditor = local.edit()
        val remoteEditor = remotePreferences.edit()
        var updateLocal = false
        var updateRemote = false

        Keys.LOCAL_AGENT_KEYS.forEach { key ->
            val default = Keys.BOOLEAN_DEFAULTS.getValue(key)
            when {
                local.contains(key) -> {
                    remoteEditor.putBoolean(key, local.getBoolean(key, default))
                    updateRemote = true
                }
                remotePreferences.contains(key) -> {
                    localEditor.putBoolean(key, remotePreferences.getBoolean(key, default))
                    updateLocal = true
                }
            }
        }
        when {
            local.contains(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON) -> {
                remoteEditor.putString(
                    Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON,
                    local.getString(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON, "[]"),
                )
                updateRemote = true
            }
            remotePreferences.contains(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON) -> {
                localEditor.putString(
                    Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON,
                    remotePreferences.getString(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON, "[]"),
                )
                updateLocal = true
            }
        }
        if (updateLocal) localEditor.commit()
        if (updateRemote) runCatching { remoteEditor.commit() }
    }

    /**
     * 清除 RemotePreferences 里旧版 runtime 配置 JSON 中的明文凭据字段。
     *
     * 只改 apiKey/customHeaders 两项，其余非敏感字段原样保留，Hook 进程
     * 在下一次同步前仍能读到 provider/model。解析失败时整键删除：
     * 读不懂的旧值既不能用、又可能含明文，留着没有收益。
     */
    internal fun scrubRemoteRuntimeSecrets(preferences: SharedPreferences): Boolean =
        runCatching {
            val raw = preferences.getString(Keys.AGENT_RUNTIME_CONFIG_JSON, null)
                ?: return@runCatching false
            val json = runCatching { org.json.JSONObject(raw) }.getOrNull()
            if (json == null) {
                return@runCatching preferences.edit()
                    .remove(Keys.AGENT_RUNTIME_CONFIG_JSON)
                    .commit()
            }
            val hasApiKey = json.optString("apiKey").isNotEmpty()
            val headers = json.optJSONArray("customHeaders")
            val hasHeaders = headers != null && headers.length() > 0
            if (!hasApiKey && !hasHeaders) return@runCatching false
            json.put("apiKey", "")
            json.put("customHeaders", org.json.JSONArray())
            preferences.edit()
                .putString(Keys.AGENT_RUNTIME_CONFIG_JSON, json.toString())
                .commit()
        }.getOrDefault(false)

    fun isMindEnabled(): Boolean = isEnabled(Keys.AGENT_MIND_ENABLED)

    fun isMindMultiSourceEnabled(): Boolean = isEnabled(Keys.AGENT_MIND_MULTI_SOURCE_ENABLED)

    fun isMindProactiveNotificationsEnabled(): Boolean =
        isEnabled(Keys.AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED)

    fun mindExcludedPackages(
        preferences: SharedPreferences? = localAgent ?: remote,
    ): Set<String> {
        val prefs = preferences ?: return DEFAULT_MIND_EXCLUDED_PACKAGES
        if (!prefs.contains(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON)) {
            return DEFAULT_MIND_EXCLUDED_PACKAGES
        }
        val raw = runCatching {
            prefs.getString(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON, null)
        }.getOrNull() ?: return DEFAULT_MIND_EXCLUDED_PACKAGES
        return runCatching {
            val array = org.json.JSONArray(raw)
            buildSet(array.length()) {
                for (index in 0 until array.length()) {
                    val pkg = array.optString(index).trim()
                    if (pkg.isNotEmpty()) add(pkg)
                }
            }
        }.getOrDefault(DEFAULT_MIND_EXCLUDED_PACKAGES)
    }

    fun syncMindPreferences(
        enabled: Boolean,
        multiSourceEnabled: Boolean,
        proactiveNotificationsEnabled: Boolean,
        excludedPackages: Set<String>,
    ) {
        val local = localAgent ?: return
        local.edit()
            .putBoolean(Keys.AGENT_MIND_ENABLED, enabled)
            .putBoolean(Keys.AGENT_MIND_MULTI_SOURCE_ENABLED, multiSourceEnabled)
            .putBoolean(Keys.AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED, proactiveNotificationsEnabled)
            .putString(
                Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON,
                org.json.JSONArray(excludedPackages.sorted()).toString(),
            )
            .apply()
    }

    val DEFAULT_MIND_EXCLUDED_PACKAGES: Set<String> =
        io.github.mangi.eta.data.mind.MindSettings.DEFAULT_EXCLUDED_PACKAGES
}
