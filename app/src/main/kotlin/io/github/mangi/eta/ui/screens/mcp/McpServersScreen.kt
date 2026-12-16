package io.github.mangi.eta.ui.screens.mcp

import io.github.mangi.eta.data.model.McpOAuthCredential
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.mcp.McpOAuthManager
import io.github.mangi.eta.agent.mcp.McpOAuthClientOverrides
import androidx.compose.runtime.produceState
import android.net.Uri
import android.content.Intent
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.mcp.McpServerConfigEntry
import io.github.mangi.eta.agent.mcp.McpServerConfigJson
import io.github.mangi.eta.agent.mcp.McpServerConfigParseResult
import io.github.mangi.eta.agent.mcp.McpServerManager
import io.github.mangi.eta.agent.mcp.server.EtaMcpServerHost
import io.github.mangi.eta.agent.mcp.validateMcpEndpoint
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpDiscoveryTruncation
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaCard
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDefaults
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.MiuixDialogActions
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponentColors
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun McpServersScreen(
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val servers by McpServerRepository.serversFlow().collectAsState(initial = emptyList())
    // 目录模式提示：已启用工具总数超过直出上限时，对话会自动切「按需检索」。
    val activeRunTools = servers.filter { it.enabled }.sumOf { it.activeTools.size }
    var showAdd by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showImport by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf<String?>(null) }

    MiuixScaffoldPage(
        title = stringResource(R.string.route_mcp_servers),
        onBack = onBack,
        actions = {
            IconButton(onClick = { showImport = true }) {
                Icon(
                    imageVector = Icons.Rounded.ContentPaste,
                    contentDescription = stringResource(R.string.mcp_import_json),
                )
            }
            IconButton(onClick = { showAdd = true }) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = stringResource(R.string.mcp_add_server),
                )
            }
        },
    ) {
        item(key = "host") {
            // Eta 自己作为 MCP 服务端对外开放手机能力；与「连到外部 MCP 服务」是两件事，放在最前面入口
            EtaPreferenceGroup {
                val hostStatus by EtaMcpServerHost.status.collectAsStateWithLifecycle()
                EtaArrowPreference(
                    title = stringResource(R.string.mcp_host_title),
                    summary = if (hostStatus.running) {
                        stringResource(R.string.mcp_host_status_on)
                    } else {
                        stringResource(R.string.mcp_host_entry_summary_stopped)
                    },
                    onClick = { onNavigate(AppRoute.McpServerHost) },
                )
            }
        }
        item(key = "servers") {
            EtaPreferenceGroupTitle(stringResource(R.string.mcp_configured_servers, servers.size))
            EtaPreferenceGroup {
                if (servers.isEmpty()) {
                    ListEmptyState(
                        title = stringResource(R.string.mcp_empty_title),
                        summary = stringResource(R.string.mcp_empty_summary),
                        icon = Icons.Rounded.Hub,
                        action = {
                            EtaTextButton(
                                text = stringResource(R.string.mcp_add_server),
                                onClick = { showAdd = true },
                            )
                        },
                    )
                } else {
                    servers.forEachIndexed { index, server ->
                        if (index > 0) EtaPreferenceDivider(hasLeading = false)
                        val summaryRes = if (server.toolsTruncationReason != null) {
                            R.string.mcp_server_row_summary_truncated
                        } else {
                            R.string.mcp_server_row_summary
                        }
                        EtaArrowPreference(
                            title = server.name,
                            summary = stringResource(
                                summaryRes,
                                server.activeTools.size,
                                server.tools.size,
                            ),
                            onClick = { onNavigate(AppRoute.McpServerDetail(server.id)) },
                        )
                    }
                }
            }
            if (activeRunTools > io.github.mangi.eta.agent.mcp.McpRunSnapshot.DIRECT_TOOL_LIMIT) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(
                        R.string.mcp_catalog_mode_hint,
                        activeRunTools,
                        io.github.mangi.eta.agent.mcp.McpRunSnapshot.DIRECT_TOOL_LIMIT,
                    ),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }
    }

    EtaWindowDialog(
        show = showAdd,
        title = stringResource(R.string.mcp_add_server),
        onDismissRequest = { if (!working) showAdd = false },
    ) {
        // 只有表单滚动，按钮固定在底部：输入法弹出或错误较长时确认操作仍然可达。
        Column(modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
                TextField(
                    value = name,
                    onValueChange = { name = it },
                    label = stringResource(R.string.mcp_server_name),
                    singleLine = true,
                    enabled = !working,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextField(
                    value = url,
                    onValueChange = { url = it },
                    label = stringResource(R.string.mcp_server_url),
                    singleLine = true,
                    enabled = !working,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                TextField(
                    value = token,
                    onValueChange = { token = it },
                    label = stringResource(R.string.mcp_bearer_optional),
                    singleLine = true,
                    enabled = !working,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Text(
                        text = it,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.error,
                    )
                }
            }
            MiuixDialogActions(
                modifier = Modifier.padding(top = 16.dp),
                confirmText = if (working) {
                    stringResource(R.string.mcp_connecting)
                } else {
                    stringResource(R.string.mcp_add_server)
                },
                confirmEnabled = !working,
                onCancel = { showAdd = false },
                onConfirm = {
                    val normalizedName = name.trim()
                    val normalizedUrl = url.trim()
                    error = when {
                        normalizedName.isBlank() -> resources.getString(R.string.mcp_name_required)
                        else -> runCatching { validateMcpEndpoint(normalizedUrl) }
                            .exceptionOrNull()?.message
                    }
                    if (error == null) scope.launch {
                        working = true
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                val draft = McpServerSetting(
                                    id = "",
                                    name = normalizedName,
                                    url = normalizedUrl,
                                    protocolMode = McpProtocolMode.AUTO,
                                    authorizationType = if (token.isBlank()) {
                                        McpAuthorizationType.NONE
                                    } else {
                                        McpAuthorizationType.BEARER
                                    },
                                )
                                val discovered = McpServerManager.discover(draft, token)
                                McpServerRepository.add(discovered, token)
                            }
                        }
                        working = false
                        result.onSuccess {
                            showAdd = false
                            name = ""
                            url = ""
                            token = ""
                            error = null
                            val messageRes = if (it.toolsTruncationReason != null) {
                                R.string.mcp_server_added_truncated
                            } else {
                                R.string.mcp_server_added
                            }
                            Toast.makeText(
                                context,
                                resources.getString(messageRes, it.tools.size),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }.onFailure {
                            error = it.message ?: resources.getString(R.string.mcp_connection_failed)
                        }
                    }
                },
            )
        }
    }
    EtaWindowDialog(
        show = showImport,
        title = stringResource(R.string.mcp_import_json),
        summary = stringResource(R.string.mcp_import_json_summary),
        onDismissRequest = { if (!working) showImport = false },
    ) {
        Column(modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp)) {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
                TextField(
                    value = importText,
                    onValueChange = { importText = it },
                    label = stringResource(R.string.mcp_import_json_hint),
                    singleLine = false,
                    enabled = !working,
                    modifier = Modifier.fillMaxWidth(),
                )
                EtaTextButton(
                    text = stringResource(R.string.mcp_import_paste_clipboard),
                    onClick = { importText = readMcpClipboardText(context).orEmpty() },
                )
                importError?.let {
                    Text(
                        text = it,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.error,
                    )
                }
            }
            MiuixDialogActions(
                modifier = Modifier.padding(top = 16.dp),
                confirmText = if (working) {
                    stringResource(R.string.mcp_import_working)
                } else {
                    stringResource(R.string.mcp_import_json)
                },
                confirmEnabled = !working,
                onCancel = { showImport = false },
                onConfirm = {
                    when (val parsed = McpServerConfigJson.parse(importText)) {
                        is McpServerConfigParseResult.Failure -> importError = parsed.message
                        is McpServerConfigParseResult.Success -> scope.launch {
                            working = true
                            importError = null
                            val outcome = withContext(Dispatchers.IO) {
                                importMcpServers(parsed.entries)
                            }
                            working = false
                            if (outcome.imported == 0) {
                                // 一条都没导入时把首条失败原因留在弹窗里：用户要照着改 JSON，
                                // 一个 Toast 一闪而过等于什么都没说。
                                importError = outcome.firstError
                                    ?: resources.getString(R.string.mcp_connection_failed)
                            } else {
                                showImport = false
                                importText = ""
                                val base = if (outcome.failed == 0) {
                                    resources.getString(R.string.mcp_import_result, outcome.imported)
                                } else {
                                    resources.getString(
                                        R.string.mcp_import_result_partial,
                                        outcome.imported,
                                        outcome.failed,
                                    )
                                }
                                val skipped = if (parsed.skipped.isEmpty()) {
                                    ""
                                } else {
                                    "\n" + resources.getString(
                                        R.string.mcp_import_skipped,
                                        parsed.skipped.size,
                                        parsed.skipped.take(3).joinToString("；") {
                                            "${it.name}：${it.reason}"
                                        },
                                    )
                                }
                                Toast.makeText(context, base + skipped, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                },
            )
        }
    }
}

@Composable
internal fun McpServerDetailScreen(
    serverId: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val servers by McpServerRepository.serversFlow().collectAsState(initial = emptyList())
    val server = servers.firstOrNull { it.id == serverId }
    var working by remember { mutableStateOf(false) }
    var pendingRiskyTool by remember { mutableStateOf<McpToolDefinition?>(null) }
    var pendingBulk by remember { mutableStateOf<PendingBulk?>(null) }
    var showDelete by remember { mutableStateOf(false) }
    var showToken by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    var showHeaders by remember { mutableStateOf(false) }
    var headersText by remember { mutableStateOf("") }
    var headersError by remember { mutableStateOf<String?>(null) }
    var headerNames by remember(serverId) { mutableStateOf<List<String>>(emptyList()) }

    LaunchedEffect(serverId) {
        headerNames = withContext(Dispatchers.IO) {
            McpServerRepository.customHeaders(serverId).keys.sorted()
        }
    }

    MiuixScaffoldPage(
        title = server?.name ?: stringResource(R.string.route_mcp_server_detail),
        onBack = onBack,
        actions = {
            IconButton(
                enabled = server != null && !working,
                onClick = {
                    scope.launch {
                        working = true
                        val result = withContext(Dispatchers.IO) {
                            runCatching { McpServerManager.refresh(serverId) }
                        }
                        working = false
                        Toast.makeText(
                            context,
                            result.fold(
                                onSuccess = {
                                    val messageRes = if (it.toolsTruncationReason != null) {
                                        R.string.mcp_refreshed_truncated
                                    } else {
                                        R.string.mcp_refreshed
                                    }
                                    resources.getString(messageRes, it.tools.size)
                                },
                                onFailure = { it.message ?: resources.getString(R.string.mcp_refresh_failed) },
                            ),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.mcp_refresh_tools),
                )
            }
        },
    ) {
        if (server == null) {
            item(key = "missing") {
                ListEmptyState(title = stringResource(R.string.mcp_server_missing))
            }
            return@MiuixScaffoldPage
        }
        item(key = "server") {
            EtaPreferenceGroupTitle(stringResource(R.string.mcp_server_settings))
            EtaPreferenceGroup {
                EtaSwitchPreference(
                    title = stringResource(R.string.mcp_enable_server),
                    summary = server.url,
                    checked = server.enabled,
                    onCheckedChange = { enabled ->
                        scope.launch(Dispatchers.IO) {
                            McpServerRepository.update(server.copy(enabled = enabled))
                        }
                    },
                )

                EtaPreferenceDivider(hasLeading = false)
                EtaArrowPreference(
                    title = stringResource(R.string.mcp_update_token),
                    summary = stringResource(
                        if (server.authorizationType == McpAuthorizationType.BEARER) {
                            R.string.mcp_token_configured
                        } else {
                            R.string.mcp_no_authentication
                        }
                    ),
                    onClick = { showToken = true },
                )

                EtaPreferenceDivider(hasLeading = false)
                val oauthCredential by produceState<McpOAuthCredential?>(null, serverId) {
                    value = withContext(Dispatchers.IO) { McpServerRepository.oauthCredential(serverId) }
                }
                EtaArrowPreference(
                    title = stringResource(R.string.mcp_oauth_title),
                    summary = when {
                        server.authorizationType != McpAuthorizationType.OAUTH ->
                            stringResource(R.string.mcp_oauth_not_enabled)
                        oauthCredential?.isAuthorized == true ->
                            stringResource(R.string.mcp_oauth_authorized)
                        else -> stringResource(R.string.mcp_oauth_needs_reauth)
                    },
                    onClick = {
                        if (working) return@EtaArrowPreference
                        working = true
                        scope.launch {
                            // 授权码 + PKCE：拉起系统浏览器，回调由本地 loopback 接收。
                            val result = runCatching {
                                val credential = withContext(Dispatchers.IO) {
                                    McpOAuthManager.authorize(
                                        serverUrl = server.url,
                                        overrides = McpOAuthClientOverrides(),
                                        controller = AgentRunController(),
                                        onAuthorizationUrl = { url ->
                                            runCatching {
                                                context.startActivity(
                                                    Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                                )
                                            }
                                        },
                                    )
                                }
                                withContext(Dispatchers.IO) {
                                    McpServerRepository.saveOAuthCredential(serverId, credential)
                                    McpServerRepository.update(
                                        server.copy(authorizationType = McpAuthorizationType.OAUTH),
                                    )
                                }
                            }
                            working = false
                            Toast.makeText(
                                context,
                                result.fold(
                                    onSuccess = { resources.getString(R.string.mcp_oauth_authorized) },
                                    onFailure = { it.message ?: resources.getString(R.string.mcp_oauth_failed) },
                                ),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                )
                if (server.authorizationType == McpAuthorizationType.OAUTH) {
                    EtaPreferenceDivider(hasLeading = false)
                    EtaArrowPreference(
                        title = stringResource(R.string.mcp_oauth_revoke),
                        summary = stringResource(R.string.mcp_oauth_revoke_summary),
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    McpOAuthManager.revokeBestEffort(McpServerRepository.oauthCredential(serverId))
                                    McpServerRepository.clearOAuthCredential(serverId)
                                    McpServerRepository.update(
                                        server.copy(authorizationType = McpAuthorizationType.NONE),
                                    )
                                }
                                Toast.makeText(
                                    context,
                                    resources.getString(R.string.mcp_oauth_revoked),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                    )
                }
                EtaPreferenceDivider(hasLeading = false)
                EtaArrowPreference(
                    title = stringResource(R.string.mcp_custom_headers),
                    summary = if (headerNames.isEmpty()) {
                        stringResource(R.string.mcp_custom_headers_none)
                    } else {
                        stringResource(R.string.mcp_custom_headers_count, headerNames.size)
                    },
                    onClick = {
                        scope.launch {
                            val headers = withContext(Dispatchers.IO) {
                                McpServerRepository.customHeaders(serverId)
                            }
                            headersText = McpServerConfigJson.renderHeaderLines(headers)
                            headersError = null
                            showHeaders = true
                        }
                    },
                )
            }
        }
        item(key = "tool-actions") {
            val current = server
            if (current.tools.isNotEmpty()) {
                fun enable(names: Set<String>) {
                    val toAdd = names.filter { it !in current.enabledToolNames }.toSet()
                    if (toAdd.isEmpty()) return
                    val risky = current.tools.filter { it.name in toAdd && it.readOnlyHint != true }
                    if (risky.isEmpty()) {
                        scope.launch(Dispatchers.IO) {
                            McpServerRepository.setToolsEnabled(serverId, toAdd, true)
                        }
                    } else {
                        pendingBulk = PendingBulk(toAdd, risky)
                    }
                }

                val readOnly = current.tools.filter { it.readOnlyHint == true }.map { it.name }.toSet()
                val writable = current.tools.map { it.name }.toSet() - readOnly
                EtaPreferenceGroupTitle("快捷勾选")
                Column(modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding)) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        EtaTextButton(text = "全选只读（${readOnly.size}）", onClick = { enable(readOnly) })
                        EtaTextButton(
                            text = "清空",
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    McpServerRepository.setToolsEnabled(
                                        serverId,
                                        current.tools.map { it.name },
                                        false,
                                    )
                                }
                            },
                        )
                        if (isGitHubServer(current)) {
                            EtaTextButton(
                                text = "GitHub 常用预设",
                                onClick = { enable(githubPresetNames(current.tools)) },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        toolGroups(current.tools).forEach { group ->
                            EtaTextButton(
                                text = "${group.label}（${group.names.size}）",
                                onClick = { enable(group.names) },
                            )
                        }
                        if (writable.isNotEmpty()) {
                            EtaTextButton(text = "可写（${writable.size}）", onClick = { enable(writable) })
                        }
                    }
                }
            }
        }
        server.toolsTruncationReason?.let { reason ->
            item(key = "tools-truncated") {
                EtaPreferenceGroup(modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding)) {
                    EtaPreference(
                        title = stringResource(R.string.mcp_tools_truncated_title, server.tools.size),
                        titleColor = BasicComponentColors(
                            color = MiuixTheme.colorScheme.error,
                            disabledColor = MiuixTheme.colorScheme.disabledOnSurface,
                        ),
                        summary = stringResource(reason.summaryRes()),
                    )
                }
            }
        }
        item(key = "tools") {
            EtaPreferenceGroupTitle(stringResource(R.string.mcp_tools_count, server.tools.size))
            EtaPreferenceGroup {
                if (server.tools.isEmpty()) {
                    ListEmptyState(
                        title = stringResource(R.string.mcp_no_tools),
                        summary = stringResource(R.string.mcp_refresh_tools_hint),
                        icon = Icons.Rounded.Refresh,
                    )
                } else {
                    server.tools.forEachIndexed { index, tool ->
                        if (index > 0) EtaPreferenceDivider(hasLeading = false)
                        val checked = tool.name in server.enabledToolNames
                        EtaSwitchPreference(
                            title = tool.title.ifBlank { tool.name },
                            summary = toolSummary(tool),
                            checked = checked,
                            onCheckedChange = { enabled ->
                                if (enabled && tool.readOnlyHint != true) {
                                    pendingRiskyTool = tool
                                } else {
                                    scope.launch(Dispatchers.IO) {
                                        McpServerRepository.setToolEnabled(serverId, tool.name, enabled)
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
        item(key = "delete") {
            EtaPreferenceGroup(modifier = Modifier.padding(horizontal = EtaPreferenceDefaults.SidePadding).padding(top = 8.dp, bottom = EtaPreferenceDefaults.GroupSpacing)) {
                EtaPreference(
                    title = stringResource(R.string.mcp_delete_server),
                    titleColor = BasicComponentColors(
                        color = MiuixTheme.colorScheme.error,
                        disabledColor = MiuixTheme.colorScheme.disabledOnSurface,
                    ),
                    summary = stringResource(R.string.mcp_delete_server_summary),
                    onClick = { showDelete = true },
                )
            }
        }
    }

    pendingRiskyTool?.let { tool ->
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.mcp_enable_risky_tool),
            summary = stringResource(R.string.mcp_enable_risky_tool_summary, tool.name, server?.name.orEmpty()),
            onDismissRequest = { pendingRiskyTool = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.mcp_enable_tool),
                destructive = true,
                onCancel = { pendingRiskyTool = null },
                onConfirm = {
                    scope.launch(Dispatchers.IO) {
                        McpServerRepository.setToolEnabled(serverId, tool.name, true)
                    }
                    pendingRiskyTool = null
                },
            )
        }
    }

    pendingBulk?.let { bulk ->
        EtaWindowDialog(
            show = true,
            title = "开启 ${bulk.names.size} 个工具",
            summary = buildString {
                append("其中 ${bulk.risky.size} 个可以修改数据：")
                append(bulk.risky.take(6).joinToString("、") { it.name })
                if (bulk.risky.size > 6) append(" 等")
            },
            onDismissRequest = { pendingBulk = null },
        ) {
            MiuixDialogActions(
                confirmText = "确认开启",
                destructive = true,
                onCancel = { pendingBulk = null },
                onConfirm = {
                    scope.launch(Dispatchers.IO) {
                        McpServerRepository.setToolsEnabled(serverId, bulk.names, true)
                    }
                    pendingBulk = null
                },
            )
        }
    }

    EtaWindowDialog(
        show = showToken,
        title = stringResource(R.string.mcp_update_token),
        summary = stringResource(R.string.mcp_update_token_summary),
        onDismissRequest = { showToken = false },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextField(
                value = token,
                onValueChange = { token = it },
                label = stringResource(R.string.mcp_bearer_token),
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_save),
                onCancel = { showToken = false },
                onConfirm = {
                    server?.let { current ->
                        scope.launch(Dispatchers.IO) {
                            McpServerRepository.update(
                                current.copy(
                                    authorizationType = if (token.isBlank()) {
                                        McpAuthorizationType.NONE
                                    } else {
                                        McpAuthorizationType.BEARER
                                    },
                                ),
                                bearerToken = token,
                            )
                        }
                        token = ""
                        showToken = false
                    }
                },
            )
        }
    }

    EtaWindowDialog(
        show = showHeaders,
        title = stringResource(R.string.mcp_custom_headers),
        summary = stringResource(R.string.mcp_custom_headers_hint),
        onDismissRequest = { showHeaders = false },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextField(
                value = headersText,
                onValueChange = { headersText = it },
                label = stringResource(R.string.mcp_custom_headers_hint),
                singleLine = false,
                modifier = Modifier.fillMaxWidth(),
            )
            headersError?.let {
                Text(
                    text = it,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error,
                )
            }
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_save),
                onCancel = { showHeaders = false },
                onConfirm = {
                    val parsed = runCatching { McpServerConfigJson.parseHeaderLines(headersText) }
                    parsed.onSuccess { headers ->
                        server?.let { current ->
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    McpServerRepository.update(current, headers = headers)
                                }
                                headerNames = headers.keys.sorted()
                                headersText = ""
                                headersError = null
                                showHeaders = false
                                Toast.makeText(
                                    context,
                                    resources.getString(R.string.mcp_custom_headers_saved),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    }.onFailure { headersError = it.message }
                },
            )
        }
    }

    EtaWindowDialog(
        show = showDelete,
        title = stringResource(R.string.mcp_delete_server),
        summary = stringResource(R.string.mcp_delete_confirm, server?.name.orEmpty()),
        onDismissRequest = { showDelete = false },
    ) {
        MiuixDialogActions(
            confirmText = stringResource(R.string.ui_delete_3755f5),
            destructive = true,
            onCancel = { showDelete = false },
            onConfirm = {
                scope.launch {
                    withContext(Dispatchers.IO) { McpServerRepository.delete(serverId) }
                    onBack()
                }
            },
        )
    }
}

@Composable
private fun toolSummary(tool: McpToolDefinition): String = when {
    tool.readOnlyHint == true -> tool.description.ifBlank { stringResource(R.string.mcp_read_only_tool) }
    else -> tool.description.ifBlank { stringResource(R.string.mcp_may_modify_data) }
}

/** 批量勾选的中转状态：先确认，再一次性写入。 */
private data class PendingBulk(val names: Set<String>, val risky: List<McpToolDefinition>)

private data class ToolGroupSpec(val label: String, val names: Set<String>)

/** 按名字前缀把工具归类，给「一键勾选」用。 */
private fun toolGroups(tools: List<McpToolDefinition>): List<ToolGroupSpec> {
    fun match(vararg keys: String) = tools
        .filter { tool -> keys.any { tool.name.contains(it) } }
        .map { it.name }
        .toSet()
    return listOf(
        ToolGroupSpec("Issue", match("issue")),
        ToolGroupSpec("PR", match("pull_request")),
        ToolGroupSpec("仓库与文件", match("repo", "file", "branch", "commit", "gist")),
        ToolGroupSpec("Actions", match("workflow", "actions", "check")),
        ToolGroupSpec("搜索", match("search")),
    ).filter { it.names.isNotEmpty() }
}

/** GitHub 预设里额外开启的写操作；删除类一律不碰。 */
private val GITHUB_PRESET_WRITES = setOf(
    "issue_write",
    "add_issue_comment",
    "create_pull_request",
    "merge_pull_request",
    "create_branch",
    "create_or_update_file",
    "push_files",
    "create_repository",
)

private fun githubPresetNames(tools: List<McpToolDefinition>): Set<String> = tools
    .filter { it.readOnlyHint == true || it.name in GITHUB_PRESET_WRITES }
    .map { it.name }
    .toSet()

private fun isGitHubServer(server: McpServerSetting): Boolean =
    server.url.contains("githubcopilot", ignoreCase = true)

private fun McpDiscoveryTruncation.summaryRes(): Int = when (this) {
    McpDiscoveryTruncation.TOOL_LIMIT -> R.string.mcp_tools_truncated_tool_limit
    McpDiscoveryTruncation.PAGE_LIMIT -> R.string.mcp_tools_truncated_page_limit
    McpDiscoveryTruncation.SIZE_LIMIT -> R.string.mcp_tools_truncated_size_limit
    McpDiscoveryTruncation.CURSOR_LOOP -> R.string.mcp_tools_truncated_cursor_loop
}

private data class McpImportOutcome(
    val imported: Int,
    val failed: Int,
    val firstError: String?,
)

/**
 * 批量导入：每条先 discover 再落库，一条失败不影响其它条。
 *
 * 不把整批包成一个事务：MCP 服务器是互相独立的外部依赖，一个是坏的 TLS 证书
 * 不该让另外九个本来能用的服务器一起回滚。
 */
private suspend fun importMcpServers(entries: List<McpServerConfigEntry>): McpImportOutcome {
    var imported = 0
    var failed = 0
    var firstError: String? = null
    entries.forEach { entry ->
        runCatching {
            val draft = McpServerSetting(
                id = "",
                name = entry.name,
                url = entry.url,
                protocolMode = McpProtocolMode.AUTO,
                authorizationType = entry.authorizationType,
                enabled = entry.enabled,
            )
            val discovered = McpServerManager.discover(
                server = draft,
                bearerToken = entry.bearerToken,
                headers = entry.headers,
            )
            McpServerRepository.add(
                server = discovered,
                bearerToken = entry.bearerToken.orEmpty(),
                headers = entry.headers,
            )
        }.onSuccess {
            imported += 1
        }.onFailure { failure ->
            failed += 1
            if (firstError == null) {
                firstError = "${entry.name}：${failure.message ?: "连接失败"}"
            }
        }
    }
    return McpImportOutcome(imported = imported, failed = failed, firstError = firstError)
}

/** 读剪贴板纯文本；没有内容或系统不返回文本时给空字符串，让输入框保持原样。 */
private fun readMcpClipboardText(context: Context): String? {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = clipboard.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(context).toString().takeIf(String::isNotBlank)
}
