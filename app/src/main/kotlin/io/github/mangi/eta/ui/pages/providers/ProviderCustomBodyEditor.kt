package io.github.mangi.eta.ui.pages.providers

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.agent.model.CustomBodyFilter
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.StatusError
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun customBodyErrorMessage(
    context: Context,
    error: CustomBodyFilter.CustomBodyValidationError,
): String = when (error) {
    CustomBodyFilter.CustomBodyValidationError.TooLarge -> "自定义请求体超过 16 KiB 上限"
    CustomBodyFilter.CustomBodyValidationError.InvalidJson -> "不是合法 JSON"
    CustomBodyFilter.CustomBodyValidationError.NotJsonObject -> "顶层必须是 JSON 对象"
    CustomBodyFilter.CustomBodyValidationError.BlankKey -> "不能有空字段名"
    is CustomBodyFilter.CustomBodyValidationError.ProtectedKey ->
        "字段 ${error.key} 由系统管理，不允许覆盖"
}

internal fun LazyListScope.providerCustomBodyEditor(
    customBodyJson: String,
    onCustomBodyJsonChange: (String) -> Unit,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    item(key = "custom_body") {
        ProviderCustomBodySection(
            customBodyJson = customBodyJson,
            onCustomBodyJsonChange = onCustomBodyJsonChange,
            expanded = expanded,
            onExpandedChange = onExpandedChange,
            enabled = enabled,
        )
    }
}

@Composable
internal fun ProviderCustomBodySection(
    customBodyJson: String,
    onCustomBodyJsonChange: (String) -> Unit,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val parsed = remember(customBodyJson) { CustomBodyFilter.parseJsonObject(customBodyJson) }
    val chevronRotation by animateFloatAsState(if (expanded) 180f else 0f)
    val countTitle = when (parsed) {
        is CustomBodyFilter.ParseResult.Valid ->
            if (parsed.entries.isEmpty()) "未设置" else "已设置 ${parsed.entries.size} 项"
        is CustomBodyFilter.ParseResult.Invalid -> "格式有误"
    }
    ProviderSection(title = "自定义请求体") {
        EtaPreference(
            title = countTitle,
            titleColor = if (parsed is CustomBodyFilter.ParseResult.Invalid) {
                BasicComponentDefaults.titleColor(color = StatusError)
            } else {
                BasicComponentDefaults.titleColor()
            },
            summary = "JSON 对象，递归合并到最终请求体；模型级与请求头一并生效。",
            enabled = enabled,
            endActions = {
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    modifier = Modifier.rotate(chevronRotation),
                )
            },
            onClick = { onExpandedChange(!expanded) },
        )
        if (expanded) {
            EtaPreferenceDivider(hasLeading = false)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
            ) {
                TextField(
                    value = customBodyJson,
                    onValueChange = onCustomBodyJsonChange,
                    enabled = enabled,
                    label = "{\"temperature\": 0.7}",
                    singleLine = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                )
                val errorMessage = (parsed as? CustomBodyFilter.ParseResult.Invalid)?.let {
                    customBodyErrorMessage(context, it.error)
                }
                val helper = when {
                    errorMessage != null -> errorMessage
                    else -> "合并时用户字段优先；model/stream/messages 等核心协议字段由系统管理，不允许覆盖。"
                }
                Text(
                    text = helper,
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (errorMessage != null) StatusError else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}
