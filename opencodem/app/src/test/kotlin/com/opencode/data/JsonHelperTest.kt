package com.opencode.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JsonHelperTest {
    @Test
    fun jsonOfBuildsExpectedObject() {
        val obj = jsonOf(
            "name" to "test",
            "count" to 42,
            "active" to true,
            "missing" to null
        )
        assertEquals("test", obj.getString("name"))
        assertEquals(42, obj.getInt("count"))
        assertEquals(true, obj.getBoolean("active"))
        assertNull(obj.opt("missing"))
    }

    @Test
    fun strReturnsStringOrNull() {
        val obj = JSONObject("""{"empty":"","present":"hello"}""")
        assertEquals("hello", obj.str("present"))
        assertNull(obj.str("empty"))
        assertNull(obj.str("nonexistent"))
    }

    @Test
    fun stringsExtensionExtractsList() {
        val arr = JSONArray("""["a", "b", "c"]""")
        assertEquals(listOf("a", "b", "c"), arr.strings())

        val nullArr: JSONArray? = null
        assertEquals(emptyList<String>(), nullArr.strings())
    }

    @Test
    fun objectsExtensionExtractsJsonObjects() {
        val arr = JSONArray("""[{"id":1}, {"id":2}]""")
        val list = arr.objects()
        assertEquals(2, list.size)
        assertEquals(1, list[0].getInt("id"))
        assertEquals(2, list[1].getInt("id"))

        val nullArr: JSONArray? = null
        assertEquals(emptyList<JSONObject>(), nullArr.objects())
    }
}
