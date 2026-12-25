package com.opencode.engine

import java.io.DataInputStream
import java.io.InputStream

internal data class PhoneRequest(val path: String, val session: String, val body: String)

/** HTTP counts bytes. Decoding the stream before framing the body stalls on any multibyte text. */
internal fun readPhoneRequest(input: InputStream, token: String): PhoneRequest {
    val stream = DataInputStream(input.buffered())
    var remaining = 16_384
    fun line() = buildString {
        while (true) {
            require(--remaining >= 0)
            val ch = stream.readUnsignedByte()
            if (ch == 10) break
            if (ch != 13) append(ch.toChar())
        }
    }
    val path = line().split(' ').getOrNull(1) ?: error("Missing path")
    var length = 0
    var session = ""
    var authorization = ""
    while (true) {
        val header = line()
        if (header.isEmpty()) break
        val value = header.substringAfter(':').trim()
        when (header.substringBefore(':').lowercase()) {
            "content-length" -> length = value.toInt()
            "authorization" -> authorization = value
            "x-phone-session" -> session = value
            "transfer-encoding" -> error("Chunked requests are not supported")
        }
    }
    if (token.isEmpty() || authorization != "Bearer $token") throw SecurityException()
    require(length in 0..1_048_576 && session.isNotBlank() && session.length <= 256)
    val bytes = ByteArray(length)
    stream.readFully(bytes)
    return PhoneRequest(path, session, bytes.toString(Charsets.UTF_8))
}

/** Only one chat and one gesture can own the device at a time. */
internal class PhoneControl {
    var owner: String? = null
        private set
    var active = false
        private set
    private var persistent = false
    val timeoutMs get() = when {
        active || persistent -> 60_000L
        else -> 3_500L
    }

    fun start(session: String, begin: Boolean): Boolean {
        if (active || (owner != null && owner != session)) return false
        owner = session
        persistent = persistent || begin
        active = !begin
        return true
    }

    fun complete(session: String): Boolean {
        if (owner != session || !active) return false
        active = false
        return true
    }

    fun clear() {
        owner = null
        persistent = false
        active = false
    }
}

internal fun insertText(original: String, start: Int, end: Int, value: String): Pair<String, Int> {
    val selection = start in 0..original.length && end in 0..original.length
    val left = if (selection) minOf(start, end) else original.length
    val right = if (selection) maxOf(start, end) else original.length
    return original.replaceRange(left, right, value) to (left + value.length)
}

internal fun deleteText(original: String, start: Int, end: Int, forward: Boolean): Pair<String, Int> {
    if (start != end && start in 0..original.length && end in 0..original.length)
        return insertText(original, start, end, "")
    val cursor = start.takeIf { it in 0..original.length } ?: original.length
    val next = when {
        forward && cursor < original.length -> original.offsetByCodePoints(cursor, 1)
        !forward && cursor > 0 -> original.offsetByCodePoints(cursor, -1)
        else -> cursor
    }
    return insertText(original, cursor, next, "")
}
