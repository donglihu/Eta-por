package io.github.mangi.eta.ui.components

import androidx.compose.ui.unit.Constraints

/**
 * 无界约束钳制：Scaffold bottomBar、LazyColumn item、wrapContentHeight(unbounded=true)
 * 等场景会把 maxHeight=Int.MAX_VALUE 传给子级；子级若 fillMaxHeight/固定测量，
 * 就会报 Size(w x 2147483647) is out of range 崩溃（2026-12-29 真机两次）。
 * 自定义 Layout/测量节点在把约束传下去或 layout() 前先过这里。
 */
internal const val MaxBoundedDimensionPx = 100_000

internal fun boundedMaxDimension(value: Int, fallback: Int): Int =
    if (value == Constraints.Infinity || value > MaxBoundedDimensionPx) {
        fallback.coerceIn(0, MaxBoundedDimensionPx)
    } else {
        value.coerceAtLeast(0)
    }

internal fun Constraints.bounded(fallbackWidth: Int, fallbackHeight: Int): Constraints {
    val boundedWidth = boundedMaxDimension(maxWidth, fallbackWidth)
    val boundedHeight = boundedMaxDimension(maxHeight, fallbackHeight)
    return copy(
        minWidth = minWidth.coerceIn(0, boundedWidth),
        maxWidth = boundedWidth,
        minHeight = minHeight.coerceIn(0, boundedHeight),
        maxHeight = boundedHeight,
    )
}
