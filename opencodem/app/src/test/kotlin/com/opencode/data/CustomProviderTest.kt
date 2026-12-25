package com.opencode.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomProviderTest {
    @Test
    fun customModelConfigDefaultsAreCorrect() {
        val cfg = CustomModelConfig(id = "gpt-4o-mini", name = "GPT-4o Mini")
        assertEquals("gpt-4o-mini", cfg.id)
        assertEquals("GPT-4o Mini", cfg.name)
        assertEquals(131072L, cfg.context)
        assertEquals(8192L, cfg.output)
        assertFalse(cfg.images)
    }

    @Test
    fun customModelConfigWithVisionAndCustomLimits() {
        val cfg = CustomModelConfig(
            id = "claude-3-5-sonnet",
            name = "Claude 3.5 Sonnet",
            context = 200000L,
            output = 16384L,
            images = true
        )
        assertEquals("claude-3-5-sonnet", cfg.id)
        assertEquals("Claude 3.5 Sonnet", cfg.name)
        assertEquals(200000L, cfg.context)
        assertEquals(16384L, cfg.output)
        assertTrue(cfg.images)
    }

    @Test
    fun customProviderDataHoldsModels() {
        val models = listOf(
            CustomModelConfig("m1", "Model 1", 64000L, 4096L, false),
            CustomModelConfig("m2", "Model 2", 128000L, 8192L, true)
        )
        val prov = CustomProviderData(
            id = "custom-openai",
            name = "My Custom OpenAI",
            baseURL = "https://api.custom.com/v1",
            apiKey = "sk-secret123",
            models = models
        )
        assertEquals("custom-openai", prov.id)
        assertEquals("My Custom OpenAI", prov.name)
        assertEquals("https://api.custom.com/v1", prov.baseURL)
        assertEquals("sk-secret123", prov.apiKey)
        assertEquals(2, prov.models.size)
        assertEquals("m1", prov.models[0].id)
        assertFalse(prov.models[0].images)
        assertEquals("m2", prov.models[1].id)
        assertTrue(prov.models[1].images)
    }

    @Test
    fun parsingCustomProviderFromOpencodeJson() {
        val json = JSONObject("""
        {
          "name": "Local LLM",
          "package": "@opencode/ai/providers/openai-compatible",
          "settings": {
            "baseURL": "http://127.0.0.1:1234/v1",
            "apiKey": "local-key"
          },
          "models": {
            "llama-3.3-70b": {
              "name": "Llama 3.3 70B",
              "limit": { "context": 131072, "output": 8192 },
              "capabilities": { "tools": true, "input": ["text", "image"], "output": ["text"] }
            },
            "qwen-2.5-coder": {
              "name": "Qwen 2.5 Coder",
              "limit": { "context": 65536, "output": 4096 },
              "capabilities": { "tools": true, "input": ["text"], "output": ["text"] }
            }
          }
        }
        """)

        val name = json.optString("name")
        val baseURL = json.optJSONObject("settings")?.optString("baseURL") ?: ""
        val apiKey = json.optJSONObject("settings")?.optString("apiKey") ?: ""
        val modelsObj = json.optJSONObject("models")!!

        val modelsList = mutableListOf<CustomModelConfig>()
        for (key in modelsObj.keys()) {
            val m = modelsObj.getJSONObject(key)
            val mName = m.optString("name", key)
            val mContext = m.optJSONObject("limit")?.optLong("context") ?: 131072L
            val mOutput = m.optJSONObject("limit")?.optLong("output") ?: 8192L
            val mImages = "image" in m.optJSONObject("capabilities")?.optJSONArray("input").strings()
            modelsList.add(CustomModelConfig(key, mName, mContext, mOutput, mImages))
        }

        assertEquals("Local LLM", name)
        assertEquals("http://127.0.0.1:1234/v1", baseURL)
        assertEquals("local-key", apiKey)
        assertEquals(2, modelsList.size)

        val llama = modelsList.first { it.id == "llama-3.3-70b" }
        assertEquals("Llama 3.3 70B", llama.name)
        assertEquals(131072L, llama.context)
        assertEquals(8192L, llama.output)
        assertTrue(llama.images)

        val qwen = modelsList.first { it.id == "qwen-2.5-coder" }
        assertEquals("Qwen 2.5 Coder", qwen.name)
        assertEquals(65536L, qwen.context)
        assertEquals(4096L, qwen.output)
        assertFalse(qwen.images)
    }

    @Test
    fun removingCustomProviderRemovesFromProvidersAndPolicies() {
        val config = JSONObject("""
        {
          "providers": {
            "my-custom": { "package": "@opencode/ai/providers/openai-compatible" },
            "anthropic": {}
          },
          "policies": [
            { "action": "provider.use", "resource": "my-custom", "effect": "deny" },
            { "action": "provider.use", "resource": "anthropic", "effect": "deny" }
          ]
        }
        """)

        val id = "my-custom"
        config.optJSONObject("providers")?.remove(id)
        config.optJSONArray("policies")?.let { pols ->
            for (i in pols.length() - 1 downTo 0) {
                val p = pols.optJSONObject(i)
                if (p?.optString("resource") == id) pols.remove(i)
            }
        }

        assertFalse(config.getJSONObject("providers").has("my-custom"))
        assertTrue(config.getJSONObject("providers").has("anthropic"))
        val pols = config.getJSONArray("policies")
        assertEquals(1, pols.length())
        assertEquals("anthropic", pols.getJSONObject(0).getString("resource"))
    }
}
