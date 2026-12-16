package io.github.hero476.astrbot.core.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretRedactorTest {
    @Test
    fun redactsTokensAndPasswords() {
        assertEquals("Authorization: ***", SecretRedactor.redact("Authorization: Bearer abcdef123456"))
        assertEquals("Bearer ***", SecretRedactor.redact("Bearer abcdef123456"))
        assertEquals("password=***", SecretRedactor.redact("password=hunter2"))
        assertEquals("api_key: ***", SecretRedactor.redact("api_key: sk-123456"))
        assertFalse(SecretRedactor.redact("token=supersecret").contains("supersecret"))
    }

    @Test
    fun leavesOrdinaryOutputAlone() {
        val line = "Linux localhost 5.15 aarch64 GNU/Linux"
        assertEquals(line, SecretRedactor.redact(line))
        assertTrue(SecretRedactor.redact("PHASE0_PROOT_READY").contains("PHASE0_PROOT_READY"))
    }

    @Test
    fun logStoreKeepsBoundedLines() {
        val store = LogStore(capacity = 3, clock = { 42L })
        store.appendBlock("proot", "a\nb\nc\nd")
        val lines = store.lines.value
        assertEquals(3, lines.size)
        assertEquals("b", lines.first().text)
        assertEquals("d", lines.last().text)
        assertEquals(4L, lines.last().seq)
        store.clear()
        assertTrue(store.lines.value.isEmpty())
    }
}
