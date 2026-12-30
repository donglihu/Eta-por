package io.github.mangi.eta.ui.components

import androidx.compose.ui.unit.Constraints
import org.junit.Assert.assertEquals
import org.junit.Test

class BoundedConstraintsTest {
    @Test
    fun infinityHeightFallsBackToFinite() {
        assertEquals(2736, boundedMaxDimension(Constraints.Infinity, 2736))
        assertEquals(912, boundedMaxDimension(912, 2736))
    }

    @Test
    fun clampCapStaysBelowCrashCombination() {
        // 真机崩溃：width=100_000/height=99_862 组合无法在 Constraints 中表示。
        // 钳制上限必须远低于该量级，任何钳制结果都能安全构造 Constraints。
        assertEquals(30_000, MaxBoundedDimensionPx)
        assertEquals(MaxBoundedDimensionPx, boundedMaxDimension(Constraints.Infinity, 100_000))
        assertEquals(MaxBoundedDimensionPx, boundedMaxDimension(100_000, 99_862))
        // 注意不能直接构造 minWidth=100_000 的 Constraints 当输入：那一步本身
        // 就会抛同样的异常（真机崩溃正是下游拿 100_000x99_862 构造 fixed）。
        // 输入用合法的无界约束 + 超限 fallback，验证钳制结果落在安全量级。
        val bounded = Constraints(
            minWidth = MaxBoundedDimensionPx,
            maxWidth = Constraints.Infinity,
            minHeight = MaxBoundedDimensionPx,
            maxHeight = Constraints.Infinity,
        ).bounded(fallbackWidth = 100_000, fallbackHeight = 99_862)
        assertEquals(MaxBoundedDimensionPx, bounded.maxWidth)
        assertEquals(MaxBoundedDimensionPx, bounded.maxHeight)
        assertEquals(MaxBoundedDimensionPx, bounded.minWidth)
        assertEquals(MaxBoundedDimensionPx, bounded.minHeight)
        // 钳制结果可直接构造 fixed 约束不抛异常。
        Constraints.fixed(bounded.maxWidth, bounded.maxHeight)
    }

    @Test
    fun boundedConstraintsClampMinAndMax() {
        val bounded = Constraints(
            minWidth = 0,
            maxWidth = 912,
            minHeight = 500,
            maxHeight = Constraints.Infinity,
        ).bounded(fallbackWidth = 912, fallbackHeight = 2736)
        assertEquals(912, bounded.maxWidth)
        assertEquals(2736, bounded.maxHeight)
        assertEquals(500, bounded.minHeight)
    }
}
