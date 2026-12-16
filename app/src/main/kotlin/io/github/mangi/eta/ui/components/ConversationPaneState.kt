package io.github.mangi.eta.ui.components

import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.gestures.snapTo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlin.math.abs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull

/**
 * 侧滑层的目标面：Closed=仅对话，Open=左滑进会话列表，Workspace=再左滑进文件面板。
 * （Git 不再是侧滑锚点：改走全屏页 [io.github.mangi.eta.ui.navigation.AppRoute.Git]，2026-11-28。）
 * 锚点数值与手势连续性见 ConversationSidePaneScaffold。
 */
internal enum class ConversationPaneAnchor {
    Closed,
    Open,
    /** 向左拖到底：右侧工作区面板占据主视觉。 */
    Workspace,
}

internal fun conversationPaneSettledValues(
    state: AnchoredDraggableState<ConversationPaneAnchor>,
    isDragging: () -> Boolean,
): Flow<ConversationPaneAnchor> = snapshotFlow {
    val anchor = state.settledValue
    val position = state.anchors.positionOf(anchor)
    if (!isDragging() && !state.isAnimationRunning && abs(state.offset - position) < 0.5f) {
        anchor
    } else {
        null
    }
    // 必须先让 snapshotFlow 观察到运动中的 null，再过滤；回到原锚点也要重新同步。
}.filterNotNull()

/**
 * 窄屏侧边对话抽屉/工作区滑层的单一真相源（本地适配上游 7be2cc5a9 的单源状态机，保留三锚点）。
 *
 * 直接持有物理拖拽与动画状态，消除外部布尔值与内部 AnchoredDraggableState 双向同步的竞态：
 * 无论抽屉处于静止展开、手势滑开惯性动画中途还是半开状态，调用 [open] / [close] / [snapTo]
 * 都会立刻抢占当前过渡并收敛到目标锚点。
 */
@Stable
internal class ConversationPaneState(
    initialAnchor: ConversationPaneAnchor = ConversationPaneAnchor.Closed,
) {
    internal val dragState: AnchoredDraggableState<ConversationPaneAnchor> = AnchoredDraggableState(
        initialValue = initialAnchor,
        anchors = DraggableAnchors {},
    )

    internal val settleAnimation = spring<Float>(
        dampingRatio = SettleDampingRatio,
        stiffness = SettleStiffness,
        visibilityThreshold = SettleVisibilityThresholdPx,
    )

    private var pendingAnchor by mutableStateOf<ConversationPaneAnchor?>(initialAnchor)
    private var measuredPaneWidthPx: Float = 0f
    private var measuredScreenWidthPx: Float = 0f
    private var hasMeasuredAnchors: Boolean = false

    internal val targetAnchor: ConversationPaneAnchor
        get() = pendingAnchor ?: dragState.targetValue

    /** 目标面为 Open 即视为展开。 */
    val isOpen: Boolean
        get() = targetAnchor == ConversationPaneAnchor.Open

    /** 任意露出宽度（含工作区滑层）。 */
    val isRevealed: Boolean
        get() {
            val currentOffset = dragState.offset
            return if (currentOffset.isNaN()) {
                isOpen || targetAnchor == ConversationPaneAnchor.Workspace
            } else {
                currentOffset > SettleVisibilityThresholdPx
            }
        }

    internal fun updateAnchors(paneWidthPx: Float, screenWidthPx: Float) {
        if (!paneWidthPx.isFinite() || paneWidthPx <= 0f) return
        if (!screenWidthPx.isFinite() || screenWidthPx <= 0f) return
        if (hasMeasuredAnchors &&
            abs(paneWidthPx - measuredPaneWidthPx) < 0.5f &&
            abs(screenWidthPx - measuredScreenWidthPx) < 0.5f
        ) return
        val target = pendingAnchor ?: dragState.targetValue
        pendingAnchor = null
        measuredPaneWidthPx = paneWidthPx
        measuredScreenWidthPx = screenWidthPx
        hasMeasuredAnchors = true
        val anchors = DraggableAnchors {
            ConversationPaneAnchor.Closed at 0f
            ConversationPaneAnchor.Open at paneWidthPx
            // 负向锚点：同一个 anchoredDraggable 向左拖就能到工作区。
            ConversationPaneAnchor.Workspace at -screenWidthPx
        }
        dragState.updateAnchors(anchors, newTarget = target)
    }

    suspend fun open() = animateToAnchor(ConversationPaneAnchor.Open)

    suspend fun showWorkspace() = animateToAnchor(ConversationPaneAnchor.Workspace)

    suspend fun close() = animateToAnchor(ConversationPaneAnchor.Closed)

    suspend fun animateToAnchor(anchor: ConversationPaneAnchor) {
        if (!hasMeasuredAnchors) {
            pendingAnchor = anchor
            return
        }
        pendingAnchor = null
        dragState.animateTo(anchor, settleAnimation)
    }

    suspend fun snapTo(anchor: ConversationPaneAnchor) {
        if (!hasMeasuredAnchors) {
            pendingAnchor = anchor
            return
        }
        pendingAnchor = null
        dragState.snapTo(anchor)
    }

    companion object {
        internal const val SettleDampingRatio = 1f
        internal const val SettleStiffness = 146f
        internal const val SettleVisibilityThresholdPx = 0.5f
        internal const val SettlePositionThresholdFraction = 0.5f

        val Saver: Saver<ConversationPaneState, String> = Saver(
            save = { it.targetAnchor.name },
            restore = { name ->
                val anchor = runCatching { ConversationPaneAnchor.valueOf(name) }
                    .getOrDefault(ConversationPaneAnchor.Closed)
                ConversationPaneState(anchor)
            },
        )
    }
}

@Composable
internal fun rememberConversationPaneState(
    initialAnchor: ConversationPaneAnchor = ConversationPaneAnchor.Closed,
): ConversationPaneState = rememberSaveable(saver = ConversationPaneState.Saver) {
    ConversationPaneState(initialAnchor)
}
