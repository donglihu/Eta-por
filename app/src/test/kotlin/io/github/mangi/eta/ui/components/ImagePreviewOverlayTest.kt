package io.github.mangi.eta.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImagePreviewOverlayTest {
    @Test
    fun longPressOpensOnlyOnceUntilMenuIsDismissed() {
        val opened = reducePreviewMenuState(PreviewMenuState.CLOSED, PreviewMenuEvent.LONG_PRESS)
        assertEquals(PreviewMenuState.OPEN, opened.state)
        assertFalse(opened.dismissOverlay)

        val repeated = reducePreviewMenuState(opened.state, PreviewMenuEvent.LONG_PRESS)
        assertEquals(PreviewMenuState.OPEN, repeated.state)
        assertFalse(repeated.dismissOverlay)
    }

    @Test
    fun backClosesOpenMenuWithoutDismissingOverlay() {
        val transition = reducePreviewMenuState(PreviewMenuState.OPEN, PreviewMenuEvent.BACK)
        assertEquals(PreviewMenuState.CLOSED, transition.state)
        assertFalse(transition.dismissOverlay)
    }

    @Test
    fun backDismissesOverlayWhenMenuIsClosed() {
        val transition = reducePreviewMenuState(PreviewMenuState.CLOSED, PreviewMenuEvent.BACK)
        assertEquals(PreviewMenuState.CLOSED, transition.state)
        assertTrue(transition.dismissOverlay)
    }

    @Test
    fun tapClosesOpenMenuButDismissesOverlayWhenClosed() {
        val closeMenu = reducePreviewMenuState(PreviewMenuState.OPEN, PreviewMenuEvent.TAP)
        assertEquals(PreviewMenuState.CLOSED, closeMenu.state)
        assertFalse(closeMenu.dismissOverlay)

        val dismissOverlay = reducePreviewMenuState(PreviewMenuState.CLOSED, PreviewMenuEvent.TAP)
        assertTrue(dismissOverlay.dismissOverlay)
    }
}
