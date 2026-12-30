package io.github.mangi.eta.ui.components

import androidx.compose.ui.unit.Constraints

/**
 * 无界约束钳制：Scaffold bottomBar、LazyColumn item、wrapContentHeight(unbounded=true)
 * 等场景会把 maxHeight=Int.MAX_VALUE 传给子级；子级若 fillMaxHeight/固定测量，
 * 就会报 Size(w x 2147483647) is out of range 崩溃（2026-12-29 真机两次）。
 * 自定义 Layout/测量节点在把约束传下去或 layout() 前先过这里。
 */
// 上限取 30_000 而不是贴着 Constraints 位打包天花板（单维 262_142）：
// 真机已崩过 width=100_000/height=99_862 的组合（IllegalArgumentException:
// Can't represent a width of 100000 and height of 99862 in Constraints），
// 说明大尺寸在下游 fixed 构造/打包时并不安全。30_000px 远超任何真实屏幕与
// 尾窗/表格的可见需求，钳到这里只截断病理测量，不影响正常布局。
internal const val MaxBoundedDimensionPx = 30_000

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
