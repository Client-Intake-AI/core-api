package com.clientintake.coreapi.evals

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class EvalOptionsTest {
    private val properties =
        """
        llm.base-url=${'$'}{LLM_BASE_URL:`https://openrouter.ai/api/v1`}
        llm.model=${'$'}{LLM_MODEL:vendor/model-a}
        llm.reasoning-effort=${'$'}{LLM_REASONING_EFFORT:}
        """.trimIndent()

    @Test
    fun `the production model is the env var when set, else the default in application properties`() {
        assertEquals("vendor/model-a", productionSetting("llm.model", "LLM_MODEL", properties, emptyMap()))
        assertEquals("vendor/model-a", productionSetting("llm.model", "LLM_MODEL", properties, mapOf("LLM_MODEL" to " ")))
        assertEquals("vendor/model-b", productionSetting("llm.model", "LLM_MODEL", properties, mapOf("LLM_MODEL" to "vendor/model-b")))
        assertNull(productionSetting("llm.reasoning-effort", "LLM_REASONING_EFFORT", properties, emptyMap()))
        assertEquals("https://openrouter.ai/api/v1", productionSetting("llm.base-url", "LLM_BASE_URL", properties, emptyMap()))
    }

    @Test
    fun `options default to three runs and a three dollar limit`() {
        val o = parseOptions(emptyList())
        assertEquals(1..3, o.runs)
        assertEquals(3.0, o.maxCostUsd)
        assertNull(o.candidates)
    }

    @Test
    fun `options parse lists, ranges, and flags`() {
        val o = parseOptions(listOf("--candidates", "a/b,c/d", "--runs=2-3", "--free", "--max-cost-usd", "0.5"))
        assertEquals(listOf("a/b", "c/d"), o.candidates)
        assertEquals(2..3, o.runs)
        assertEquals(true, o.free)
        assertEquals(0.5, o.maxCostUsd)
    }

    @Test
    fun `unknown options are refused`() {
        assertThrows<UsageException> { parseOptions(listOf("--max-cost", "1")) }
    }
}
