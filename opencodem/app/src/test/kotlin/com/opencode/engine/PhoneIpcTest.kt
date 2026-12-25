package com.opencode.engine

import java.io.ByteArrayInputStream
import java.io.EOFException
import org.junit.Assert.*
import org.junit.Test

class PhoneIpcTest {
    private val body = """{"action":"text","text":"Привет, ёж 🦔\n世界"}"""
    private fun request(size: Int = body.toByteArray().size) = ByteArrayInputStream(
        ("POST /accessibility/action HTTP/1.1\r\nAuthorization: Bearer key\r\n" +
            "X-Phone-Session: chat\r\ncontent-length: $size\r\n\r\n$body").toByteArray()
    )

    @Test fun unicodeMessageReadsExactlyTheDeclaredBytes() {
        val input = request()
        val guarded = object : java.io.InputStream() {
            override fun read(): Int = input.read().also { check(it >= 0) { "Read past HTTP body" } }
            override fun read(b: ByteArray, off: Int, len: Int) = input.read(b, off, minOf(len, 3))
                .also { check(it >= 0) { "Waited for more bytes after the request" } }
        }
        assertEquals(PhoneRequest("/accessibility/action", "chat", body), readPhoneRequest(guarded, "key"))
    }

    @Test fun malformedOrUnauthorizedRequestsAreRejected() {
        assertThrows(SecurityException::class.java) { readPhoneRequest(request(), "wrong") }
        assertThrows(EOFException::class.java) { readPhoneRequest(request(400), "key") }
        assertThrows(IllegalArgumentException::class.java) { readPhoneRequest(request(Int.MAX_VALUE), "key") }
    }

    @Test fun insertReplacesSelectionOrUsesCaret() {
        assertEquals("А🦔Б" to 3, insertText("АБ", 1, 1, "🦔"))
        assertEquals("Привет!" to 6, insertText("Hello!", 5, 0, "Привет"))
        assertEquals("ёж" to 2, insertText("ё", -1, -1, "ж"))
    }

    @Test fun deleteUsesSelectionAndPreservesEmoji() {
        assertEquals("аб" to 1, deleteText("а🦔б", 3, 3, false))
        assertEquals("аб" to 1, deleteText("а🦔б", 1, 1, true))
        assertEquals("аб" to 1, deleteText("а123б", 4, 1, false))
        assertEquals("аб" to 0, deleteText("аб", 0, 0, false))
    }

    @Test fun persistentControlKeepsItsOwnerBetweenActions() {
        val c = PhoneControl()
        assertTrue(c.start("one", true))
        assertFalse(c.start("two", false))
        repeat(2) {
            assertTrue(c.start("one", false))
            assertFalse(c.start("one", false))
            assertFalse(c.complete("two"))
            assertTrue(c.complete("one"))
            assertEquals(60_000L, c.timeoutMs)
        }
        c.clear()
        assertFalse(c.complete("one"))
        assertTrue(c.start("two", false))
        assertTrue(c.complete("two"))
        assertEquals(3500L, c.timeoutMs)
    }
}
