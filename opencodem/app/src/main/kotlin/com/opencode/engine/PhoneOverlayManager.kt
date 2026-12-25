package com.opencode.engine

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.opencode.AppLog
import com.opencode.Brain
import com.opencode.R
import com.opencode.tr
import com.opencode.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Manages the floating safety overlay shown when the model controls the phone via the phone tool.
 * Provides visual indication, abort/cancel controls, and synchronous hiding around screenshots/input.
 */
object PhoneOverlayManager {
    var isVisible by mutableStateOf(false)
        private set
    var isTemporarilyHidden by mutableStateOf(false)
        private set
    var showConfirmCancel by mutableStateOf(false)
        private set

    private var brain: Brain? = null
    private var context: android.app.Application? = null

    var systemVisible by mutableStateOf(false)
        private set
    private val control = PhoneControl()
    @Volatile
    var port: Int = 0
        private set

    @Volatile private var serverSocket: ServerSocket? = null
    private var windowManager: WindowManager? = null
    private var overlayRoot: View? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val dismissRunnable = Runnable { dismissOverlay() }

    fun init(ctx: android.app.Application, b: Brain) {
        context = ctx
        brain = b
        AppLog.i("OVERLAY", "PhoneOverlayManager.init port=$port canDrawOverlays=${canDrawOverlays()} a11y=${OpencodeAccessibilityService.isAvailable}")
    }

    /** Bind from Engine.start on its IO dispatcher before exporting the port to the plugin. */
    @Synchronized
    fun startIpcServer(): Map<String, String> {
        serverSocket?.close()
        val token = java.util.UUID.randomUUID().toString()
        val server = ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        serverSocket = server
        port = server.localPort
        val clients = java.util.concurrent.Semaphore(8)
        thread(isDaemon = true, name = "PhoneOverlayIpc") {
            try {
                while (!server.isClosed) {
                    val client = server.accept()
                    if (!clients.tryAcquire()) { client.close(); continue }
                    thread(isDaemon = true) {
                        try { handleClient(client, server, token) } finally { clients.release() }
                    }
                }
            } catch (e: Exception) {
                if (!server.isClosed) AppLog.e("OVERLAY", "PhoneOverlayIpc server error", e)
            }
        }
        return mapOf("MARGY_PHONE_OVERLAY_PORT" to port.toString(), "MARGY_PHONE_TOKEN" to token)
    }

    @Synchronized
    fun shutdown() {
        serverSocket?.close()
        serverSocket = null
        port = 0
        dismissOverlay()
    }

    fun release() {
        shutdown()
        windowManager = null
        brain = null
        context = null
    }

    private fun runOnMainSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val task = java.util.concurrent.FutureTask<Unit> { block() }
        mainHandler.post(task)
        try { task.get(2, java.util.concurrent.TimeUnit.SECONDS) }
        finally { task.cancel(false) }
    }

    private fun handleClient(socket: Socket, server: ServerSocket, token: String) {
        val t0 = System.currentTimeMillis()
        try {
            socket.soTimeout = 5000
            val (path, session, body) = readPhoneRequest(socket.getInputStream(), token)
            var allowed = false
            runOnMainSync {
                if (server !== serverSocket || brain?.prefs?.phoneControl != true) return@runOnMainSync
                allowed = handleControl(path, session)
            }
            if (!allowed) return sendHttpResponse(socket, 409, "{\"ok\":false}")
            when {
                path.startsWith("/overlay/") -> sendHttpResponse(socket, 200, "{\"ok\":true}")
                path == "/clipboard/set" -> {
                    val json = runCatching { JSONObject(body) }.getOrNull()
                    val text = json?.optString("text")
                    if (text == null) {
                        AppLog.w("CLIP", "/clipboard/set missing text; rawLen=${body.length}")
                        sendHttpResponse(socket, 400, "{\"ok\":false,\"error\":\"Missing text\"}")
                    } else {
                        var copied = false
                        var clipErr: Throwable? = null
                        runOnMainSync {
                            val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            copied = runCatching {
                                cm?.setPrimaryClip(ClipData.newPlainText("text", text))
                                cm != null
                            }.onFailure { clipErr = it }.getOrDefault(false)
                        }
                        AppLog.i("CLIP", "/clipboard/set len=${text.length} utf8=${text.toByteArray(Charsets.UTF_8).size} fg=${MainActivity.isForeground} copied=$copied err=${clipErr?.message}")
                        sendHttpResponse(socket, if (copied) 200 else 500, "{\"ok\":$copied}")
                    }
                }
                path == "/accessibility/status" -> {
                    val avail = OpencodeAccessibilityService.isAvailable
                    AppLog.d("A11Y", "/accessibility/status avail=$avail")
                    sendHttpResponse(socket, 200, "{\"available\":$avail}")
                }
                path == "/accessibility/action" -> {
                    val (status, response) = dispatchAccessibilityAction(body)
                    val ms = System.currentTimeMillis() - t0
                    if (status == 200) AppLog.d("A11Y", "/accessibility/action -> 200 (${ms}ms)")
                    else AppLog.w("A11Y", "/accessibility/action -> $status (${ms}ms): $response")
                    sendHttpResponse(socket, status, response)
                }
                else -> {
                    AppLog.w("OVERLAY", "IPC 404 on $path")
                    sendHttpResponse(socket, 404, "{\"error\":\"Not found\"}")
                }
            }
        } catch (_: SecurityException) {
            runCatching { sendHttpResponse(socket, 403, "{\"ok\":false}") }
        } catch (e: Exception) {
            runCatching { sendHttpResponse(socket, 400, "{\"ok\":false}") }
            AppLog.w("OVERLAY", "Invalid phone IPC request: ${e.javaClass.simpleName}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun sendHttpResponse(socket: Socket, statusCode: Int, bodyJson: String) {
        val statusText = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            409 -> "Conflict"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "OK"
        }
        val bytes = bodyJson.toByteArray(Charsets.UTF_8)
        val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
        writer.write("HTTP/1.1 $statusCode $statusText\r\n")
        writer.write("Content-Type: application/json; charset=utf-8\r\n")
        writer.write("Content-Length: ${bytes.size}\r\n")
        writer.write("Connection: close\r\n\r\n")
        writer.write(bodyJson)
        writer.flush()
    }

    fun dispatchAccessibilityAction(body: String): Pair<Int, String> {
        val service = OpencodeAccessibilityService.instance
            ?: return 503 to JSONObject()
                .put("ok", false)
                .put("error", "OpencodeAccessibilityService is not enabled. Enable 'OpencodeM Phone Control' in Android Settings -> Accessibility.")
                .toString()

        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            return 400 to "{\"ok\":false,\"error\":\"Invalid JSON\"}"
        }

        val action = json.optString("action")
        AppLog.i("A11Y", "dispatchAccessibilityAction action=$action")
        return try {
            when (action) {
                "screenshot" -> {
                    val file = json.optString("file")
                    val dir = context?.filesDir?.resolve("home/.cache/phone-screens")?.canonicalFile
                    if (dir == null || File(file).canonicalFile.parentFile != dir ||
                        !File(file).name.matches(Regex("screen-[0-9]+[.]raw"))) {
                        400 to "{\"ok\":false,\"error\":\"Missing file parameter\"}"
                    } else {
                        val ok = runBlocking { service.captureScreenshot(File(file)) }
                        if (ok) {
                            200 to "{\"ok\":true,\"output\":\"Screenshot captured\"}"
                        } else {
                            500 to "{\"ok\":false,\"error\":\"Failed to capture screenshot via Accessibility (requires Android 11+)\"}"
                        }
                    }
                }
                "tap" -> {
                    val x = json.optDouble("x", -1.0).toFloat()
                    val y = json.optDouble("y", -1.0).toFloat()
                    if (x < 0 || y < 0) {
                        400 to "{\"ok\":false,\"error\":\"Invalid coordinates for tap\"}"
                    } else {
                        val ok = runBlocking { service.tap(x, y) }
                        (if (ok) 200 else 500) to JSONObject()
                            .put("ok", ok)
                            .put("output", if (ok) "Tapped ($x, $y)" else "Tap failed")
                            .apply { if (!ok) put("error", "Tap gesture cancelled or failed") }
                            .toString()
                    }
                }
                "swipe" -> {
                    val x1 = json.optDouble("x", -1.0).toFloat()
                    val y1 = json.optDouble("y", -1.0).toFloat()
                    val x2 = json.optDouble("x2", -1.0).toFloat()
                    val y2 = json.optDouble("y2", -1.0).toFloat()
                    val duration = json.optLong("duration", 300L)
                    if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
                        400 to "{\"ok\":false,\"error\":\"Invalid coordinates for swipe\"}"
                    } else {
                        val ok = runBlocking { service.swipe(x1, y1, x2, y2, duration) }
                        (if (ok) 200 else 500) to JSONObject()
                            .put("ok", ok)
                            .put("output", if (ok) "Swiped" else "Swipe failed")
                            .apply { if (!ok) put("error", "Swipe gesture cancelled or failed") }
                            .toString()
                    }
                }
                "text" -> {
                    val text = json.optString("text", "")
                    val ok = service.typeText(text)
                    (if (ok) 200 else 500) to JSONObject()
                        .put("ok", ok)
                        .put("output", if (ok) "Typed text" else "Failed to type text: no focused editable input field")
                        .apply { if (!ok) put("error", "Failed to type text: no focused editable input field") }
                        .toString()
                }
                "key" -> {
                    val keyName = json.optString("key", "")
                    val ok = service.key(keyName)
                    (if (ok) 200 else 500) to JSONObject()
                        .put("ok", ok)
                        .put("output", if (ok) "Key sent: $keyName" else "Failed or unsupported key: $keyName")
                        .apply { if (!ok) put("error", "Failed or unsupported key: $keyName") }
                        .toString()
                }
                "screen_off" -> {
                    val ok = service.key("LOCK_SCREEN")
                    (if (ok) 200 else 500) to JSONObject()
                        .put("ok", ok)
                        .put("output", if (ok) "Screen locked" else "Failed to lock screen")
                        .apply { if (!ok) put("error", "Failed to lock screen") }
                        .toString()
                }
                "open" -> {
                    val url = json.optString("url", "")
                    val ok = service.openUrl(url)
                    (if (ok) 200 else 500) to JSONObject()
                        .put("ok", ok)
                        .put("output", if (ok) "Opened $url" else "Failed to open $url")
                        .apply { if (!ok) put("error", "Failed to open $url") }
                        .toString()
                }
                "launch" -> {
                    val pkg = json.optString("package", "")
                    val (ok, msg) = service.launchApp(pkg)
                    (if (ok) 200 else 500) to JSONObject()
                        .put("ok", ok)
                        .put("output", msg)
                        .apply { if (!ok) put("error", msg) }
                        .toString()
                }
                "apps" -> {
                    val apps = service.listApps()
                    val output = apps.joinToString("\n") { "package:$it" }
                    200 to JSONObject()
                        .put("ok", true)
                        .put("output", output)
                        .toString()
                }
                "dumpsys", "hierarchy" -> {
                    val dump = service.dumpHierarchy()
                    200 to JSONObject()
                        .put("ok", true)
                        .put("output", dump)
                        .toString()
                }
                else -> 400 to "{\"ok\":false,\"error\":\"Unsupported accessibility action: $action\"}"
            }
        } catch (e: Exception) {
            AppLog.e("A11Y", "dispatchAccessibilityAction($action) threw", e)
            500 to JSONObject().put("ok", false).put("error", e.message ?: "Execution error").toString()
        }
    }

    internal fun handleControl(path: String, session: String): Boolean = when (path) {
        "/overlay/begin", "/overlay/start", "/overlay/start?hidden=1", "/overlay/gesture" -> {
            if (showConfirmCancel || !control.start(session, path == "/overlay/begin")) false
            else {
                onStartAction(path.endsWith("?hidden=1"), path == "/overlay/gesture")
                true
            }
        }
        "/overlay/end" -> control.complete(session).also { if (it) restoreOverlay() }
        "/overlay/finish" -> {
            if (control.owner == null || (control.owner == session && !control.active)) {
                finishSession(session)
                true
            } else false
        }
        else -> control.owner == session && control.active
    }

    private fun scheduleDismiss() {
        mainHandler.removeCallbacks(dismissRunnable)
        mainHandler.postDelayed(dismissRunnable, control.timeoutMs)
    }

    private fun onStartAction(startHidden: Boolean, gesture: Boolean) {
        scheduleDismiss()
        isTemporarilyHidden = startHidden
        isVisible = true
        if (startHidden) removeSystemOverlay() else {
            showSystemOverlay()
            if (gesture && !gesturePassThrough(true)) isTemporarilyHidden = true
        }
    }

    // Leave the same layer on screen while Android dispatches a gesture.
    // A Compose-only fallback must still hide to let touches reach the app.
    private fun gesturePassThrough(enabled: Boolean): Boolean {
        val root = overlayRoot ?: return false
        val params = root.layoutParams as WindowManager.LayoutParams
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val next = if (enabled) params.flags or flag else params.flags and flag.inv()
        if (next == params.flags) return true
        params.flags = next
        return try {
            windowManager!!.updateViewLayout(root, params)
            true
        } catch (e: Exception) {
            AppLog.w("OVERLAY", "Failed to change touch handling", e)
            removeSystemOverlay()
            false
        }
    }

    private fun restoreOverlay() {
        scheduleDismiss()
        isTemporarilyHidden = false
        if (isVisible) { gesturePassThrough(false); showSystemOverlay() }
    }

    fun finishSession(id: String) {
        if (control.owner != id) return
        // Request the return while the overlay is still visible. A session intent
        // also avoids applying the launcher preference for a new chat.
        val ctx = context
        if (ctx != null && !MainActivity.isForeground &&
            !ctx.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) {
            val target = brain?.rootSession(id) ?: id
            runCatching {
                ctx.startActivity(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("sessionID", target))
            }.onFailure { AppLog.w("OVERLAY", "Cannot return to chat", it) }
        }
        dismissOverlay()
    }

    fun waitingForUser(ids: Set<String>) {
        val owner = control.owner ?: return
        if (owner in ids && !control.active) {
            // Keep the mode, but let the user answer a permission dialog or a form.
            isTemporarilyHidden = true
            removeSystemOverlay()
        }
    }

    fun requestCancel() {
        showConfirmCancel = true
        updateOverlayConfirmUI()
    }

    fun confirmCancel() {
        control.owner?.let { brain?.stopSession(it) }
        dismissOverlay()
    }

    fun dismissCancelPrompt() {
        showConfirmCancel = false
        updateOverlayNormalUI()
    }

    private fun dismissOverlay() {
        control.clear()
        mainHandler.removeCallbacks(dismissRunnable)
        isVisible = false
        isTemporarilyHidden = false
        showConfirmCancel = false
        removeSystemOverlay()
    }

    private fun canDrawOverlays(): Boolean {
        val ctx = context ?: return false
        return Settings.canDrawOverlays(ctx)
    }

    private fun showSystemOverlay() {
        val ctx = context ?: return
        if (!canDrawOverlays()) {
            removeSystemOverlay()
            AppLog.d("OVERLAY", "showSystemOverlay skipped: SYSTEM_ALERT_WINDOW not granted")
            return
        }

        if (windowManager == null) {
            windowManager = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        }
        val wm = windowManager ?: return

        if (overlayRoot == null) {
            overlayRoot = createOverlayView(ctx)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                // FLAG_NOT_FOCUSABLE keeps IME/key focus and Accessibility active window on the target app.
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
                windowAnimations = 0
                // Android 12+ limits opacity for touches through an application overlay.
                alpha = if (Build.VERSION.SDK_INT >= 31) minOf(0.8f,
                    ctx.getSystemService(android.hardware.input.InputManager::class.java).maximumObscuringOpacityForTouch)
                else 0.8f
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setFitInsetsTypes(0)
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                }
            }
            try {
                wm.addView(overlayRoot, params)
                systemVisible = true
            } catch (e: Exception) {
                AppLog.e("OVERLAY", "wm.addView failed", e)
                overlayRoot = null
            }
        } else {
            overlayRoot?.visibility = View.VISIBLE
            if (showConfirmCancel) updateOverlayConfirmUI() else updateOverlayNormalUI()
        }
    }

    private fun removeSystemOverlay() {
        overlayRoot?.let { v ->
            try {
                windowManager?.removeViewImmediate(v)
            } catch (_: Exception) {
                try { windowManager?.removeView(v) } catch (_: Exception) {}
            }
        }
        overlayRoot = null
        systemVisible = false
        normalBottomRow = null
        confirmBottomRow = null
    }

    private var normalBottomRow: View? = null
    private var confirmBottomRow: View? = null

    private fun createOverlayView(ctx: Context): View {
        val scrim = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(200, 0, 0, 0)) // 63% black at window alpha 0.8
            isClickable = true
        }

        val cardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#222222"))
            cornerRadius = dpToPx(ctx, 22f)
            setStroke(dpToPx(ctx, 1f).toInt(), Color.parseColor("#333333"))
        }

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            val pad = dpToPx(ctx, 18f).toInt()
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                dpToPx(ctx, 300f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Top Row: logo and status
        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val icon = ImageView(ctx).apply {
            setImageResource(R.drawable.logo)
            val sz = dpToPx(ctx, 28f).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz)
        }

        val title = TextView(ctx).apply {
            text = tr("Телефоном управляет модель, подождите", "The model is controlling the phone, please wait")
            setTextColor(Color.WHITE)
            textSize = 14f
            val ml = dpToPx(ctx, 10f).toInt()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(ml, 0, 0, 0) }
        }

        topRow.addView(icon)
        topRow.addView(title)
        card.addView(topRow)

        // Bottom Normal Row: Red cancel button + Progress Ring
        val bottomRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val mt = dpToPx(ctx, 16f).toInt()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, mt, 0, 0) }
        }

        val cancelBtnBg = GradientDrawable().apply {
            setColor(Color.parseColor("#D32F2F")) // Red
            cornerRadius = dpToPx(ctx, 14f)
        }

        val cancelBtn = Button(ctx).apply {
            text = tr("Отмена", "Cancel")
            setTextColor(Color.WHITE)
            background = cancelBtnBg
            textSize = 13f
            val ph = dpToPx(ctx, 16f).toInt()
            setPadding(ph, 0, ph, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dpToPx(ctx, 38f).toInt()
            )
            setOnClickListener { requestCancel() }
        }

        val progress = ProgressBar(ctx).apply {
            isIndeterminate = true
            val sz = dpToPx(ctx, 26f).toInt()
            val ml = dpToPx(ctx, 14f).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { setMargins(ml, 0, 0, 0) }
        }

        bottomRow.addView(cancelBtn)
        bottomRow.addView(progress)
        card.addView(bottomRow)

        // Bottom Confirm Row: "Отменить действие модели?" [Да] [Нет]
        val confirmRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            val mt = dpToPx(ctx, 14f).toInt()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, mt, 0, 0) }
        }

        val question = TextView(ctx).apply {
            text = tr("Отменить действие модели?", "Cancel model action?")
            setTextColor(Color.parseColor("#E0E0E0"))
            textSize = 13f
        }

        val buttonsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            val mt2 = dpToPx(ctx, 8f).toInt()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, mt2, 0, 0) }
        }

        val yesBtnBg = GradientDrawable().apply {
            setColor(Color.parseColor("#D32F2F"))
            cornerRadius = dpToPx(ctx, 12f)
        }

        val yesBtn = Button(ctx).apply {
            text = tr("Да", "Yes")
            setTextColor(Color.WHITE)
            background = yesBtnBg
            textSize = 12f
            val ph = dpToPx(ctx, 14f).toInt()
            setPadding(ph, 0, ph, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dpToPx(ctx, 34f).toInt()
            )
            setOnClickListener { confirmCancel() }
        }

        val noBtnBg = GradientDrawable().apply {
            setColor(Color.parseColor("#424242"))
            cornerRadius = dpToPx(ctx, 12f)
        }

        val noBtn = Button(ctx).apply {
            text = tr("Нет", "No")
            setTextColor(Color.WHITE)
            background = noBtnBg
            textSize = 12f
            val ph = dpToPx(ctx, 14f).toInt()
            val mr = dpToPx(ctx, 8f).toInt()
            setPadding(ph, 0, ph, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dpToPx(ctx, 34f).toInt()
            ).apply { setMargins(0, 0, mr, 0) }
            setOnClickListener { dismissCancelPrompt() }
        }

        buttonsRow.addView(noBtn)
        buttonsRow.addView(yesBtn)
        confirmRow.addView(question)
        confirmRow.addView(buttonsRow)
        card.addView(confirmRow)

        normalBottomRow = bottomRow
        confirmBottomRow = confirmRow

        scrim.addView(card)
        return scrim
    }

    private fun updateOverlayNormalUI() {
        normalBottomRow?.visibility = View.VISIBLE
        confirmBottomRow?.visibility = View.GONE
    }

    private fun updateOverlayConfirmUI() {
        normalBottomRow?.visibility = View.GONE
        confirmBottomRow?.visibility = View.VISIBLE
    }

    private fun dpToPx(ctx: Context, dp: Float): Float {
        return dp * ctx.resources.displayMetrics.density
    }
}
