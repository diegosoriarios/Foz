package com.example.foz.ai

import java.util.Locale

/** Coarse groups of tools that can be offered to the model together. */
enum class ToolGroup {
    CORE,
    CALENDAR,
    NOTES,
    REMINDERS,
    ALARMS,
    LAUNCHER,
    MEDIA,
    APPS,
    SCREEN
}

private val SCREEN_WORDS = arrayOf(
    "screen", "tela", "tap", "toque", "toque na tela", "click", "clicar",
    "scroll", "rolar", "type", "digitar", "botao", "campo", "field",
    "configuracoes", "settings", "wifi", "bluetooth", "brilho",
    "ativar", "desativar"
)

/**
 * Picks the tool groups relevant to [text]. Keeps the prompt small enough for
 * the 1280-token Qwen context: CORE is always offered, everything else only
 * when the request mentions it. The screen group is added only when screen
 * control/reading is enabled.
 */
fun selectToolGroups(text: String, screenEnabled: Boolean): Set<ToolGroup> {
    val normalized = text.lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
    val padded = " $normalized "
    fun has(vararg words: String): Boolean =
        words.any { padded.contains(" " + it.lowercase(Locale.ROOT) + " ") }

    val groups = linkedSetOf(ToolGroup.CORE)
    if (has(
            "calendar", "calendario", "agenda", "evento", "eventos", "compromisso",
            "reuniao", "event", "schedule"
        )
    ) {
        groups += ToolGroup.CALENDAR
    }
    if (has("note", "notes", "nota", "notas", "anotacao", "anotacoes")) {
        groups += ToolGroup.NOTES
    }
    if (has("reminder", "reminders", "lembrete", "lembretes", "lembrar", "lembre", "lembra")) {
        groups += ToolGroup.REMINDERS
    }
    if (has("alarm", "alarms", "alarme", "alarmes", "timer", "cronometro", "despertador")) {
        groups += ToolGroup.ALARMS
    }
    if (has(
            "theme", "tema", "escuro", "anuncio", "anuncios", "pin", "fixar",
            "ocultar", "esconder", "rename", "renomear", "hide"
        )
    ) {
        groups += ToolGroup.LAUNCHER
    }
    if (has(
            "music", "musica", "play", "pause", "pausar", "tocar",
            "notificacao", "notificacoes", "notification", "volume"
        )
    ) {
        groups += ToolGroup.MEDIA
    }
    if (has(
            "message", "mensagem", "mensagens", "whatsapp", "sms", "call", "ligar",
            "telefone", "contato", "contatos", "contact", "navigate", "navegar",
            "maps", "youtube", "site", "url", "search", "buscar", "pesquisar", "pesquisa"
        )
    ) {
        groups += ToolGroup.APPS
    }
    if (screenEnabled && SCREEN_WORDS.any { padded.contains(" " + it + " ") }) {
        groups += ToolGroup.SCREEN
    }
    return groups
}
