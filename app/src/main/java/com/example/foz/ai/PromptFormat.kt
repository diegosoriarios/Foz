package com.example.foz.ai

import com.example.foz.model.ModelFamily

/** Rough token estimate used when the engine has no tokenizer exposed. */
fun estimateTokens(text: String): Int =
    if (text.isEmpty()) 0 else (text.length / 3.5f).toInt().coerceAtLeast(1)

/**
 * Formats a system prompt plus conversation using the model family's chat
 * template. Only MediaPipe `.task` models need this; LiteRT-LM applies its
 * own template in-engine.
 */
fun formatPrompt(
    family: ModelFamily,
    system: String,
    history: List<AssistantMessage>
): String = when (family) {
    ModelFamily.QWEN_CHATML -> buildString {
        append("<|im_start|>system\n").append(system).append("<|im_end|>\n")
        history.forEach { message ->
            append("<|im_start|>")
                .append(if (message.isFromUser) "user" else "assistant")
                .append('\n')
            append(message.text.trim()).append("<|im_end|>\n")
        }
        append("<|im_start|>assistant\n")
    }

    ModelFamily.GEMMA, ModelFamily.NATIVE -> buildString {
        append("<start_of_turn>user\n").append(system).append("<end_of_turn>\n")
        append("<start_of_turn>model\nUnderstood.<end_of_turn>\n")
        history.forEach { message ->
            append("<start_of_turn>")
                .append(if (message.isFromUser) "user" else "model")
                .append('\n')
            append(message.text.trim()).append("<end_of_turn>\n")
        }
        append("<start_of_turn>model\n")
    }
}

/** Removes chat-template markers, stop tokens and thinking blocks. */
fun stripStopTokens(family: ModelFamily, raw: String): String {
    var text = raw
    if (family == ModelFamily.QWEN_CHATML) {
        text = text.substringBefore("<|im_end|>")
            .substringBefore("<|endoftext|>")
            .substringBefore("<|im_start|>")
            .substringBefore("<|endoftext|>")
    }
    text = text.replace(Regex("(?s)<think\\b.*?</think\\s*>"), "")
    val openThink = text.indexOf("<think")
    if (openThink >= 0) text = text.substring(0, openThink)
    text = text.substringBefore("<end_of_turn>")
        .substringBefore("<start_of_turn>")
    return text.trim()
}
