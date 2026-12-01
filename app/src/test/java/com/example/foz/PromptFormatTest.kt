package com.example.foz

import com.example.foz.ai.AssistantMessage
import com.example.foz.ai.formatPrompt
import com.example.foz.ai.stripStopTokens
import com.example.foz.model.ModelFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptFormatTest {

    @Test
    fun `qwen uses ChatML turns`() {
        val prompt = formatPrompt(
            ModelFamily.QWEN_CHATML,
            "SYS",
            listOf(AssistantMessage(isFromUser = true, text = "oi"))
        )
        assertTrue(prompt.contains("<|im_start|>system\nSYS<|im_end|>"))
        assertTrue(prompt.contains("<|im_start|>user\noi<|im_end|>"))
        assertTrue(prompt.endsWith("<|im_start|>assistant\n"))
        assertFalse(prompt.contains("<start_of_turn>"))
    }

    @Test
    fun `gemma uses start of turn turns`() {
        val prompt = formatPrompt(
            ModelFamily.GEMMA,
            "SYS",
            listOf(AssistantMessage(isFromUser = true, text = "oi"))
        )
        assertTrue(prompt.contains("<start_of_turn>user\nSYS<end_of_turn>"))
        assertTrue(prompt.contains("<start_of_turn>user\noi<end_of_turn>"))
        assertTrue(prompt.endsWith("<start_of_turn>model\n"))
        assertFalse(prompt.contains("<|im_start|>"))
    }

    @Test
    fun `qwen stop tokens are stripped`() {
        assertEquals(
            "Olá!",
            stripStopTokens(ModelFamily.QWEN_CHATML, "Olá!<|im_end|>")
        )
        assertEquals(
            "{\"tool\":\"get_weather\"}",
            stripStopTokens(
                ModelFamily.QWEN_CHATML,
                "{\"tool\":\"get_weather\"}<|im_end|>\nextra"
            )
        )
    }

    @Test
    fun `gemma stop tokens and thinking are stripped`() {
        assertEquals(
            "Pronto.",
            stripStopTokens(ModelFamily.GEMMA, "Pronto.<end_of_turn>")
        )
        assertEquals(
            "Resposta",
            stripStopTokens(ModelFamily.GEMMA, "<think>raciocínio</think>Resposta<end_of_turn>")
        )
    }
}
