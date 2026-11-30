package com.omnidocs.app.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtModelPolicyTest {

    @Test
    fun resolveEffectiveContextTokens_clampsToModelMaxWhenSmallerThanRamBudget() {
        val effective = LiteRtModelPolicy.resolveEffectiveContextTokens(
            ramBudgetTokens = 8192,
            modelMaxContextTokens = 1280
        )
        assertEquals(1280, effective)
    }

    @Test
    fun resolveEffectiveContextTokens_keepsRamBudgetWhenModelAllowsMore() {
        val effective = LiteRtModelPolicy.resolveEffectiveContextTokens(
            ramBudgetTokens = 4096,
            modelMaxContextTokens = 32768
        )
        assertEquals(4096, effective)
    }

    @Test
    fun resolveEffectiveContextTokens_fallsBackToRamBudgetWhenNullOrNonPositive() {
        assertEquals(6144, LiteRtModelPolicy.resolveEffectiveContextTokens(6144, null))
        assertEquals(6144, LiteRtModelPolicy.resolveEffectiveContextTokens(6144, 0))
        assertEquals(6144, LiteRtModelPolicy.resolveEffectiveContextTokens(6144, -1))
    }

    @Test
    fun shouldAttemptGpuBackend_skipsGpuOnlyWhenMetadataExplicitlyExcludesIt() {
        assertTrue(LiteRtModelPolicy.shouldAttemptGpuBackend(null))
        assertTrue(
            LiteRtModelPolicy.shouldAttemptGpuBackend(
                RuntimeModelMetadata(
                    maxContextTokens = 4096,
                    supportsGpu = true,
                    supportsVision = false,
                    supportsAudio = false,
                    isDynamicContext = true
                )
            )
        )
        assertFalse(
            LiteRtModelPolicy.shouldAttemptGpuBackend(
                RuntimeModelMetadata(
                    maxContextTokens = 1280,
                    supportsGpu = false,
                    supportsVision = false,
                    supportsAudio = false,
                    isDynamicContext = false
                )
            )
        )
    }
}
