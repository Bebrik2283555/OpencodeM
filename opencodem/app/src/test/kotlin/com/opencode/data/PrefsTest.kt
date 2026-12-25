package com.opencode.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefsTest {
    @Test fun launcherPolicyCoversColdAndWarmStarts() {
        val last = Prefs(lastSession = "saved")
        assertEquals("saved", last.launcherChat())
        assertEquals("active", last.launcherChat("active"))
        val fresh = last.copy(startupChat = "new")
        assertNull(fresh.launcherChat())
        assertNull(fresh.launcherChat("active"))
    }

    @Test
    fun defaultPrefsHaveExpectedValues() {
        val p = Prefs()
        assertNull(p.model)
        assertTrue(p.favourites.isEmpty())
        assertTrue(p.recent.isEmpty())
        assertTrue(p.variants.isEmpty())
        assertEquals("system", p.theme)
        assertEquals("auto", p.language)
        assertEquals("", p.folder)
        assertTrue(p.linux)
        assertEquals("auto", p.runtime)
        assertEquals(16384, p.localContext)
        assertFalse(p.localTools)
        assertEquals("build", p.agent)
        assertNull(p.lastSession)
        assertFalse(p.phoneControl)
        assertFalse(p.alpineRoot)
        assertEquals("default", p.permissionMode)
        assertTrue(p.modelOrder.isEmpty())
        assertTrue(p.projects.isEmpty())
        assertEquals("last", p.startupChat)
    }

    @Test
    fun roundTripKeepsAllFieldsIncludingStartupChat() {
        val original = Prefs(
            model = "openai/gpt-4o",
            favourites = listOf("m1", "m2"),
            recent = listOf("m3"),
            variants = mapOf("m1" to "high"),
            theme = "dark",
            language = "ru",
            folder = "/sdcard/test",
            linux = false,
            runtime = "alpine",
            localContext = 32768,
            localTools = true,
            agent = "plan",
            lastSession = "sess-123",
            phoneControl = true,
            alpineRoot = true,
            permissionMode = "turbo",
            modelOrder = mapOf("prov1" to listOf("m1", "m2")),
            projects = listOf("/sdcard/p1"),
            startupChat = "new",
        )

        val json = original.json()
        val restored = Prefs.from(json)

        assertEquals(original.model, restored.model)
        assertEquals(original.favourites, restored.favourites)
        assertEquals(original.recent, restored.recent)
        assertEquals(original.variants, restored.variants)
        assertEquals(original.theme, restored.theme)
        assertEquals(original.language, restored.language)
        assertEquals(original.folder, restored.folder)
        assertEquals(original.linux, restored.linux)
        assertEquals(original.runtime, restored.runtime)
        assertEquals(original.localContext, restored.localContext)
        assertEquals(original.localTools, restored.localTools)
        assertEquals(original.agent, restored.agent)
        assertEquals(original.lastSession, restored.lastSession)
        assertEquals(original.phoneControl, restored.phoneControl)
        assertEquals(original.alpineRoot, restored.alpineRoot)
        assertEquals(original.permissionMode, restored.permissionMode)
        assertEquals(original.modelOrder, restored.modelOrder)
        assertEquals(original.projects, restored.projects)
        assertEquals("new", restored.startupChat)
    }

    @Test
    fun invalidStartupChatFallsBackToLast() {
        val o = JSONObject("""{"startupChat":"invalid_value"}""")
        val p = Prefs.from(o)
        assertEquals("last", p.startupChat)
    }

    @Test
    fun validStartupChatValuesAreAccepted() {
        val pNew = Prefs.from(JSONObject("""{"startupChat":"new"}"""))
        assertEquals("new", pNew.startupChat)

        val pLast = Prefs.from(JSONObject("""{"startupChat":"last"}"""))
        assertEquals("last", pLast.startupChat)
    }
}
