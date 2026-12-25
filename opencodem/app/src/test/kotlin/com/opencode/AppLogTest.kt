package com.opencode

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppLogTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        AppLog.resetForTest()
    }

    @Test
    fun writesFormatsAndClearsDiagnosticLog() {
        AppLog.initDir(tmp.root)
        AppLog.i("UI", "opened screen=chat")
        AppLog.w("PHONE", "Cyrillic fallback test: Привет")
        AppLog.e("ERR", "boom", IllegalStateException("bad state"))

        val text = AppLog.readTail()
        assertTrue(text.contains("I/UI"))
        assertTrue(text.contains("opened screen=chat"))
        assertTrue(text.contains("Cyrillic fallback test: Привет"))
        assertTrue(text.contains("E/ERR"))
        assertTrue(text.contains("IllegalStateException: bad state"))

        AppLog.clear()
        val afterClear = AppLog.readTail()
        assertFalse(afterClear.contains("opened screen=chat"))
        assertTrue(afterClear.contains("Diagnostic log cleared"))
    }
}
