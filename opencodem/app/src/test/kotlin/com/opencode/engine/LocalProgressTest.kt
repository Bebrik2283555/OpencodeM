package com.opencode.engine

import com.opencode.Lang
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalProgressTest {
    @Test
    fun formatsDecodingTokens() {
        val orig = Lang.mode
        try {
            Lang.mode = "en"
            val slot = JSONObject().apply {
                put("next_token", JSONArray().put(JSONObject().put("n_decoded", 42)))
            }
            assertEquals("Generating: 42 tokens", localProgress(slot))
        } finally {
            Lang.mode = orig
        }
    }

    @Test
    fun formatsPromptReadingWithTotal() {
        val orig = Lang.mode
        try {
            Lang.mode = "en"
            val slot = JSONObject().apply {
                put("n_prompt_tokens_processed", 100)
                put("n_prompt_tokens_cache", 50)
                put("n_prompt_tokens_total", 300)
            }
            assertEquals("Reading prompt: 150 of 300 tokens", localProgress(slot))
        } finally {
            Lang.mode = orig
        }
    }

    @Test
    fun formatsPromptReadingWithoutTotal() {
        val orig = Lang.mode
        try {
            Lang.mode = "en"
            val slot = JSONObject().apply {
                put("n_prompt_tokens_processed", 80)
                put("n_prompt_tokens_cache", 20)
                put("n_prompt_tokens_total", 0)
            }
            assertEquals("Reading prompt: 100 tokens processed", localProgress(slot))
        } finally {
            Lang.mode = orig
        }
    }
}
