package com.opencode.engine

import com.opencode.AppLog
import com.opencode.data.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.coroutineContext

class ApiError(val code: Int, message: String) : Exception(message)

/** opencode's HTTP API, as its own desktop app uses it. */
class Api(private val engine: Engine) {
    private fun open(path: String): HttpURLConnection {
        val c = URL("http://127.0.0.1:${engine.port}$path").openConnection() as HttpURLConnection
        c.connectTimeout = 5_000
        c.readTimeout = 120_000
        c.setRequestProperty("Authorization", engine.auth())
        return c
    }

    suspend fun call(method: String, path: String, body: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val c = open(path)
        try {
            // Android's HttpURLConnection is OkHttp underneath and takes PATCH, unlike the JDK's.
            c.requestMethod = method
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            val ms = System.currentTimeMillis() - t0
            if (code !in 200..299) {
                val o = runCatching { JSONObject(text) }.getOrNull()
                val msg = o?.str("message") ?: o?.optJSONObject("error")?.str("message") ?: text.take(400).ifEmpty { "HTTP $code" }
                AppLog.w("API", "$method $path -> HTTP $code (${ms}ms): $msg")
                throw ApiError(code, msg)
            }
            if (method != "GET" || ms >= 1000) {
                AppLog.d("API", "$method $path -> $code (${ms}ms, ${text.length}B)")
            }
            if (text.isBlank()) JSONObject() else runCatching { JSONObject(text) }.getOrElse { JSONObject().put("text", text) }
        } catch (e: ApiError) {
            throw e
        } catch (e: Exception) {
            AppLog.e("API", "$method $path exception (${System.currentTimeMillis() - t0}ms)", e)
            throw e
        } finally {
            c.disconnect()
        }
    }

    suspend fun get(path: String): JSONObject {
        val port = engine.port
        repeat(3) { attempt ->
            try { return call("GET", path) }
            catch (e: Exception) {
                coroutineContext.ensureActive()
                val transient = e is java.io.IOException ||
                    (e is ApiError && e.message?.contains("plugins did not finish activating", ignoreCase = true) == true)
                if (!transient || attempt == 2 || port != engine.port || !engine.running) throw e
                kotlinx.coroutines.delay(350L * (attempt + 1))
            }
        }
        error("Unreachable")
    }
    suspend fun post(path: String, body: JSONObject = JSONObject()) = call("POST", path, body)
    suspend fun delete(path: String) = call("DELETE", path)

    /** Every event opencode sends, until the coroutine is cancelled or the stream breaks. */
    suspend fun events(on: (JSONObject) -> Unit) = withContext(Dispatchers.IO) {
        val c = open("/api/event")
        c.readTimeout = 0
        c.setRequestProperty("Accept", "text/event-stream")
        val hook = coroutineContext.job.invokeOnCompletion { runCatching { c.disconnect() } }
        try {
            if (c.responseCode != 200) throw ApiError(c.responseCode, "events: HTTP ${c.responseCode}")
            AppLog.i("SSE", "Connected /api/event")
            val data = StringBuilder()
            c.inputStream.bufferedReader().use { r ->
                while (true) {
                    coroutineContext.ensureActive()
                    val line = r.readLine() ?: break
                    when {
                        line.isEmpty() -> {
                            if (data.isNotEmpty()) runCatching { JSONObject(data.toString()) }
                                .onFailure { AppLog.w("SSE", "Invalid event JSON: ${data.take(200)}") }
                                .getOrNull()?.let(on)
                            data.clear()
                        }
                        line.startsWith("data:") -> data.append(line.substring(5).trimStart())
                    }
                }
            }
            AppLog.w("SSE", "/api/event stream ended (EOF)")
        } finally {
            hook.dispose()
            c.disconnect()
        }
    }

    companion object {
        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}
