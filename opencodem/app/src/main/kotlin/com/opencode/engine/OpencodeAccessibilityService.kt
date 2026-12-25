package com.opencode.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.Display
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.opencode.AppLog
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Accessibility service enabling the phone tool on non-rooted Android devices.
 * Supports gestures (tap, swipe), hardware key emulation, text typing, app launching,
 * window tree inspection, and native screenshots (Android 11+).
 */
class OpencodeAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AppLog.i("A11Y", "OpencodeAccessibilityService.onServiceConnected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        AppLog.w("A11Y", "OpencodeAccessibilityService.onUnbind")
        if (instance === this) {
            instance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AppLog.w("A11Y", "OpencodeAccessibilityService.onDestroy")
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Events are observed passively
    }

    override fun onInterrupt() {
        AppLog.w("A11Y", "OpencodeAccessibilityService.onInterrupt")
    }

    companion object {
        var instance by mutableStateOf<OpencodeAccessibilityService?>(null)
            internal set

        val isAvailable: Boolean get() = instance != null
    }

    private suspend fun runGesture(label: String, gesture: GestureDescription): Boolean = suspendCoroutine { cont ->
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                AppLog.d("A11Y", "$label completed")
                cont.resume(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                AppLog.w("A11Y", "$label cancelled")
                cont.resume(false)
            }
        }, null)
        if (!dispatched) {
            AppLog.w("A11Y", "$label dispatchGesture returned false")
            cont.resume(false)
        }
    }

    suspend fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        // 50ms stays safely below ViewConfiguration.TAP_TIMEOUT (100ms) so launchers do not treat taps as holds.
        val stroke = GestureDescription.StrokeDescription(path, 0, 50)
        return runGesture("tap($x,$y)", GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(50, 3000))
        return runGesture("swipe($x1,$y1->$x2,$y2,${durationMs}ms)", GestureDescription.Builder().addStroke(stroke).build())
    }

    fun key(keyName: String): Boolean {
        return when (keyName.uppercase()) {
            "BACK", "ESCAPE" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "APP_SWITCH" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "NOTIFICATIONS" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "QUICK_SETTINGS" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "POWER", "SLEEP", "LOCK_SCREEN" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                } else false
            }
            "WAKEUP" -> {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                @Suppress("DEPRECATION")
                val wl = pm?.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "opencode:wakeup"
                )
                wl?.acquire(2000)
                wl?.release()
                true
            }
            "VOLUME_UP", "VOLUME_DOWN" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
                val dir = if (keyName.uppercase() == "VOLUME_UP") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
                true
            }
            "ENTER" -> {
                val focusNode = findFocusedOrEditableNode() ?: return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    focusNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                    return true
                }
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                runCatching { cm?.setPrimaryClip(ClipData.newPlainText("text", "\n")) }
                focusNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
            "SPACE" -> typeText(" ")
            "TAB" -> {
                val focusNode = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFocusedOrEditableNode()
                focusNode?.focusSearch(View.FOCUS_FORWARD)?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) == true
            }
            "DEL", "FORWARD_DEL" -> {
                val node = findFocusedOrEditableNode() ?: return false
                if (node.isPassword) return false
                val text = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
                val (next, cursor) = deleteText(text, node.textSelectionStart, node.textSelectionEnd,
                    keyName.equals("FORWARD_DEL", ignoreCase = true))
                next == text || replaceText(node, next, cursor)
            }
            else -> false
        }
    }

    private fun nodeDesc(node: AccessibilityNodeInfo?): String {
        if (node == null) return "null"
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "?"
        val id = node.viewIdResourceName?.substringAfter(":id/") ?: "-"
        val acts = buildList {
            if (node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }) add("SET_TEXT")
            if (node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_PASTE }) add("PASTE")
        }
        return "${node.packageName}/$cls#$id(edit=${node.isEditable},focused=${node.isFocused},acts=$acts,txtLen=${node.text?.length ?: 0})"
    }

    private fun isTextTarget(node: AccessibilityNodeInfo): Boolean =
        node.isEditable || node.actionList.any {
            it.id == AccessibilityNodeInfo.ACTION_SET_TEXT || it.id == AccessibilityNodeInfo.ACTION_PASTE
        }

    private fun findFocusedOrEditableNode(): AccessibilityNodeInfo? {
        val globalFocus = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (globalFocus != null) {
            if (isTextTarget(globalFocus)) {
                AppLog.d("A11Y", "findFocusedOrEditableNode: hit global FOCUS_INPUT -> ${nodeDesc(globalFocus)}")
                return globalFocus
            }
            AppLog.d("A11Y", "findFocusedOrEditableNode: global FOCUS_INPUT not textTarget -> ${nodeDesc(globalFocus)}")
        }

        val activeRoot = rootInActiveWindow
        activeRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let {
            if (isTextTarget(it)) {
                AppLog.d("A11Y", "findFocusedOrEditableNode: hit activeRoot FOCUS_INPUT -> ${nodeDesc(it)}")
                return it
            }
        }

        val appWindows = runCatching {
            windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.mapNotNull { it.root }
        }.onFailure { AppLog.w("A11Y", "windows read failed: ${it.message}") }.getOrDefault(emptyList())

        val roots = buildList {
            if (activeRoot != null) add(activeRoot)
            for (r in appWindows) {
                if (r != activeRoot) add(r)
            }
        }

        // Prefer non-OpencodeM application windows when another app is active so our UI never shadows target fields.
        val externalRoots = roots.filter { it.packageName != packageName }
        val orderedRoots = externalRoots.ifEmpty { roots }
        AppLog.d("A11Y", "findFocusedOrEditableNode: activePkg=${activeRoot?.packageName} appWins=${appWindows.map { it.packageName }} external=${externalRoots.size}")

        for (root in orderedRoots) {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf(::isTextTarget)?.let {
                AppLog.d("A11Y", "findFocusedOrEditableNode: hit root(${root.packageName}) FOCUS_INPUT -> ${nodeDesc(it)}")
                return it
            }
            var focusedEditable: AccessibilityNodeInfo? = null
            fun search(node: AccessibilityNodeInfo?) {
                if (node == null || focusedEditable != null) return
                if (isTextTarget(node)) {
                    if (node.isFocused) {
                        focusedEditable = node
                        return
                    }
                }
                for (i in 0 until node.childCount) {
                    search(node.getChild(i))
                    if (focusedEditable != null) return
                }
            }
            search(root)
            if (focusedEditable != null) {
                AppLog.d("A11Y", "findFocusedOrEditableNode: hit focusedEditable -> ${nodeDesc(focusedEditable)}")
                return focusedEditable
            }
        }
        AppLog.w("A11Y", "findFocusedOrEditableNode: NO target found (orderedRoots=${orderedRoots.map { it.packageName }})")
        return null
    }

    private fun replaceText(node: AccessibilityNodeInfo, value: String, cursor: Int): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
        })
        return true
    }

    fun typeText(text: String): Boolean {
        val target = findFocusedOrEditableNode()
        if (target == null) {
            AppLog.w("A11Y", "typeText aborted: no focused or editable node (textLen=${text.length})")
            return false
        }
        val isHint = target.isShowingHintText
        val existing = if (isHint) "" else target.text?.toString().orEmpty()
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        AppLog.i("A11Y", "typeText start: len=${text.length} utf8=${text.toByteArray(Charsets.UTF_8).size} existingLen=${existing.length} isHint=$isHint cm=${cm != null} target=${nodeDesc(target)}")

        fun paste(): Boolean {
            if (cm == null) {
                AppLog.w("A11Y", "typeText.paste: ClipboardManager is null")
                return false
            }
            return runCatching {
                cm.setPrimaryClip(ClipData.newPlainText("text", text))
                val readBackLen = runCatching { cm.primaryClip?.getItemAt(0)?.text?.length }.getOrNull()
                val ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                AppLog.d("A11Y", "typeText.paste(clipReadBackLen=$readBackLen) -> $ok")
                ok
            }.onFailure { AppLog.e("A11Y", "typeText.paste exception", it) }.getOrDefault(false)
        }

        // Avoid reconstructing a password from its masked accessibility text.
        val (next, cursor) = insertText(existing, target.textSelectionStart, target.textSelectionEnd, text)
        val ok = (!target.isPassword && replaceText(target, next, cursor)) || paste()
        AppLog.i("A11Y", "typeText result=$ok")
        return ok
    }

    fun openUrl(url: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun launchApp(packageName: String): Pair<Boolean, String> {
        return try {
            runCatching { packageManager.getPackageInfo(packageName, 0) }
                .onFailure {
                    return false to "Package not found or not visible: $packageName"
                }
            var intent = packageManager.getLaunchIntentForPackage(packageName)
            if (intent == null) {
                val launchIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setPackage(packageName)
                }
                val resolveInfo = packageManager.queryIntentActivities(launchIntent, PackageManager.MATCH_ALL).firstOrNull()
                    ?: packageManager.queryIntentActivities(
                        Intent(Intent.ACTION_MAIN).setPackage(packageName),
                        PackageManager.MATCH_ALL
                    ).firstOrNull()
                if (resolveInfo != null) {
                    intent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                        setClassName(resolveInfo.activityInfo.packageName, resolveInfo.activityInfo.name)
                    }
                }
            }
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                startActivity(intent)
                true to "Launched $packageName"
            } else {
                false to "No launchable activity found for package: $packageName"
            }
        } catch (e: Exception) {
            false to "Failed to launch $packageName: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun listApps(): List<String> {
        return try {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val launchable = packageManager.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
                .mapNotNull { it.activityInfo?.packageName }
            val userApps = packageManager.getInstalledApplications(0)
                .filter {
                    (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                        (it.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                }
                .map { it.packageName }
            (launchable + userApps).distinct().sorted()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun dumpHierarchy(): String {
        val active = rootInActiveWindow
        val root = if (active != null && active.packageName != packageName) {
            active
        } else {
            runCatching {
                windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName != packageName }?.root
            }.getOrNull() ?: active
        } ?: return "No active window"

        val sb = StringBuilder()
        var nodes = 0
        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 35 || nodes >= 600) return
            nodes++
            val indent = "  ".repeat(depth)
            val bounds = Rect().also { node.getBoundsInScreen(it) }
            val text = node.text?.toString()?.takeIf { it.isNotBlank() }
            val desc = node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            val id = node.viewIdResourceName
            val cls = node.className?.toString()?.substringAfterLast('.')
            val info = listOfNotNull(
                cls,
                id?.substringAfter(":id/"),
                text?.let { "\"$it\"" },
                desc?.let { "desc:\"$it\"" },
                "bounds=[${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}]",
                if (node.isClickable) "clickable" else null,
                if (node.isEditable) "editable" else null,
                if (node.isFocused) "focused" else null
            ).joinToString(" ")
            sb.appendLine("$indent- $info")
            for (i in 0 until node.childCount) {
                traverse(node.getChild(i), depth + 1)
                if (nodes >= 600) break
            }
        }
        traverse(root, 0)
        return sb.toString().trimEnd()
    }

    suspend fun captureScreenshot(outputFile: File): Boolean = suspendCoroutine { cont ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            takeScreenshot(Display.DEFAULT_DISPLAY, applicationContext.mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        val hwBuffer = result.hardwareBuffer
                        val colorSpace = result.colorSpace
                        val bitmap = try {
                            Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            hwBuffer.close()
                        }
                        if (bitmap != null) {
                            try {
                                outputFile.parentFile?.mkdirs()
                                val w = bitmap.width
                                val h = bitmap.height
                                val byteBuf = ByteBuffer.allocate(16 + w * h * 4).order(ByteOrder.LITTLE_ENDIAN)
                                byteBuf.putInt(w)
                                byteBuf.putInt(h)
                                byteBuf.putInt(1)
                                byteBuf.putInt(1)
                                bitmap.copyPixelsToBuffer(byteBuf)
                                outputFile.writeBytes(byteBuf.array())
                                cont.resume(true)
                            } finally {
                                bitmap.recycle()
                            }
                        } else {
                            AppLog.w("A11Y", "captureScreenshot: bitmap was null")
                            cont.resume(false)
                        }
                    } catch (e: Exception) {
                        AppLog.e("A11Y", "captureScreenshot exception", e)
                        cont.resume(false)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    AppLog.w("A11Y", "captureScreenshot onFailure errorCode=$errorCode")
                    cont.resume(false)
                }
            })
        } else {
            cont.resume(false)
        }
    }
}
