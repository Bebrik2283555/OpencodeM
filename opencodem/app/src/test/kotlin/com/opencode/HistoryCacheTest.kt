package com.opencode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class HistoryCacheTest {
    @Test fun prefetchAndOpenShareRequest() = runBlocking {
        val cache = HistoryCache<Int>(this)
        var count = 0
        val a = async { cache.read("a", { ++count }, { true }) }
        val b = async { cache.read("a", { ++count }, { true }) }
        assertEquals(1, a.await())
        assertEquals(1, b.await())
        assertEquals(1, count)
    }

    @Test fun invalidatedResponseCannotReplaceNewHistory() = runBlocking {
        val cache = HistoryCache<Int>(this)
        val gate = CompletableDeferred<Int>()
        val old = async { cache.read("a", { gate.await() }, { true }) }
        yield()
        cache.invalidate("a")
        cache.read("a", { 2 }, { true })
        gate.complete(1)
        assertNull(old.await())
        assertEquals(2, cache["a"])
    }

    @Test fun evictsLeastRecentlyViewedAndSkipsBusyChats() = runBlocking {
        val cache = HistoryCache<Int>(this, 2)
        for (id in listOf("a", "b")) cache.read(id, { 1 }, { true })
        assertEquals(1, cache["a"])
        cache.read("c", { 3 }, { true })
        cache.read("d", { 4 }, { false })
        assertNull(cache["b"])
        assertNull(cache["d"])
        assertEquals(1, cache["a"])
        cache.clear()
        assertNull(cache["a"])
    }
}
