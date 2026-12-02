package io.github.mangi.eta.ui.components

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁定输入栏按钮行的选档意图：本机 1200px/480dpi 即 400dp 宽，按钮行可用宽度约 380dp。
 *
 * 这几个数字不是装饰：常规档在运行态（多出暂停与停止）会超出可用宽度，正是图标被压成椭圆的
 * 根因；紧凑档必须能放得下，否则降档就没有意义。
 */
class ChatInputActionMetricsTest {

    private val availableWidth = 380.dp

    @Test
    fun streamingRunOverflowsRegularMetrics() {
        val regular = estimateChatInputActionRowWidth(
            metrics = RegularChatInputActionMetrics,
            leftIconButtonCount = 2,
            hasPlanChip = true,
            rightButtonCount = 6,
        )
        assertTrue(
            "运行态常规档需求 $regular 应当超出可用宽度 $availableWidth",
            regular > availableWidth,
        )
    }

    @Test
    fun streamingRunFitsCompactMetrics() {
        val compact = estimateChatInputActionRowWidth(
            metrics = CompactChatInputActionMetrics,
            leftIconButtonCount = 2,
            hasPlanChip = true,
            rightButtonCount = 6,
        )
        assertTrue(
            "运行态紧凑档需求 $compact 应当放得进可用宽度 $availableWidth",
            compact < availableWidth,
        )
    }

    @Test
    fun idleStateKeepsRegularMetrics() {
        val regular = estimateChatInputActionRowWidth(
            metrics = RegularChatInputActionMetrics,
            leftIconButtonCount = 2,
            hasPlanChip = true,
            rightButtonCount = 5,
        )
        assertTrue(
            "空闲态应继续用常规档，否则视觉无谓变紧：$regular",
            regular <= availableWidth,
        )
    }

    @Test
    fun compactIsAlwaysNarrowerThanRegular() {
        for (rightCount in 1..6) {
            val regular = estimateChatInputActionRowWidth(
                metrics = RegularChatInputActionMetrics,
                leftIconButtonCount = 2,
                hasPlanChip = true,
                rightButtonCount = rightCount,
            )
            val compact = estimateChatInputActionRowWidth(
                metrics = CompactChatInputActionMetrics,
                leftIconButtonCount = 2,
                hasPlanChip = true,
                rightButtonCount = rightCount,
            )
            assertTrue("right=$rightCount 时紧凑档必须更窄", compact < regular)
        }
    }
}
