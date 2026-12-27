package io.github.mangi.eta.data.repository

import io.github.mangi.eta.data.model.ReasoningEffort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteModelInferenceCapabilitiesTest {
    @Test
    fun parsesNestedReasoningCapabilityAndSupportedEfforts() {
        val model = RemoteModelFetcher.parseOpenAiModels(
            """{"data":[{"id":"remote-reasoner","capabilities":{"reasoning":{"supported":true,"efforts":["low","high"],"default":"high"}}}]}"""
        ).single()

        assertEquals(true, model.reasoning)
        assertEquals(listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH), model.reasoningCapabilities?.supportedEfforts)
        assertEquals(ReasoningEffort.HIGH, model.reasoningCapabilities?.defaultEffort)
    }

    @Test
    fun parsesTopLevelGatewayLevelsAndExplicitlyDisabledReasoningWins() {
        val models = RemoteModelFetcher.parseOpenAiModels(
            """{"reasoning_levels":["low","medium","high"],"data":[{"id":"enabled"},{"id":"disabled","reasoning":false}]}"""
        ).associateBy { it.modelId }

        assertEquals(true, models.getValue("enabled").reasoning)
        assertEquals(listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
            models.getValue("enabled").reasoningCapabilities?.supportedEfforts)
        assertFalse(models.getValue("disabled").reasoning ?: true)
        assertEquals(null, models.getValue("disabled").reasoningCapabilities)
    }
}
