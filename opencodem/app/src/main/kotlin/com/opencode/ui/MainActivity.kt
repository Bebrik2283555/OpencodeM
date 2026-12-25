package com.opencode.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.opencode.AppLog
import com.opencode.Brain
import com.opencode.engine.EngineService
import com.opencode.engine.PhoneOverlayManager
import com.opencode.tr
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object {
        var isForeground: Boolean = false
            private set
    }
    private val notifications = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }
    private var brain by mutableStateOf<Brain?>(null)
    private var shouldResetToChat: Boolean = false
    private var pending: Intent? = null
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val b = (binder as EngineService.LocalBinder).service.brain
            AppLog.i("UI", "onServiceConnected: shouldResetToChat=$shouldResetToChat pending=${pending?.action}/session=${pending?.getStringExtra("sessionID")} brain.open=${b.open} startupChat=${b.prefs.startupChat} lastSession=${b.prefs.lastSession} ready=${b.ready} engineStopped=${b.engineStopped} sessions=${b.sessions.size} msgs=${b.messages.size} screens=${b.screens.toList()}")
            if (shouldResetToChat) {
                b.screens.clear()
                shouldResetToChat = false
            }
            pending?.let { take(it, b) }
            brain = b
            b.checkFiles()
            pending = null
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            AppLog.w("UI", "onServiceDisconnected prevOpen=${brain?.open}")
            brain = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppLog.init(applicationContext)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        shouldResetToChat = savedInstanceState == null
        pending = if (savedInstanceState == null) intent else null
        AppLog.i("UI", "MainActivity.onCreate savedState=${savedInstanceState != null}  shouldResetToChat=$shouldResetToChat action=${intent?.action} cats=${intent?.categories} flags=0x${Integer.toHexString(intent?.flags ?: 0)} sessionID=${intent?.getStringExtra("sessionID")} extras=${intent?.extras?.keySet()}")
        EngineService.start(this)
        bindService(Intent(this, EngineService::class.java), connection, BIND_AUTO_CREATE)
        setContent {
            val state = brain
            if (state == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else MargyTheme(state.prefs) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    Box(Modifier.fillMaxSize()) {
                        Root(state)
                        if (PhoneOverlayManager.isVisible && !PhoneOverlayManager.isTemporarilyHidden && !PhoneOverlayManager.systemVisible) {
                            InAppPhoneOverlay()
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        brain?.checkFiles()
        AppLog.i("UI", "MainActivity.onResume open=${brain?.open} ready=${brain?.ready} engineStopped=${brain?.engineStopped} startupChat=${brain?.prefs?.startupChat} lastSession=${brain?.prefs?.lastSession} screens=${brain?.screens?.toList()}")
        // Bring the foreground notification back after "Close engine" and start a stopped engine.
        runCatching { EngineService.start(this) }
            .onFailure { AppLog.e("UI", "MainActivity.onResume EngineService.start failed", it) }
    }

    override fun onPause() {
        super.onPause()
        isForeground = false
        AppLog.d("UI", "MainActivity.onPause open=${brain?.open} finishing=$isFinishing changingConfig=$isChangingConfigurations")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        AppLog.i("UI", "MainActivity.onNewIntent action=${intent.action} cats=${intent.categories} flags=0x${Integer.toHexString(intent.flags)} sessionID=${intent.getStringExtra("sessionID")} extras=${intent.extras?.keySet()} brainBound=${brain != null} curOpen=${brain?.open} screens=${brain?.screens?.toList()}")
        take(intent)
    }

    /** Something shared from another app: a new chat with it in the composer. */
    private fun take(intent: Intent?, bound: Brain? = brain) {
        if (intent == null) return
        val brain = bound ?: run {
            AppLog.d("UI", "take(intent) deferred until service connected: action=${intent.action} sessionID=${intent.getStringExtra("sessionID")}")
            pending = intent
            return
        }
        if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            brain.screens.clear()
            val target = brain.prefs.launcherChat(brain.open)
            if (target != brain.open) brain.openSession(target)
            return
        }
        intent.getStringExtra("sessionID")?.let {
            AppLog.i("UI", "take(intent) opening extra sessionID=$it (prevOpen=${brain.open}, startupChat=${brain.prefs.startupChat})")
            brain.openSession(it)
            brain.screens.clear()
        }
        if (intent.action !in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return
        AppLog.i("UI", "take(intent) share action=${intent.action}")
        brain.openSession(null)
        brain.screens.clear()
        val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val multiple = intent.action == Intent.ACTION_SEND_MULTIPLE
        val uri = if (multiple) null else if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
        lifecycleScope.launch {
            try {
                @Suppress("DEPRECATION")
                val uris = ((if (multiple) intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty() else emptyList()) + listOfNotNull(uri) +
                    (0 until (intent.clipData?.itemCount ?: 0)).mapNotNull { intent.clipData?.getItemAt(it)?.uri }).distinct()
                val files = uris.map { brain.importAttachment(it) }
                brain.draft(null).receiveShare(text, files)
                brain.saveDraft(null)
            } catch (e: Exception) {
                AppLog.e("UI", "take(intent) share import failed", e)
                brain.notice = e.message ?: e.toString()
            }
        }
    }

    override fun onDestroy() {
        AppLog.i("UI", "MainActivity.onDestroy changingConfig=$isChangingConfigurations finishing=$isFinishing")
        unbindService(connection)
        super.onDestroy()
    }
}

@Composable
private fun Root(brain: Brain) {
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(brain.toast) {
        val msg = brain.toast ?: return@LaunchedEffect
        AppLog.i("UI", "Toast: $msg")
        brain.toast = null
        snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Short)
    }
    val top = brain.screens.lastOrNull()
    LaunchedEffect(top) {
        AppLog.i("NAV", "screen -> ${top ?: "chat"} (stack=${brain.screens.toList()}, open=${brain.open})")
    }
    BackHandler(top != null) { brain.screens.removeAt(brain.screens.lastIndex) }
    BackHandler(top == null && drawer.isOpen) { scope.launch { drawer.close() } }
    Box(Modifier.fillMaxSize()) {
        AnimatedContent(top, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "screen") { screen ->
            val back = { if (brain.screens.isNotEmpty()) brain.screens.removeAt(brain.screens.lastIndex) }
            when {
                screen == null -> ModalNavigationDrawer(
                    drawerState = drawer,
                    drawerContent = { Drawer(brain) { scope.launch { drawer.close() } } },
                ) {
                    ChatScreen(brain, openDrawer = { scope.launch { drawer.open() } })
                }
                screen == "providers" -> ProvidersScreen(brain, back)
                screen.startsWith("provider:") -> ProviderScreen(brain, screen.removePrefix("provider:"), back)
                screen == "config" -> ConfigScreen(brain, back)
                screen == "settings" -> SettingsScreen(brain, back)
                screen == "limits" -> LimitsScreen(brain, back)
                screen == "tools" -> ToolsScreen(brain, back)
                screen == "linux" -> LinuxScreen(brain, back)
                screen == "local" -> LocalScreen(brain, back)
                screen == "agents" -> AgentsScreen(brain, back)
                screen == "permissions" -> PermissionsScreen(brain, back)
                screen == "projects" -> ProjectsScreen(brain, back)
                screen == "project" -> ProjectScreen(brain, back)
                screen == "tasks" -> TasksScreen(brain, back)
                screen == "context" -> ContextScreen(brain, back)
                screen == "files" || screen == "files:attach" -> FilesScreen(brain, screen.endsWith(":attach"), back)
                screen == "changes" -> ChangesScreen(brain, back)
                screen == "terminal" -> TerminalScreen(brain, back)
                screen == "extensions" -> ExtensionsScreen(brain, back)
                screen == "backup" -> BackupScreen(brain, back)
            }
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().imePadding(),
        )
    }
}

@Composable
private fun InAppPhoneOverlay() {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = Modifier.padding(24.dp).widthIn(min = 280.dp, max = 340.dp)
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Logo(28)
                    Text(
                        tr("Телефоном управляет модель, подождите", "The model is controlling the phone, please wait"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 12.dp)
                    )
                }

                if (!PhoneOverlayManager.showConfirmCancel) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Button(
                            onClick = { PhoneOverlayManager.requestCancel() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(tr("Отмена", "Cancel"))
                        }

                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            tr("Отменить действие модели?", "Cancel model action?"),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                        ) {
                            OutlinedButton(onClick = { PhoneOverlayManager.dismissCancelPrompt() }) {
                                Text(tr("Нет", "No"))
                            }
                            Button(
                                onClick = { PhoneOverlayManager.confirmCancel() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError
                                )
                            ) {
                                Text(tr("Да", "Yes"))
                            }
                        }
                    }
                }
            }
        }
    }
}
