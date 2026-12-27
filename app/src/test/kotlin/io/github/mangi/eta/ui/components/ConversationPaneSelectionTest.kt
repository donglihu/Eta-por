package io.github.mangi.eta.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationPaneSelectionTest {
    @Test
    fun firstRevealScrollIndexAccountsForHeadersAndRecentSection() {
        assertEquals(3, conversationListItemIndex(listOf(2, 1), 0, 0, hasRecentSection = false))
        assertEquals(7, conversationListItemIndex(listOf(2, 1), 1, 0, hasRecentSection = true))
    }

    @Test
    fun categorySelectionAddsOrRemovesAllEligibleConversationsWithoutTouchingOthers() {
        assertEquals(
            setOf("other", "a", "b"),
            toggleConversationGroupSelection(setOf("other"), setOf("a", "b")),
        )
        assertEquals(
            setOf("other"),
            toggleConversationGroupSelection(setOf("other", "a", "b"), setOf("a", "b")),
        )
    }
}
