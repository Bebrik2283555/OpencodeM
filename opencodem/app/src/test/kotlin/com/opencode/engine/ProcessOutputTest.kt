package com.opencode.engine

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProcessOutputTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun tailOfReadsEndOfFile() {
        val f = temp.newFile("test.log")
        f.writeText("Line 1\nLine 2\nLine 3\n")
        val tail = tailOf(f, 14)
        assertEquals("Line 2\nLine 3\n", tail)
    }

    @Test
    fun tailOfReadsEntireShortFile() {
        val f = temp.newFile("short.log")
        f.writeText("Short")
        val tail = tailOf(f, 100)
        assertEquals("Short", tail)
    }

    @Test
    fun tailOfMissingFileReturnsEmptyString() {
        val f = File(temp.root, "nonexistent.log")
        val tail = tailOf(f, 50)
        assertEquals("", tail)
    }
}
