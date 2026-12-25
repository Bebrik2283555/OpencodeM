package com.opencode.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OcTest {
    @Test
    fun sessionFromParsesCorrectly() {
        val json = JSONObject("""
        {
            "id": "sess-42",
            "title": "Build app",
            "location": { "directory": "/sdcard/projects/app" },
            "time": { "updated": 1700000000000 },
            "model": { "providerID": "anthropic", "id": "claude-3-5-sonnet" },
            "agent": "build",
            "parentID": "parent-1"
        }
        """)

        val s = Session.from(json)
        assertEquals("sess-42", s.id)
        assertEquals("Build app", s.title)
        assertEquals("/sdcard/projects/app", s.directory)
        assertEquals(1700000000000L, s.updated)
        assertEquals("anthropic/claude-3-5-sonnet", s.model)
        assertEquals("build", s.agent)
        assertEquals("parent-1", s.parent)
    }

    @Test
    fun sessionWithoutTitleDefaultsToEmpty() {
        val s = Session.from(JSONObject("""{"id":"s1"}"""))
        assertEquals("s1", s.id)
        assertEquals("", s.title)
        assertEquals(0L, s.updated)
        assertNull(s.parent)
    }

    @Test
    fun integrationParsingWithKeysAndOAuth() {
        val json = JSONObject("""
        {
            "id": "anthropic",
            "name": "Anthropic",
            "methods": [
                { "id": "m-key", "type": "key", "label": "API Key" },
                { "id": "m-oauth", "type": "oauth", "label": "Sign in" }
            ],
            "connections": [
                { "id": "conn-1", "label": "Work" }
            ]
        }
        """)

        val i = Integration.from(json)
        assertEquals("anthropic", i.id)
        assertEquals("Anthropic", i.name)
        assertTrue(i.connected)
        assertTrue(i.key)
        assertEquals(1, i.oauth.size)
        assertEquals("m-oauth", i.oauth[0].id)
        assertFalse(i.external)
    }

    @Test
    fun askParsing() {
        val json = JSONObject("""
        {
            "id": "ask-10",
            "sessionID": "sess-1",
            "action": "root",
            "resources": ["rm -rf /tmp/foo", "ls"],
            "message": "Allow root execution?"
        }
        """)

        val ask = Ask.from(json)
        assertEquals("ask-10", ask.id)
        assertEquals("sess-1", ask.session)
        assertEquals("root", ask.action)
        assertEquals(listOf("rm -rf /tmp/foo", "ls"), ask.resources)
        assertEquals("Allow root execution?", ask.message)
    }

    @Test
    fun messageAndPartParsing() {
        val json = JSONObject("""
        {
            "id": "m-1",
            "type": "assistant",
            "tokens": { "input": 1500, "output": 300, "reasoning": 50 },
            "cost": 0.005,
            "content": [
                { "type": "text", "text": "Hello user" },
                { "type": "reasoning", "text": "thinking..." },
                { "type": "tool", "name": "phone", "state": { "status": "completed" } }
            ]
        }
        """)

        val msg = Message.from(json)
        assertNotNull(msg)
        assertEquals("m-1", msg!!.id)
        assertEquals("assistant", msg.role)
        assertEquals(1500L, msg.tokensIn)
        assertEquals(350L, msg.tokensOut)
        assertEquals(0.005, msg.cost, 0.0001)
        assertEquals(3, msg.parts.size)

        assertTrue(msg.parts[0] is Part.Text)
        assertEquals("Hello user", (msg.parts[0] as Part.Text).text)

        assertTrue(msg.parts[1] is Part.Reasoning)
        assertEquals("thinking...", (msg.parts[1] as Part.Reasoning).text)

        assertTrue(msg.parts[2] is Part.Tool)
        assertEquals("phone", (msg.parts[2] as Part.Tool).name)
        assertEquals("completed", (msg.parts[2] as Part.Tool).status)
    }
}
