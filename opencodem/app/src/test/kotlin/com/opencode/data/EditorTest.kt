package com.opencode.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class EditorTest {
    @Test
    fun editorTracksDirectoryAndFileState() {
        val root = File("/tmp/project")
        val editor = Editor(root)

        assertEquals(root, editor.directory)
        assertNull(editor.file)
        assertEquals("", editor.text)
        assertEquals("", editor.original)

        val target = File(root, "main.kt")
        editor.file = target
        editor.text = "fun main() {}"
        editor.original = "fun main() {}"

        assertEquals(target, editor.file)
        assertEquals("fun main() {}", editor.text)
        assertEquals("fun main() {}", editor.original)
    }
}
