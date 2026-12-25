package com.opencode.engine

import android.content.Context
import com.opencode.AppLog
import com.opencode.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.security.SecureRandom
import java.util.Base64

/**
 * opencode itself, running inside the app as `opencode serve` on localhost.
 *
 * The binary is upstream opencode compiled onto the official Bun for Android
 * (engine/build-engine.sh). It ships as lib/arm64-v8a/libopencode.so because
 * the library folder is the one place Android lets an app execute files from.
 */
class Engine(private val context: Context) {
    private var process: Process? = null
    @Volatile var version: String? = null
        private set
    var port = 0
        private set
    val password: String = ByteArray(24).also { SecureRandom().nextBytes(it) }
        .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    val home get() = File(context.filesDir, "home")
    /** The folder opencode treats as the project: its tools read and write here. */
    val workspace get() = File(context.filesDir, "workspace")
    val config get() = File(home, ".config/opencode")
    val log get() = File(context.filesDir, "opencode.log")

    val running get() = process?.isAlive == true
    private val tmp get() = File(context.cacheDir, "tmp")
    private val runtimes get() = File(home, ".local/margy-bin")

    /** More environment for opencode and what it runs (Claude Code's paths). */
    var extraEnv: () -> Map<String, String> = { emptyMap() }
    var beforeStart: () -> Unit = {}

    /** A Linux-like home for opencode and anything it starts. */
    fun baseEnv(): Map<String, String> = mapOf(
        "HOME" to home.absolutePath,
        "XDG_CONFIG_HOME" to File(home, ".config").absolutePath,
        "XDG_DATA_HOME" to File(home, ".local/share").absolutePath,
        "XDG_STATE_HOME" to File(home, ".local/state").absolutePath,
        "XDG_CACHE_HOME" to File(home, ".cache").absolutePath,
        "TMPDIR" to tmp.absolutePath,
        "SHELL" to "/system/bin/sh",
        "PATH" to "${runtimes.absolutePath}:${context.applicationInfo.nativeLibraryDir}:${System.getenv("PATH") ?: "/system/bin"}",
        "MARGY_RUNTIME" to "${context.applicationInfo.nativeLibraryDir}/libopencode.so",
        "MARGY_SHELL" to "${context.applicationInfo.nativeLibraryDir}/libshell-runtime.so",
        "MARGY_ALPINE" to "${context.applicationInfo.nativeLibraryDir}/liblinux.so",
        "MARGY_NPX" to File(home, ".local/margy-npx.mjs").absolutePath,
        "MARGY_CHROOT" to "${context.applicationInfo.nativeLibraryDir}/liblinuxchroot.so",
        "OPENCODE_FLAGS" to "todo",
        // Android has no working inotify backend; the watcher only logs EACCES errors.
        "OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER" to "1",
    ) + (AppLog.filePath()?.let { mapOf("MARGY_APP_LOG" to it) } ?: emptyMap())

    suspend fun start(): Unit = withContext(Dispatchers.IO) {
        if (running) {
            AppLog.d("ENGINE", "Engine.start skipped: already running on port=$port")
            return@withContext
        }
        val t0 = System.currentTimeMillis()
        val bin = File(context.applicationInfo.nativeLibraryDir, "libopencode.so")
        if (!bin.exists()) error(tr("opencode отсутствует в приложении: $bin", "opencode is missing from the app: $bin"))
        port = ServerSocket(0).use { it.localPort }
        AppLog.i("ENGINE", "Engine.start port=$port overlayPort=${PhoneOverlayManager.port} workspace=${workspace.absolutePath}")
        for (d in listOf(home, workspace, tmp, config)) d.mkdirs()
        runtimes.deleteRecursively()
        runtimes.mkdirs()
        context.assets.open("npx.mjs").use { input ->
            File(home, ".local/margy-npx.mjs").outputStream().use { input.copyTo(it) }
        }
        for (name in listOf("node", "bun", "npx", "bunx", "python", "python3", "uv", "uvx", "npm", "git")) {
            // Symlinks can fail after a package/data migration; MCP then falls back, the engine must still boot.
            runCatching {
                java.nio.file.Files.createSymbolicLink(File(runtimes, name).toPath(),
                    File(context.applicationInfo.nativeLibraryDir, "libmcp-runtime.so").toPath())
            }.onFailure { AppLog.w("ENGINE", "Symlink failed for $name: ${it.message}") }
        }
        beforeStart()
        if (log.length() > 5L * 1024 * 1024) log.writeText("")
        val pb = ProcessBuilder(bin.absolutePath, "serve", "--hostname", "127.0.0.1", "--port", port.toString())
            .directory(workspace)
            .redirectErrorStream(true)
            .redirectOutput(log)
        val extra = extraEnv()
        pb.environment().putAll(baseEnv() + extra + ("OPENCODE_PASSWORD" to password))
        if (extra["MARGY_PHONE_CONTROL"] == "true") pb.environment().putAll(PhoneOverlayManager.startIpcServer())
        process = pb.start()
        try {
            // Ready once it answers; a first start sets up its database and takes a few seconds.
            val deadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < deadline) {
                if (!running) {
                    val tail = tailOf(log, 1500)
                    AppLog.e("ENGINE", "opencode exited prematurely after ${System.currentTimeMillis() - t0}ms: $tail")
                    error(tr("opencode остановился: ", "opencode stopped: ") + tail)
                }
                if (ping()) {
                    AppLog.i("ENGINE", "Engine ready on port=$port in ${System.currentTimeMillis() - t0}ms")
                    return@withContext
                }
                delay(250)
            }
            val tail = tailOf(log, 1500)
            AppLog.e("ENGINE", "Engine timed out waiting for /api/info after 60s: $tail")
            error(tr("opencode не запустился за минуту: ", "opencode didn't start in a minute: ") + tail)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // the caller gave up (restart/close): do not leave a server nobody owns
            AppLog.w("ENGINE", "Engine.start cancelled after ${System.currentTimeMillis() - t0}ms")
            process?.destroy()
            throw e
        }
    }

    private fun ping(): Boolean = runCatching {
        val c = URL("http://127.0.0.1:$port/api/info").openConnection() as HttpURLConnection
        c.connectTimeout = 500
        c.readTimeout = 2000
        c.setRequestProperty("Authorization", auth())
        try {
            if (c.responseCode != 200) false
            else {
                version = runCatching { org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optString("version").takeIf { it.isNotBlank() } }.getOrNull()
                true
            }
        } finally { c.disconnect() }
    }.getOrDefault(false)

    fun auth() = "Basic " + Base64.getEncoder().encodeToString("opencode:$password".toByteArray())

    fun stop() {
        val p = process ?: return
        AppLog.i("ENGINE", "Engine.stop port=$port alive=${p.isAlive}")
        p.destroy()
        val exited = runCatching { p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false)
        if (!exited && p.isAlive) {
            AppLog.w("ENGINE", "Engine.stop forcing kill after 2s")
            runCatching { p.destroyForcibly()?.waitFor(1, java.util.concurrent.TimeUnit.SECONDS) }
        }
        process = null
    }
}
