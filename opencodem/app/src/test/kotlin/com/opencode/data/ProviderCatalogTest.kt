package com.opencode.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProviderCatalogTest {
    private val old = Model("old", "test", "Old", emptyList(), false, 128, null, null, 0)
    private val available = setOf("test")

    @Test fun fullCatalogDropsStaleModelsEvenWhenIntegrationStillExists() {
        assertTrue(catalogModels(listOf(old), emptyList(), null, JSONObject(), available, emptySet()).isEmpty())
        assertTrue(catalogModels(listOf(old), null, old, JSONObject(), emptySet(), emptySet()).isEmpty())
    }

    @Test fun customModelsFollowEditsEvenWhenDefaultAndCacheAreStale() {
        val config = JSONObject("""{"test":{"package":"@opencode/ai/providers/openai-compatible",
            "models":{"new":{"name":"Новая","limit":{"context":4096},"capabilities":{"input":["text","image"]}}}}}""")
        val only = catalogModels(listOf(old), listOf(old), old, config, available, emptySet()).single()
        assertEquals("test/new", only.ref)
        assertEquals("Новая", only.name)
        assertEquals(4096L, only.context)
        assertTrue(only.images)
    }

    @Test fun disabledModelsRemainEditableAfterProviderToggle() {
        val config = JSONObject("""{"test":{"models":{"old":{"disabled":true}}}}""")
        val off = catalogModels(listOf(old), emptyList(), null, config, available, available)
        assertFalse(off.single().enabled)
        assertFalse(catalogModels(off, null, old, config, available, emptySet()).single().enabled)
        assertTrue(catalogModels(off, listOf(old), null, JSONObject(), available, emptySet()).single().enabled)
    }

    @Test fun renameAndDeleteOnlyAffectMatchingProviderReferences() {
        val config = JSONObject("""{"providers":{"test":{}},"model":"test/old",
            "agents":{"a":{"model":{"providerID":"test","model":"old"}}},
            "policies":[{"action":"provider.use","resource":"test","effect":"deny"},
                        {"action":"other","resource":"test","effect":"deny"}]}""")
        config.removeProviderReferences("test", "moved")
        assertEquals("moved/old", config.str("model"))
        assertEquals(setOf("moved"), config.disabledProviderIds())
        config.removeProviderReferences("moved")
        assertFalse(config.has("model"))
        assertFalse(config.getJSONObject("agents").getJSONObject("a").has("model"))
        assertEquals("other", config.getJSONArray("policies").objects().single().str("action"))
    }

    @Test fun invalidSkillFolderCannotReplaceParent() {
        val root = java.io.File("skills")
        for (name in listOf("", ".", "..", "../other")) {
            assertThrows(IllegalArgumentException::class.java) { skillFolder(root, name) }
        }
    }
}
