package com.opencode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** Main-thread only. Navigation and prefetch share one request per session.
 * Invalidated requests cannot publish their result, even after a second open. */
internal class HistoryCache<T : Any>(private val scope: CoroutineScope, private val capacity: Int = 6) {
    private val recent = LinkedHashMap<String, T>(capacity, 0.75f, true)
    private val pending = mutableMapOf<String, Deferred<Result<T>>>()

    operator fun get(id: String) = recent[id]

    fun invalidate(id: String) {
        recent.remove(id)
        pending.remove(id)?.cancel()
    }

    fun clear() {
        recent.clear()
        val jobs = pending.values.toList()
        pending.clear()
        jobs.forEach { it.cancel() }
    }

    suspend fun read(id: String, fetch: suspend () -> T, retain: () -> Boolean): T? {
        val job = pending[id] ?: scope.async(start = CoroutineStart.LAZY) {
            runCatching { fetch() }
        }.also { pending[id] = it }
        val result = try {
            job.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (pending[id] !== job) return null
            throw e
        }
        if (pending[id] !== job) return recent[id]
        pending.remove(id)
        val value = result.getOrThrow()
        recent.remove(id)
        if (retain()) {
            recent[id] = value
            if (recent.size > capacity) recent.remove(recent.keys.first())
        }
        return value
    }
}
