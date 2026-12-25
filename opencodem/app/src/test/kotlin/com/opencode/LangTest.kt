package com.opencode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LangTest {
    @Test
    fun russianLanguageMode() {
        val orig = Lang.mode
        try {
            Lang.mode = "ru"
            assertTrue(Lang.ru)
            assertEquals("Привет", tr("Привет", "Hello"))
        } finally {
            Lang.mode = orig
        }
    }

    @Test
    fun englishLanguageMode() {
        val orig = Lang.mode
        try {
            Lang.mode = "en"
            assertFalse(Lang.ru)
            assertEquals("Hello", tr("Привет", "Hello"))
        } finally {
            Lang.mode = orig
        }
    }
}
