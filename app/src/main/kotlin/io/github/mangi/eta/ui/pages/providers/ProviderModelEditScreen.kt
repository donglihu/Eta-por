
package io.github.mangi.eta.ui.pages.providers

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.CustomBodyFilter
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.provider.GeminiModelCapabilities
import io.github.mangi.eta.data.repository.ModelRepository
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.ui.components.EtaChoiceChip
import io.github.mangi.eta.ui.components.EtaOverlayDialog
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaSwitch
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.MiuixDialogActions
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.model.formatCompactTokenCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 模型添加 / 编辑二级页（移植上游 b8f209f9e 的模型编辑独立页思路）：
 * 由模型列表进入，承担原本居中弹窗的全部字段，并补齐模型级自定义请求体编辑。
 */
@Composable
internal fun ProviderModelEditScreen(
    providerId: String,
    modelId: String?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val providers by ProviderRepository.providersFlow().collectAsStateWithLifecycle(initialValue = null)
    var deleted by remember(providerId, modelId) { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        RuntimeConfigRepository.ensureDefaults(EtaApp.serviceInstance)
    }

    val isNew = modelId.isNullOrBlank()
    val pageTitle = stringResource(
        if (isNew) R.string.page_add_model_532a64 else R.string.page_edit_model_29e31e,
    )
    val loadedProviders = providers
    if (loadedProviders == null || deleted) {
        MiuixScaffoldPage(title = pageTitle, onBack = onBack) {}
        return
    }
    val provider = remember(loadedProviders, providerId) {
        loadedProviders.firstOrNull { it.id == providerId }
    }
    val existingModel = remember(provider, modelId) {
        modelId?.let { id -> provider?.models?.firstOrNull { it.id == id } }
    }
    if (provider == null || (!isNew && existingModel == null)) {
        val missingText = if (provider == null) "服务商不存在" else "未找到该模型"
        MiuixScaffoldPage(title = pageTitle, onBack = onBack) {
            item(key = "missing_model") {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = missingText,
                        style = MiuixTheme.textStyles.body1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    EtaTextButton(text = "返回", onClick = onBack)
                }
            }
        }
        return
    }

    val defaultDisplayName = stringResource(R.string.page_custom_model_25be0f)
    val initialModel = remember(provider.id, existingModel?.id, isNew, defaultDisplayName) {
        existingModel ?: Model(
            id = "",
            modelId = "",
            displayName = defaultDisplayName,
        )
    }
    ProviderModelEditContent(
        provider = provider,
        initialModel = initialModel,
        isNew = isNew,
        pageTitle = pageTitle,
        onDeleted = {
            deleted = true
            onBack()
        },
        onBack = onBack,
    )
}

@Composable
private fun ProviderModelEditContent(
    provider: ProviderSetting,
    initialModel: Model,
    isNew: Boolean,
    pageTitle: String,
    onDeleted: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val nativeGemini = provider is GeminiProviderSetting
    val formKey = "${provider.id}:${initialModel.id}:$isNew"

    var displayName by remember(formKey) { mutableStateOf(initialModel.displayName) }
    var modelId by remember(formKey) { mutableStateOf(initialModel.modelId) }
    var contextWindowOverrideText by remember(formKey) {
        // 早先拉取、未写入窗口的模型也带着远端标注，打开编辑时直接预填。
        mutableStateOf((initialModel.contextWindowOverride ?: initialModel.contextWindow)?.toString().orEmpty())
    }
    // 最大输出长度覆写：留空回落目录值（目录值未落库时即不主动下发）。
    var outputTokensOverrideText by remember(formKey) {
        mutableStateOf(initialModel.outputTokensOverride?.toString().orEmpty())
    }
    // 远端没给能力元数据时（自定义/第三方提供商），按模型家族推断一份，预填到编辑页。
    val inferredCapabilities = remember(formKey) {
        if (initialModel.effectiveReasoningCapabilities == null) {
            io.github.mangi.eta.data.model.ModelReasoningInference.infer(initialModel.modelId)
        } else {
            null
        }
    }
    var reasoningOverrideActive by remember(formKey) {
        mutableStateOf(
            initialModel.reasoningOverride != null ||
                initialModel.reasoningCapabilitiesOverride != null ||
                inferredCapabilities != null,
        )
    }
    var reasoningEnabled by remember(formKey) {
        mutableStateOf(initialModel.supportsReasoning || inferredCapabilities != null)
    }
    var selectedReasoningEfforts by remember(formKey) {
        val base = initialModel.effectiveReasoningCapabilities ?: inferredCapabilities
        mutableStateOf(base?.selectableEfforts?.toSet().orEmpty() + ReasoningEffort.DEFAULT)
    }
    var customBodyJson by remember(formKey) {
        mutableStateOf(CustomBodyFilter.formatJsonObject(initialModel.customBody))
    }
    var customBodyExpanded by remember(formKey) {
        mutableStateOf(initialModel.customBody.isNotEmpty())
    }
    var isSaving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    val contextError = contextWindowInputError(contextWindowOverrideText)
    val contextValue = contextWindowOverrideText.toIntOrNull()
    val maxOutputText = outputTokensOverrideText.trim()
    val maxOutputValue = maxOutputText.takeIf(String::isNotEmpty)?.toIntOrNull()
    val maxOutputError = if (maxOutputText.isNotEmpty() && (maxOutputValue == null || maxOutputValue <= 0)) {
        "最大输出长度必须为正整数"
    } else {
        null
    }
    val customBodyParsed = remember(customBodyJson) { CustomBodyFilter.parseJsonObject(customBodyJson) }
    val customBodyValid = customBodyParsed is CustomBodyFilter.ParseResult.Valid
    val geminiCapabilities = if (nativeGemini) GeminiModelCapabilities.requestReasoningCapabilities(modelId) else null

    fun resetAutomaticReasoning() {
        reasoningOverrideActive = false
        reasoningEnabled = initialModel.reasoning == true
        selectedReasoningEfforts = initialModel.reasoningCapabilities
            ?.selectableEfforts
            ?.toSet()
            .orEmpty() + ReasoningEffort.DEFAULT
    }

    fun updated(): Model = initialModel.copy(
        displayName = displayName.trim(),
        modelId = modelId.trim(),
        contextWindowOverride = contextWindowOverrideText.trim()
            .takeIf(String::isNotEmpty)
            ?.toInt(),
        outputTokensOverride = maxOutputText
            .takeIf(String::isNotEmpty)
            ?.toInt(),
        customBody = (customBodyParsed as? CustomBodyFilter.ParseResult.Valid)?.entries ?: initialModel.customBody,
        reasoningOverride = reasoningEnabled.takeIf { reasoningOverrideActive && geminiCapabilities == null },
        reasoningCapabilitiesOverride = if (reasoningOverrideActive && reasoningEnabled && geminiCapabilities == null) {
            val canDisable = ReasoningEffort.OFF in selectedReasoningEfforts
            (initialModel.effectiveReasoningCapabilities ?: ModelReasoningCapabilities()).copy(
                supportedEfforts = editableReasoningEfforts.filter { effort ->
                    effort != ReasoningEffort.OFF && effort in selectedReasoningEfforts
                },
                defaultEffort = initialModel.effectiveReasoningCapabilities
                    ?.defaultEffort
                    ?.takeIf { it in selectedReasoningEfforts },
                defaultEnabled = true,
                mandatory = !canDisable,
                canDisable = canDisable,
            )
        } else {
            null
        },
    )

    val canSave = !isSaving &&
        displayName.isNotBlank() &&
        modelId.isNotBlank() &&
        contextError == null &&
        maxOutputError == null &&
        customBodyValid

    fun save() {
        if (!canSave) return
        scope.launch {
            isSaving = true
            error = null
            try {
                ModelRepository.saveModel(provider.id, updated())
                RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
                Toast.makeText(
                    context,
                    context.getString(R.string.provider_model_saved, displayName.trim()),
                    Toast.LENGTH_SHORT,
                ).show()
                onBack()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                error = throwable.message ?: context.getString(R.string.page_save_failed_40525a)
            } finally {
                isSaving = false
            }
        }
    }

    MiuixScaffoldPage(title = pageTitle, onBack = onBack) {
        item(key = "model_fields") {
            ProviderSection(title = "模型信息") {
                TextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = stringResource(R.string.ui_display_name_ed16be),
                    singleLine = true,
                    enabled = !isSaving,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                Spacer(modifier = Modifier.height(12.dp))
                TextField(
                    value = modelId,
                    onValueChange = { modelId = it },
                    label = "Model ID",
                    singleLine = true,
                    enabled = !isSaving,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(12.dp))
                TextField(
                    value = contextWindowOverrideText,
                    onValueChange = { value -> contextWindowOverrideText = value.filter(Char::isDigit) },
                    label = stringResource(R.string.ui_context_length_tokens_227860),
                    singleLine = true,
                    enabled = !isSaving,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 10.dp),
                ) {
                    contextWindowPresets.forEach { preset ->
                        EtaChoiceChip(
                            text = formatCompactTokenCount(preset),
                            selected = contextValue == preset,
                            onClick = { contextWindowOverrideText = preset.toString() },
                            enabled = !isSaving,
                        )
                    }
                }
                Text(
                    text = when {
                        contextWindowOverrideText.isBlank() ->
                            stringResource(R.string.provider_context_window_hint)
                        contextError != null ->
                            stringResource(R.string.provider_context_window_invalid)
                        contextValue != null && contextValue !in contextWindowPresets ->
                            stringResource(R.string.provider_context_window_value, formatCompactTokenCount(contextValue))
                        else -> stringResource(R.string.provider_context_window_usage)
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (contextError != null && contextWindowOverrideText.isNotBlank()) {
                        StatusError
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                )
                Spacer(modifier = Modifier.height(12.dp))
                TextField(
                    value = outputTokensOverrideText,
                    onValueChange = { value -> outputTokensOverrideText = value.filter(Char::isDigit) },
                    label = "最大输出长度（token，可选）",
                    singleLine = true,
                    enabled = !isSaving,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = maxOutputError
                        ?: "留空沿用目录默认；运行时按上下文窗口余量自动收紧，避免长对话超窗 400。",
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (maxOutputError != null) StatusError else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                )
            }
        }

        item(key = "model_reasoning") {
            ProviderSection(title = stringResource(R.string.ui_support_thinking_5b9e4c)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = !isSaving && geminiCapabilities == null) {
                            reasoningOverrideActive = true
                            reasoningEnabled = !reasoningEnabled
                        }
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (geminiCapabilities != null && !geminiCapabilities.mandatory) "思考档位使用 Default"
                                else stringResource(R.string.ui_support_thinking_5b9e4c),
                            style = MiuixTheme.textStyles.body1,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (geminiCapabilities != null) {
                                if (geminiCapabilities.mandatory) "该模型必须思考，不支持 Off；Default 使用模型默认档位。"
                                else "尚未确认该模型的思考档位；仅使用 Default，不发送自定义思考档位。"
                            } else if (reasoningOverrideActive) {
                                if (inferredCapabilities != null) {
                                    "档位按模型名推断（非官方元数据）；请按网关实际能力核对后再保存。"
                                } else {
                                    stringResource(R.string.page_covered_model_automatic_capabilities_3fa7d4)
                                }
                            } else {
                                stringResource(
                                    if (initialModel.reasoning == true) {
                                        R.string.provider_auto_reasoning_detected
                                    } else {
                                        R.string.provider_auto_reasoning_unknown
                                    },
                                )
                            },
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    EtaSwitch(
                        checked = geminiCapabilities != null || reasoningEnabled,
                        onCheckedChange = { enabled ->
                            reasoningOverrideActive = true
                            reasoningEnabled = enabled
                        },
                        enabled = !isSaving && geminiCapabilities == null,
                    )
                }
                if (geminiCapabilities != null || reasoningEnabled) {
                    // Default 始终可用（交给模型或 Provider 决定），不作为可选项展示。
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 10.dp),
                    ) {
                        (geminiCapabilities?.supportedEfforts ?: editableReasoningEfforts).forEach { effort ->
                            val checked = geminiCapabilities != null || effort in selectedReasoningEfforts
                            EtaChoiceChip(
                                text = effort.displayName,
                                selected = checked,
                                onClick = {
                                    reasoningOverrideActive = true
                                    selectedReasoningEfforts = if (checked) {
                                        selectedReasoningEfforts - effort
                                    } else {
                                        selectedReasoningEfforts + effort
                                    }
                                },
                                enabled = !isSaving && geminiCapabilities == null,
                            )
                        }
                    }
                }
                Text(
                    text = if (nativeGemini) "Gemini 原生连接只发送已确认支持的思考档位。"
                        else stringResource(R.string.ui_only_check_the_ranges_actually_supported_by_the_mode_2c343d),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                )
                if (reasoningOverrideActive) {
                    EtaPreferenceDivider(hasLeading = false)
                    Text(
                        text = stringResource(R.string.ui_restore_automatic_8d4e1e),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = !isSaving, onClick = ::resetAutomaticReasoning)
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                    )
                }
            }
        }

        providerCustomBodyEditor(
            customBodyJson = customBodyJson,
            onCustomBodyJsonChange = { customBodyJson = it },
            expanded = customBodyExpanded,
            onExpandedChange = { customBodyExpanded = it },
            enabled = !isSaving,
        )

        item(key = "save_actions") {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                error?.let { message ->
                    Text(
                        text = message,
                        style = MiuixTheme.textStyles.footnote2,
                        color = StatusError,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                }
                EtaTextButton(
                    text = if (isSaving) stringResource(R.string.page_saving_d70d42) else stringResource(R.string.page_save_fadf24),
                    onClick = ::save,
                    enabled = canSave,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (!isNew) {
            item(key = "delete_model") {
                EtaTextButton(
                    text = stringResource(R.string.ui_delete_model_cf24da),
                    onClick = { showDeleteDialog = true },
                    enabled = !isSaving,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
        }
    }

    if (showDeleteDialog) {
        EtaOverlayDialog(
            show = true,
            title = stringResource(R.string.ui_delete_model_cf24da),
            summary = stringResource(R.string.provider_model_delete_summary, initialModel.displayName),
            onDismissRequest = { if (!isSaving) showDeleteDialog = false },
        ) {
            MiuixDialogActions(
                confirmText = if (isSaving) context.getString(R.string.page_deleting_6f941d)
                    else context.getString(R.string.page_delete_3755f5),
                cancelEnabled = !isSaving,
                confirmEnabled = !isSaving,
                destructive = true,
                onCancel = { showDeleteDialog = false },
                onConfirm = {
                    scope.launch {
                        isSaving = true
                        error = null
                        try {
                            ModelRepository.deleteModel(provider.id, initialModel.id)
                            RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
                            showDeleteDialog = false
                            onDeleted()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (throwable: Throwable) {
                            error = throwable.message ?: context.getString(R.string.provider_delete_failed)
                            showDeleteDialog = false
                        } finally {
                            isSaving = false
                        }
                    }
                },
            )
        }
    }
}
