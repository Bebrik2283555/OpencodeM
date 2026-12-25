package com.opencode

import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Central diagnostic logger writing both to Android logcat (tag `OpencodeM`) and a rotating
 * `files/app.log` timeline shared with the JS phone plugin (`MARGY_APP_LOG`).
 */
object AppLog {
    private const val TAG = "OpencodeM"
    private const val MAX_BYTES = 2L * 1024 * 1024

    private val fmt = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
    private val startMs = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AppLog").apply { isDaemon = true }
    }
    private val initialized = AtomicBoolean(false)
    private val crashHooked = AtomicBoolean(false)

    @Volatile private var logFile: File? = null
    @Volatile private var prevFile: File? = null

    fun init(context: Context) {
        initDir(context.filesDir)
        if (!crashHooked.getAndSet(true)) {
            val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                e("CRASH", "Uncaught exception on thread '${thread.name}'", throwable)
                flush()
                prevHandler?.uncaughtException(thread, throwable)
            }
        }
        if (!initialized.getAndSet(true)) {
            val pid = runCatching { Process.myPid() }.getOrDefault(0)
            i("LOG", "AppLog started: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), sdk=${Build.VERSION.SDK_INT}, model=${Build.MODEL}, pid=$pid, file=${logFile?.absolutePath}")
        }
    }

    internal fun initDir(dir: File) {
        runCatching { dir.mkdirs() }
        logFile = File(dir, "app.log")
        prevFile = File(dir, "app.log.prev")
    }

    internal fun resetForTest() {
        flush()
        logFile = null
        prevFile = null
        initialized.set(false)
    }

    fun filePath(): String? = logFile?.absolutePath

    fun d(cat: String, msg: String, err: Throwable? = null) = write('D', Log.DEBUG, cat, msg, err)
    fun i(cat: String, msg: String, err: Throwable? = null) = write('I', Log.INFO, cat, msg, err)
    fun w(cat: String, msg: String, err: Throwable? = null) = write('W', Log.WARN, cat, msg, err)
    fun e(cat: String, msg: String, err: Throwable? = null) = write('E', Log.ERROR, cat, msg, err)

    private fun write(level: Char, priority: Int, cat: String, msg: String, err: Throwable?) {
        val ts = fmt.format(Instant.now())
        val up = runCatching { SystemClock.elapsedRealtime() - startMs }.getOrDefault(0L)
        val thread = Thread.currentThread().name
        val trace = err?.let { "\n" + it.stackTraceToString().trimEnd() } ?: ""
        runCatching { Log.println(priority, TAG, "[$cat] $msg$trace") }
        val target = logFile ?: return
        val line = "$ts [+${up}ms] $level/$cat [$thread] $msg$trace\n"
        runCatching {
            executor.execute { appendLine(target, line) }
        }
    }

    private fun appendLine(target: File, line: String) {
        runCatching {
            if (target.exists() && target.length() > MAX_BYTES) {
                val prev = prevFile
                if (prev != null) {
                    prev.delete()
                    target.renameTo(prev)
                } else {
                    target.writeText("")
                }
            }
            target.parentFile?.mkdirs()
            FileOutputStream(target, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
        }
    }

    fun flush() {
        runCatching { executor.submit { }.get(1, TimeUnit.SECONDS) }
    }

    fun readTail(maxBytes: Int = 96_000): String {
        flush()
        val cur = logFile ?: return ""
        val prev = prevFile
        val curLen = if (cur.exists()) cur.length() else 0L
        val chunks = mutableListOf<String>()
        if (curLen < maxBytes && prev != null && prev.exists() && prev.length() > 0L) {
            val need = (maxBytes - curLen).toInt().coerceAtLeast(0)
            if (need > 0) {
                val prevText = tailUtf8(prev, need)
                if (prevText.isNotEmpty()) chunks += prevText
            }
        }
        if (curLen > 0L) {
            val curText = tailUtf8(cur, maxBytes)
            if (curText.isNotEmpty()) chunks += curText
        }
        return chunks.joinToString("\n")
    }

    fun clear() {
        runCatching {
            executor.submit {
                logFile?.delete()
                prevFile?.delete()
            }.get(1, TimeUnit.SECONDS)
        }
        i("LOG", "Diagnostic log cleared")
    }

    private fun tailUtf8(file: File, maxBytes: Int): String = runCatching {
        RandomAccessFile(file, "r").use { f ->
            val len = f.length()
            if (len <= 0L) return@use ""
            val size = minOf(len, maxBytes.toLong()).toInt()
            val truncated = len > size
            f.seek(len - size)
            val bytes = ByteArray(size)
            f.readFully(bytes)
            val text = bytes.toString(Charsets.UTF_8)
            if (truncated) text.substringAfter('\n', text) else text
        }
    }.getOrDefault("")
}
