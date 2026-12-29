package io.github.mangi.eta.ui.screens.mcp

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.LocalNetworkPermission
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.mcp.server.EtaMcpServerHost
import io.github.mangi.eta.agent.mcp.server.McpExposureTier
import io.github.mangi.eta.agent.mcp.server.McpServerConfirmation
import io.github.mangi.eta.agent.mcp.server.McpServerHostSettings
import io.github.mangi.eta.agent.mcp.server.McpServerHostSettingsRepository
import io.github.mangi.eta.agent.mcp.server.McpServerToolBridge
import io.github.mangi.eta.ui.app.rememberLocalNetworkPermissionRequest
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDefaults
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.MiuixDialogActions
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import top.yukonga.miuix.kmp.basic.BasicComponentColors
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** MCP 设置页显示期间，由 MainActivity 丢弃无障碍服务注入的触摸（数据敏感标记只隐藏节点，拦不住坐标手势）。 */
internal object McpHostTouchGuard {
    // MotionEvent.FLAG_IS_ACCESSIBILITY_EVENT（@hide）：InputDispatcher 给无障碍服务注入的事件打上此标记
    private const val FLAG_IS_ACCESSIBILITY_EVENT = 0x800

    /** 仅在主线程读写；用计数而非布尔，避免页面切换动画中新旧实例交替进出时误清除。 */
    var screens = 0

    fun blocks(event: MotionEvent): Boolean = screens > 0 && event.flags and FLAG_IS_ACCESSIBILITY_EVENT != 0
}

/** 让外部 AI Agent 通过 MCP 调用 Eta 能力的设置页。 */
@Composable
internal fun McpServerHostScreen(
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 本页能放大外部 Agent 的权限：对非辅助工具类无障碍服务（含 Eta 自己的 GUI 工具）隐藏节点，并丢弃无障碍注入的触摸；TalkBack 等辅助工具不受影响
    val view = LocalView.current
    DisposableEffect(view) {
        view.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        McpHostTouchGuard.screens++
        onDispose {
            if (--McpHostTouchGuard.screens == 0) view.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_AUTO)
        }
    }
    remember { McpServerHostSettingsRepository.init(context) }
    val settings by McpServerHostSettingsRepository.settings.collectAsStateWithLifecycle()
    val status by EtaMcpServerHost.status.collectAsStateWithLifecycle()
    val calls by EtaMcpServerHost.recentCalls.collectAsStateWithLifecycle()
    var token by remember { mutableStateOf<String?>(null) }
    var localNetworkGranted by remember { mutableStateOf(localNetworkReady(context)) }
    var notificationsEnabled by remember { mutableStateOf(notificationsReady(context)) }
    var resumeCount by remember { mutableIntStateOf(0) }
    // 用户可能从系统设置或工具列表返回，恢复时重新读取权限与工具可用状态
    LifecycleResumeEffect(Unit) {
        notificationsEnabled = notificationsReady(context)
        localNetworkGranted = localNetworkReady(context)
        RootAccess.refresh(context)
        resumeCount += 1
        onPauseOrDispose { }
    }
    val rootGranted = RootAccess.state.collectAsStateWithLifecycle().value.isGranted
    // null 表示尚未计算完成，期间按可用显示，避免开关闪烁成灰色
    var availableTiers by remember { mutableStateOf<Set<McpExposureTier>?>(null) }
    LaunchedEffect(resumeCount, rootGranted, settings.allowRoot) {
        availableTiers = withContext(Dispatchers.IO) {
            McpServerToolBridge.availableFunctions(context, settings.allowRoot).mapNotNullTo(mutableSetOf(), McpServerToolBridge::tierOf)
        }
    }
    var confirmTier by remember { mutableStateOf(false) }
    var retainedTier by remember { mutableStateOf(McpExposureTier.SCREEN) }
    var confirmRoot by remember { mutableStateOf(false) }
    var confirmRegenerate by remember { mutableStateOf(false) }
    var confirmDisableToken by remember { mutableStateOf(false) }
    var showTokenMenu by remember { mutableStateOf(false) }
    var editPort by remember { mutableStateOf(false) }
    var portError by remember { mutableStateOf(false) }
    var portText by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        token = withContext(Dispatchers.IO) { runCatching { McpServerHostSettingsRepository.token(context) }.getOrNull() }
    }
    val requestLocalNetwork = rememberLocalNetworkPermissionRequest { localNetworkGranted = localNetworkReady(context) }

    fun update(transform: (McpServerHostSettings) -> McpServerHostSettings) {
        scope.launch(Dispatchers.IO) {
            McpServerHostSettingsRepository.update(context, transform)
            EtaMcpServerHost.applySettings(context)
        }
    }

    val port = status.port ?: settings.port
    // 开启局域网时客户端多在另一台设备上，地址与复制的配置都优先使用局域网地址
    val urls = buildList {
        if (settings.lanEnabled) status.lanAddresses.forEach { add("http://$it:$port/mcp") }
        add("http://127.0.0.1:$port/mcp")
    }
    val primaryUrl = urls.first()
    val copied = stringResource(R.string.mcp_host_copied)
    fun copyToClipboard(text: String, sensitive: Boolean) {
        val clip = ClipData.newPlainText("Eta MCP", text)
        if (sensitive) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
    }

    MiuixScaffoldPage(
        title = stringResource(R.string.mcp_host_title),
        onBack = onBack,
    ) {
        item(key = "switch") {
            EtaPreferenceGroup {
                EtaSwitchPreference(
                    title = stringResource(R.string.mcp_host_enable),
                    summary = when {
                        status.running -> stringResource(R.string.mcp_host_status_running, port)
                        status.error == EtaMcpServerHost.StatusError.FOREGROUND_REJECTED ->
                            stringResource(R.string.mcp_host_status_foreground_rejected)
                        status.error == EtaMcpServerHost.StatusError.BIND_FAILED ->
                            stringResource(R.string.mcp_host_status_bind_failed)
                        else -> stringResource(R.string.mcp_host_entry_summary_stopped)
                    },
                    checked = settings.enabled,
                    onCheckedChange = { enabled -> update { it.copy(enabled = enabled) } },
                )
            }
        }
        // 关闭时服务完全不监听（包括本机地址），其余设置一并隐藏
        if (!settings.enabled) return@MiuixScaffoldPage
        if (!settings.requireToken) {
            item(key = "token_warning") {
                Text(
                    text = stringResource(R.string.mcp_host_token_off_warning),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = EtaPreferenceDefaults.SidePadding, vertical = 8.dp),
                )
            }
        }

        item(key = "connection") {
            EtaPreferenceGroupTitle(stringResource(R.string.mcp_host_group_connection))
            EtaPreferenceGroup {
                EtaArrowPreference(
                    title = stringResource(R.string.mcp_host_url),
                    summary = urls.joinToString("\n"),
                    onClick = { copyToClipboard(primaryUrl, sensitive = false) },
                )
                EtaPreferenceDivider(hasLeading = false)
                EtaSwitchPreference(
                    title = stringResource(R.string.mcp_host_require_token),
                    summary = stringResource(
                        if (settings.requireToken) R.string.mcp_host_require_token_summary_on
                        else R.string.mcp_host_require_token_summary_off,
                    ),
                    summaryColor = if (settings.requireToken) {
                        BasicComponentDefaults.summaryColor()
                    } else {
                        BasicComponentColors(color = MiuixTheme.colorScheme.error, disabledColor = MiuixTheme.colorScheme.disabledOnSurface)
                    },
                    checked = settings.requireToken,
                    onCheckedChange = { enabled ->
                        if (enabled) update { it.copy(requireToken = true) } else confirmDisableToken = true
                    },
                )
                EtaPreferenceDivider(hasLeading = false)
                EtaArrowPreference(
                    title = stringResource(R.string.mcp_host_token),
                    summary = stringResource(R.string.mcp_host_token_summary),
                    onClick = { showTokenMenu = true },
                )
                EtaPreferenceDivider(hasLeading = false)
                EtaSwitchPreference(
                    title = stringResource(R.string.mcp_host_lan),
                    summary = stringResource(
                        when {
                            !settings.requireToken -> R.string.mcp_host_lan_token_off_summary
                            settings.lanEnabled && !localNetworkGranted -> R.string.mcp_host_lan_permission_missing
                            else -> R.string.mcp_host_lan_summary
                        },
                    ),
                    checked = settings.lanEnabled && settings.requireToken,
                    enabled = settings.requireToken,
                    onCheckedChange = { enabled ->
                        update { it.copy(lanEnabled = enabled) }
                        if (enabled && !localNetworkGranted) requestLocalNetwork()
                    },
                )
                EtaPreferenceDivider(hasLeading = false)
                EtaArrowPreference(
                    title = stringResource(R.string.mcp_host_port),
                    summary = settings.port.toString(),
                    onClick = {
                        portText = settings.port.toString()
                        portError = false
                        editPort = true
                    },
                )
            }
        }

        item(key = "tiers") {
            EtaPreferenceGroupTitle(stringResource(R.string.mcp_host_group_tiers))
            EtaPreferenceGroup {
                McpExposureTier.entries.forEach { tier ->
                    // 该分级的工具在本机全部不可用（缺 Root/Xposed/权限，或已在工具列表关闭）时置灰并显示为关闭
                    val available = availableTiers?.contains(tier) ?: true
                    EtaSwitchPreference(
                        title = stringResource(McpServerConfirmation.tierTitle(tier)),
                        summary = stringResource(tierSummary(tier)),
                        checked = tier in settings.tiers && available,
                        enabled = available,
                        onCheckedChange = { enabled ->
                            when {
                                !enabled -> update { it.copy(tiers = it.tiers - tier) }
                                tier.defaultEnabled -> update { it.copy(tiers = it.tiers + tier) }
                                else -> {
                                    retainedTier = tier
                                    confirmTier = true
                                }
                            }
                        },
                    )
                }
                EtaPreferenceDivider(hasLeading = false)
                EtaSwitchPreference(
                    title = stringResource(R.string.mcp_host_allow_root),
                    checked = settings.allowRoot && rootGranted,
                    enabled = rootGranted,
                    onCheckedChange = { enabled ->
                        if (enabled) confirmRoot = true else update { it.copy(allowRoot = false) }
                    },
                )
                // 确认依赖通知：未授权时开关置灰显示为关闭，点按跳转系统通知设置
                Box {
                    EtaSwitchPreference(
                        title = stringResource(R.string.mcp_host_confirm_sensitive),
                        summary = stringResource(
                            if (notificationsEnabled) R.string.mcp_host_confirm_sensitive_summary else R.string.mcp_host_notification_missing,
                        ),
                        checked = settings.confirmSensitive && notificationsEnabled,
                        enabled = notificationsEnabled,
                        onCheckedChange = { enabled -> update { it.copy(confirmSensitive = enabled) } },
                    )
                    if (!notificationsEnabled) {
                        Box(
                            Modifier.matchParentSize().clickable {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }

        item(key = "calls") {
            val since = System.currentTimeMillis() - MCP_CALLS_WINDOW_MS
            EtaPreferenceGroup {
                EtaArrowPreference(
                    title = stringResource(R.string.mcp_host_calls),
                    summary = stringResource(R.string.mcp_host_calls_summary, calls.count { it.atEpochMs >= since }),
                    onClick = { onNavigate(AppRoute.McpServerCalls) },
                )
            }
        }
    }

    EtaWindowDialog(
        show = confirmTier,
        title = stringResource(R.string.mcp_host_tier_enable_title, stringResource(McpServerConfirmation.tierTitle(retainedTier))),
        summary = stringResource(R.string.mcp_host_tier_enable_message, stringResource(tierSummary(retainedTier))),
        onDismissRequest = { confirmTier = false },
    ) {
        MiuixDialogActions(
            confirmText = stringResource(R.string.mcp_host_enable_action),
            destructive = true,
            onCancel = { confirmTier = false },
            onConfirm = {
                val tier = retainedTier
                confirmTier = false
                update { it.copy(tiers = it.tiers + tier) }
            },
        )
    }
    EtaWindowDialog(
        show = confirmRoot,
        title = stringResource(R.string.mcp_host_allow_root),
        summary = stringResource(R.string.mcp_host_allow_root_message),
        onDismissRequest = { confirmRoot = false },
    ) {
        MiuixDialogActions(
            confirmText = stringResource(R.string.mcp_host_enable_action),
            destructive = true,
            onCancel = { confirmRoot = false },
            onConfirm = {
                confirmRoot = false
                update { it.copy(allowRoot = true) }
            },
        )
    }
    EtaWindowDialog(
        show = confirmDisableToken,
        title = stringResource(R.string.mcp_host_require_token_disable_title),
        summary = stringResource(R.string.mcp_host_require_token_disable_message),
        onDismissRequest = { confirmDisableToken = false },
    ) {
        MiuixDialogActions(
            confirmText = stringResource(R.string.mcp_host_require_token_disable_action),
            destructive = true,
            onCancel = { confirmDisableToken = false },
            onConfirm = {
                confirmDisableToken = false
                update { it.copy(requireToken = false) }
            },
        )
    }
    EtaWindowDialog(
        show = confirmRegenerate,
        title = stringResource(R.string.mcp_host_token_regenerate),
        summary = stringResource(R.string.mcp_host_token_regenerate_summary),
        onDismissRequest = { confirmRegenerate = false },
    ) {
        MiuixDialogActions(
            confirmText = stringResource(R.string.mcp_host_token_regenerate),
            destructive = true,
            onCancel = { confirmRegenerate = false },
            onConfirm = {
                confirmRegenerate = false
                scope.launch {
                    token = withContext(Dispatchers.IO) { EtaMcpServerHost.regenerateToken(context) }
                }
            },
        )
    }
    EtaWindowDialog(
        show = showTokenMenu,
        title = stringResource(R.string.mcp_host_token),
        onDismissRequest = { showTokenMenu = false },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            val current = token
            if (current != null) {
                // 关闭令牌校验时生成不含令牌的配置，避免把用不到的凭据散播出去
                val configToken = current.takeIf { settings.requireToken }
                EtaTextButton(
                    text = stringResource(R.string.mcp_host_copy_claude_code),
                    onClick = { showTokenMenu = false; copyToClipboard(claudeCodeCommand(primaryUrl, configToken), sensitive = configToken != null) },
                    modifier = Modifier.fillMaxWidth(),
                )
                EtaTextButton(
                    text = stringResource(R.string.mcp_host_copy_json),
                    onClick = { showTokenMenu = false; copyToClipboard(jsonConfig(primaryUrl, configToken), sensitive = configToken != null) },
                    modifier = Modifier.fillMaxWidth(),
                )
                EtaTextButton(
                    text = stringResource(R.string.mcp_host_copy_token),
                    onClick = { showTokenMenu = false; copyToClipboard(current, sensitive = true) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            EtaTextButton(
                text = stringResource(R.string.mcp_host_token_regenerate),
                onClick = { showTokenMenu = false; confirmRegenerate = true },
                modifier = Modifier.fillMaxWidth(),
            )
            MiuixDialogActions(
                modifier = Modifier.padding(top = 8.dp),
                confirmText = stringResource(android.R.string.ok),
                onCancel = { showTokenMenu = false },
                onConfirm = { showTokenMenu = false },
            )
        }
    }
    EtaWindowDialog(
        show = editPort,
        title = stringResource(R.string.mcp_host_port),
        onDismissRequest = { editPort = false },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            TextField(
                value = portText,
                onValueChange = { portText = it },
                label = stringResource(R.string.mcp_host_port),
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            if (portError) {
                Text(
                    text = stringResource(R.string.mcp_host_port_invalid),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            MiuixDialogActions(
                modifier = Modifier.padding(top = 16.dp),
                confirmText = stringResource(android.R.string.ok),
                onCancel = { editPort = false },
                onConfirm = {
                    val value = portText.trim().toIntOrNull()
                    if (value == null || value !in 1024..65535) {
                        portError = true
                    } else {
                        editPort = false
                        update { it.copy(port = value) }
                    }
                },
            )
        }
    }
}

private fun notificationsReady(context: Context): Boolean =
    context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

private fun localNetworkReady(context: Context): Boolean =
    LocalNetworkPermission.accessState(context) != LocalNetworkPermission.AccessState.DENIED

private fun claudeCodeCommand(url: String, token: String?): String =
    if (token == null) {
        "claude mcp add --transport http eta $url"
    } else {
        "claude mcp add --transport http eta $url --header \"Authorization: Bearer $token\""
    }

private fun jsonConfig(url: String, token: String?): String {
    val server = JSONObject()
        .put("type", "http")
        .put("url", url)
    if (token != null) server.put("headers", JSONObject().put("Authorization", "Bearer $token"))
    return JSONObject().put("mcpServers", JSONObject().put("eta", server)).toString(2)
}

internal fun tierSummary(tier: McpExposureTier): Int = when (tier) {
    McpExposureTier.BASIC -> R.string.mcp_tier_basic_summary
    McpExposureTier.DEVICE_CONTROL -> R.string.mcp_tier_device_control_summary
    McpExposureTier.SCREEN -> R.string.mcp_tier_screen_summary
    McpExposureTier.PERSONAL -> R.string.mcp_tier_personal_summary
    McpExposureTier.CREDENTIALS -> R.string.mcp_tier_credentials_summary
    McpExposureTier.SYSTEM_MODIFY -> R.string.mcp_tier_system_modify_summary
    McpExposureTier.TERMINAL -> R.string.mcp_tier_terminal_summary
    McpExposureTier.WEB -> R.string.mcp_tier_web_summary
}
