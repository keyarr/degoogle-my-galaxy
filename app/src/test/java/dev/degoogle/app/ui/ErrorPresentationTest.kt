package dev.degoogle.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ErrorPresentationTest {

    @Test
    fun `error com detalhe separado preserva ambos`() {
        val (headline, detail) = resolveErrorPresentation("Operation failed", "exit 7: permission denied")
        assertEquals("Operation failed", headline)
        assertEquals("exit 7: permission denied", detail)
    }

    @Test
    fun `error com quebra de linha usa o texto inline como detalhe`() {
        val (headline, detail) = resolveErrorPresentation("Operation failed\nCommand failed (exit 3).", null)
        assertEquals("Operation failed", headline)
        assertEquals("Command failed (exit 3).", detail)
    }

    @Test
    fun `detalhe em branco cai para o texto inline`() {
        val (headline, detail) = resolveErrorPresentation("Operation failed\ninline detail", "  ")
        assertEquals("Operation failed", headline)
        assertEquals("inline detail", detail)
    }

    @Test
    fun `detalhe igual ao titulo e removido`() {
        val (headline, detail) = resolveErrorPresentation("Operation failed", " Operation failed ")
        assertEquals("Operation failed", headline)
        assertNull(detail)
    }
}
