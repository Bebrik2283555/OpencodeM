package com.opencode.engine

import com.opencode.Lang
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalFailureTest {
    @Test
    fun detectsInvalidTensorType() {
        val orig = Lang.mode
        try {
            Lang.mode = "en"
            val msg = localFailure("error: unknown tensor type 143")
            assertEquals("This engine does not support the tensor format.", msg)
        } finally {
            Lang.mode = orig
        }
    }

    @Test
    fun detectsOutOfMemory() {
        val orig = Lang.mode
        try {
            Lang.mode = "en"
            val msg = localFailure("llama_model_load: failed to allocate buffer for tensor")
            assertEquals("Not enough memory. Reduce the context or choose a smaller model.", msg)
        } finally {
            Lang.mode = orig
        }
    }

    @Test
    fun detectsModelLoadFailure() {
        val orig = Lang.mode
        try {
            Lang.mode = "en"
            val msg = localFailure("error loading model weights from file")
            assertEquals("Could not load the model. See llama.log below.", msg)
        } finally {
            Lang.mode = orig
        }
    }

    @Test
    fun returnsNullOnNormalLog() {
        assertNull(localFailure("main: model loaded successfully"))
    }
}
