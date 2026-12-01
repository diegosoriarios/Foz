package com.example.foz

import com.example.foz.ai.ToolGroup
import com.example.foz.ai.selectToolGroups
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSelectionTest {

    @Test
    fun `plain greeting offers only core tools`() {
        assertEquals(
            setOf(ToolGroup.CORE),
            selectToolGroups("oi, tudo bem?", screenEnabled = false)
        )
    }

    @Test
    fun `calendar words add the calendar group`() {
        assertTrue(selectToolGroups("que eventos tenho amanhã?", false).contains(ToolGroup.CALENDAR))
        assertTrue(selectToolGroups("minha agenda de hoje", false).contains(ToolGroup.CALENDAR))
    }

    @Test
    fun `screen group requires the setting`() {
        assertFalse(
            selectToolGroups("toque no botão enviar", screenEnabled = false)
                .contains(ToolGroup.SCREEN)
        )
        assertTrue(
            selectToolGroups("toque no botão enviar", screenEnabled = true)
                .contains(ToolGroup.SCREEN)
        )
    }

    @Test
    fun `message words add the apps group`() {
        assertTrue(
            selectToolGroups("manda uma mensagem no whatsapp", false).contains(ToolGroup.APPS)
        )
        assertTrue(selectToolGroups("me lembre de ligar", false).contains(ToolGroup.REMINDERS))
        assertTrue(selectToolGroups("cria uma nota", false).contains(ToolGroup.NOTES))
    }
}
