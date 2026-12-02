package io.github.mangi.eta.ui.components

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 输入栏底部操作行的尺寸档位。
 *
 * 为什么需要两档：整行需求宽度是固定入口的硬开销（附件/思考/计划 + 上下文环/语音/模型/专家/发送，
 * 运行中还会多出暂停与停止两枚）。屏幕不够时 Compose 不会让 Row 自动换行，而是把受限的 maxWidth
 * 继续传给子项，Miuix IconButton 的 minWidth 只是期望值、`Modifier.size` 也会被父约束截断，
 * 于是图标被压成椭圆、计划胶囊被切成半截。这里给出常规与紧凑两档，由按钮行按实测可用宽度自行选择，
 * 而不是让任何一枚入口在超宽时被挤压变形。
 */
internal data class ChatInputActionMetrics(
    /** 触摸区边长，同时是图标按钮的最小宽高。 */
    val touchSize: Dp,
    /** 图标边长。 */
    val iconSize: Dp,
    /** 左侧同组按钮之间的横向间距。 */
    val gap: Dp,
    /** 计划胶囊左右内边距。 */
    val chipHorizontalPadding: Dp,
    /** 计划胶囊上下内边距。 */
    val chipVerticalPadding: Dp,
    /** 计划胶囊的估算宽度（文字 + 内边距 + 描边），用于判断整行是否放得下。 */
    val chipWidth: Dp,
    /** 思考强度闪电图标边长；常规档刻意比通用图标略小，保持原有视觉重量。 */
    val thinkingIconSize: Dp,
    /** 计划胶囊是否画描边；紧凑档去掉描边换取宽度。 */
    val chipHasBorder: Boolean,
)

/** 常规档：与历史按钮行完全一致，视觉不回归。 */
internal val RegularChatInputActionMetrics = ChatInputActionMetrics(
    touchSize = ChatInputActionSize,
    iconSize = ChatInputActionIconSize,
    gap = 6.dp,
    chipHorizontalPadding = 8.dp,
    chipVerticalPadding = 4.dp,
    chipWidth = 46.dp,
    thinkingIconSize = 21.dp,
    chipHasBorder = true,
)

/** 紧凑档：触摸区 34dp、图标 20dp、间距 2dp，计划胶囊收紧内边距并去掉描边。 */
internal val CompactChatInputActionMetrics = ChatInputActionMetrics(
    touchSize = 34.dp,
    iconSize = 20.dp,
    gap = 2.dp,
    chipHorizontalPadding = 5.dp,
    chipVerticalPadding = 3.dp,
    chipWidth = 36.dp,
    thinkingIconSize = 18.dp,
    chipHasBorder = false,
)

/** 默认始终给出常规档；只有按钮行在空间不足时才向下覆盖成紧凑档。 */
internal val LocalChatInputActionMetrics = compositionLocalOf { RegularChatInputActionMetrics }

/** 按钮行左右两组之间的固定中缝。 */
internal val ChatInputActionMidGap = 8.dp

/** 右侧组内部（上下文环、语音、模型…）的固定间距，比左侧更紧，避免视觉上被拆成两段。 */
internal val ChatInputActionRightGap = 2.dp

/**
 * 估算按钮行的需求宽度，只依赖固定尺寸与入口数量，不做实际测量。
 *
 * 结果用于在常规档与紧凑档之间择优：常规档放得下就用常规档，放不下才降档，
 * 因此常见布局不会因为这次改动反而变紧。
 */
internal fun estimateChatInputActionRowWidth(
    metrics: ChatInputActionMetrics,
    leftIconButtonCount: Int,
    hasPlanChip: Boolean,
    rightButtonCount: Int,
): Dp {
    val leftItems = leftIconButtonCount + if (hasPlanChip) 1 else 0
    val leftWidth = metrics.touchSize * leftIconButtonCount.toFloat() +
        (if (hasPlanChip) metrics.chipWidth else 0.dp) +
        metrics.gap * (leftItems - 1).coerceAtLeast(0).toFloat()
    val rightWidth = metrics.touchSize * rightButtonCount.toFloat() +
        ChatInputActionRightGap * (rightButtonCount - 1).coerceAtLeast(0).toFloat()
    return leftWidth + ChatInputActionMidGap + rightWidth
}
