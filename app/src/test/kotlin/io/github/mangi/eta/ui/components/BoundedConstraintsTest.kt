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
