package io.github.mangi.eta.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.model.PlanStepUi
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 目标编辑弹窗：一个多行目标描述 + 一个「一行一条」的验收条件编辑框。
 *
 * 为什么不用行内编辑：目标正文常驻在输入框上方，行内编辑会让面板高度随光标跳动，
 * 而验收条件是多条文本，行内逐条编辑需要嵌套焦点管理。弹窗一次性把两样都改完、
 * 一次落库，取消则整份草稿丢弃，语义最干净。
 *
 * 编辑框只收文本，不收状态：验收条件「通过/未通过」是核对结果，不是用户编辑出来的，
 * 合并时按文本原样保留旧状态（见 [mergeCriteria]）。
 */
@Composable
internal fun AgentGoalEditorDialog(
    initialGoal: String,
    initialCriteria: List<PlanStepUi>,
    onDismiss: () -> Unit,
    onSave: (String, List<String>) -> Unit,
) {
    // remember 必须带初始值作 key：弹窗内容若被 WindowDialog 保留在组合里，
    // 无 key 时第二次打开仍是上次的空草稿，表现为「保存后再开编辑为空」。
    var goal by remember(initialGoal) { mutableStateOf(initialGoal) }
    var criteriaText by remember(initialCriteria) {
        mutableStateOf(initialCriteria.joinToString("\n") { it.text })
    }
    // 对齐 Nexo 的编辑校验：目标与验收条件必须同时有效（目标非空、验收条件 ≥1 条），
    // 否则「完成」没有可核对的判据，保存按钮保持不可用。
    val criteriaLines = remember(criteriaText) {
        criteriaText.lineSequence().map(String::trim).filter(String::isNotEmpty).distinct().toList()
    }
    val canSave = goal.isNotBlank() && criteriaLines.isNotEmpty()
    EtaWindowDialog(
        show = true,
        title = stringResource(R.string.chat_goal_edit_title),
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            GoalEditorField(
                value = goal,
                hint = stringResource(R.string.chat_goal_edit_hint),
                minHeight = 64.dp,
                onValueChange = { goal = it },
            )
            Text(
                text = stringResource(R.string.chat_goal_criteria_edit_label),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            GoalEditorField(
                value = criteriaText,
                hint = stringResource(R.string.chat_goal_criteria_edit_hint),
                minHeight = 96.dp,
                onValueChange = { criteriaText = it },
            )
            if (goal.isNotBlank() && criteriaLines.isEmpty()) {
                Text(
                    text = stringResource(R.string.chat_goal_criteria_required_hint),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            MiuixDialogActions(
                confirmText = stringResource(R.string.chat_goal_edit_save),
                confirmEnabled = canSave,
                onCancel = onDismiss,
                onConfirm = { onSave(goal.trim(), criteriaLines) },
            )
        }
    }
}

/** 输入框：浅底圆角、空值走占位文案，样式与分类重命名弹窗保持一致。 */
@Composable
private fun GoalEditorField(
    value: String,
    hint: String,
    minHeight: Dp,
    onValueChange: (String) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .clip(RoundedCornerShape(12.dp))
            .background(MiuixTheme.colorScheme.surfaceContainerHighest)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        if (value.isEmpty()) {
            Text(
                text = hint,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        BasicTextField(
            value = value,
            onValueChange = { if (it.length <= 2000) onValueChange(it) },
            textStyle = TextStyle(
                color = MiuixTheme.colorScheme.onSurface,
                fontSize = MiuixTheme.textStyles.body2.fontSize,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
