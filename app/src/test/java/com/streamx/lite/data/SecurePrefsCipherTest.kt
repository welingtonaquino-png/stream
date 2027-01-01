package com.streamx.lite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurePrefsCipherTest {

    @Test
    fun `hashPin produces deterministic 64-char hex digest and never equals plaintext`() {
        val h1 = SecurePrefsCipher.hashPin("1234")
        val h2 = SecurePrefsCipher.hashPin(" 1234 ")
        val h3 = SecurePrefsCipher.hashPin("0000")

        assertEquals(64, h1.length)
        assertTrue(h1.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(h1, h2)
        assertNotEquals(h1, h3)
        assertNotEquals("1234", h1)
    }

    @Test
    fun `hashPin returns empty string for blank input`() {
        assertEquals("", SecurePrefsCipher.hashPin(""))
        assertEquals("", SecurePrefsCipher.hashPin("   "))
    }
}
