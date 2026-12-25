package com.opencode.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.ui.platform.LocalContext
import com.opencode.data.UpdateStatus
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opencode.AppLog
import com.opencode.BuildConfig
import com.opencode.Brain
import com.opencode.engine.OpencodeAccessibilityService
import com.opencode.engine.tailOf
import com.opencode.tr

@Composable
fun SettingsScreen(brain: Brain, back: () -> Unit) {
    var rules by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { rules = withContext(Dispatchers.IO) { brain.rulesFile.takeIf { it.exists() }?.readText().orEmpty() } }
    var wipe by remember { mutableStateOf(false) }
    var showDebugLog by remember { mutableStateOf(false) }
    val uri = LocalUriHandler.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val a11yActive = OpencodeAccessibilityService.isAvailable
    var overlayActive by remember {
        mutableStateOf(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) AndroidSettings.canDrawOverlays(context) else true)
    }
    var resumeTick by remember { mutableIntStateOf(0) }

    fun refreshOverlay() {
        overlayActive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) AndroidSettings.canDrawOverlays(context) else true
    }

    LaunchedEffect(resumeTick) {
        refreshOverlay()
        delay(250)
        refreshOverlay()
        delay(500)
        refreshOverlay()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshOverlay()
                resumeTick++
                AppLog.d("SETTINGS", "ON_RESUME a11y=${OpencodeAccessibilityService.isAvailable} overlay=$overlayActive hasSu=${brain.hasSu} phoneControl=${brain.prefs.phoneControl}")
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Page(tr("Настройки", "Settings"), back) { mod ->
        Column(mod.verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding()) {
            Section(tr("Оформление", "Look"))
            for ((v, label) in listOf("system" to tr("Как в системе", "As the system"), "light" to tr("Светлая", "Light"), "dark" to tr("Тёмная", "Dark"))) {
                Row(Modifier.fillMaxWidth().clickable { brain.update { it.copy(theme = v) } }.padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(brain.prefs.theme == v, { brain.update { it.copy(theme = v) } })
                    Text(label)
                }
            }

            Section(tr("Чат при входе", "Startup chat"))
            for ((v, label) in listOf(
                "new" to tr("Новый чат", "New chat"),
                "last" to tr("Предыдущий", "Previous")
            )) {
                val pickStartup = {
                    AppLog.i("SETTINGS", "startupChat clicked: ${brain.prefs.startupChat} -> $v")
                    brain.update { it.copy(startupChat = v) }
                }
                Row(Modifier.fillMaxWidth().clickable { pickStartup() }.padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(brain.prefs.startupChat == v, { pickStartup() })
                    Text(label)
                }
            }

            Section(tr("Язык", "Language"))
            for ((v, label) in listOf(
                "auto" to tr("Как в системе", "System default"),
                "ru" to "Русский",
                "en" to "English"
            )) {
                Row(Modifier.fillMaxWidth().clickable { brain.update { it.copy(language = v) } }.padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(brain.prefs.language == v, { brain.update { it.copy(language = v) } })
                    Text(label)
                }
            }

            Section(tr("Правила для модели", "Rules for the model"))
            Text(tr("Общий AGENTS.md opencode: что модель должна помнить в каждом чате.",
                "opencode's global AGENTS.md: what the model keeps in mind in every chat."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
            rules?.let { r ->
                OutlinedTextField(r, { rules = it }, minLines = 3, maxLines = 12,
                    placeholder = { Text(tr("Например: отвечай кратко и по-русски", "For example: answer briefly")) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp))
                TextButton({ scope.launch { runCatching { brain.saveRules(r) } } }, Modifier.padding(start = 12.dp)) {
                    Text(tr("Сохранить правила", "Save the rules"))
                }
            }

            Section(tr("Файлы", "Files"))
            Row(Modifier.fillMaxWidth().clickable { brain.screens.add("linux") }.padding(horizontal = 24.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr("Linux для модели", "Linux for the model"))
                    Text(when {
                        !brain.linux.installed -> tr("Не установлен: команды идут в оболочку Android", "Not installed: commands go to Android's shell")
                        brain.prefs.linux -> "Alpine ${brain.linux.version.orEmpty()}"
                        else -> tr("Установлен, выключен", "Installed, off")
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            Section(tr("Разрешения", "Permissions"))
            Text(tr("«Обычный» спрашивает перед root, телефоном и опасными командами. «Турбо» разрешает всё без вопросов.",
                "Default asks before root, phone control and risky commands. Turbo allows everything without asking."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
            Row(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mode in listOf("default", "turbo")) FilterChip(brain.prefs.permissionMode == mode, {
                    brain.update { it.copy(permissionMode = mode) }
                    brain.restart()
                }, label = { Text(if (mode == "default") tr("Обычный", "Default") else tr("Турбо", "Turbo")) })
            }
            TextButton({ brain.screens.add("permissions") }, Modifier.padding(horizontal = 12.dp)) {
                Text(tr("Правила разрешений и сохранённые ответы", "Permission rules and saved answers"))
            }

            Section(tr("Данные", "Data"))
            Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((route, label) in listOf("agents" to tr("Агенты и модели", "Agents and models"),
                    "extensions" to tr("Расширения", "Extensions"),
                    "backup" to tr("Резервная копия и кэш", "Backup and cache"))) {
                    OutlinedButton({ brain.screens.add(route) }) { Text(label) }
                }
                val hasSu = brain.hasSu
                val canControl = hasSu || a11yActive

                fun openAccessibilitySettings() {
                    AppLog.i("SETTINGS", "Opening Android Accessibility settings (cur a11y=${OpencodeAccessibilityService.isAvailable})")
                    try {
                        val intent = Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    } catch (e: Exception) { AppLog.e("SETTINGS", "openAccessibilitySettings failed", e) }
                }

                fun openOverlaySettings() {
                    AppLog.i("SETTINGS", "Opening Android Overlay settings (cur overlay=$overlayActive)")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        try {
                            val intent = Intent(
                                AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            AppLog.w("SETTINGS", "Overlay settings per-package failed, falling back", e)
                            val intent = Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        }
                    }
                }

                fun togglePhoneControl(on: Boolean) {
                    AppLog.i("SETTINGS", "togglePhoneControl($on) hasSu=$hasSu a11y=${OpencodeAccessibilityService.isAvailable}")
                    if (on) {
                        scope.launch {
                            val okRoot = if (hasSu) brain.requestRootAccess() else false
                            val okA11y = OpencodeAccessibilityService.isAvailable
                            AppLog.i("SETTINGS", "togglePhoneControl(true) okRoot=$okRoot okA11y=$okA11y")
                            if (okRoot || okA11y) {
                                brain.update { it.copy(phoneControl = true) }
                                brain.restart()
                            } else if (!hasSu) {
                                openAccessibilitySettings()
                                brain.notice = tr("Включите службу «OpencodeM Phone Control» в Спец. возможностях.",
                                    "Enable 'OpencodeM Phone Control' in Accessibility Settings.")
                            } else {
                                brain.notice = tr("Root-доступ не получен. Разрешите доступ в Magisk или KernelSU.",
                                    "Root access was not granted. Allow it in Magisk or KernelSU.")
                            }
                        }
                    } else {
                        brain.update { it.copy(phoneControl = false) }
                        brain.restart()
                    }
                }

                Row(Modifier.fillMaxWidth().clickable {
                    if (!canControl && !hasSu) {
                        openAccessibilitySettings()
                    } else {
                        togglePhoneControl(!brain.prefs.phoneControl)
                    }
                }, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr("Инструменты телефона", "Phone tools"))
                        val statusDesc = when {
                            hasSu && a11yActive -> tr("Скриншот, тап, свайп через Root и Спец. возможности.", "Screenshot, tap, swipe via Root and Accessibility.")
                            hasSu -> tr("Скриншот, тап, свайп и приложения через Root.", "Screenshot, tap, swipe and apps through Root.")
                            a11yActive -> tr("Скриншот, тап, свайп через Спец. возможности (non-root).", "Screenshot, tap, swipe via Accessibility (non-root).")
                            else -> tr("Требуется Root или включение в Спец. возможностях.", "Requires Root or enabling in Accessibility.")
                        }
                        Text(
                            statusDesc,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (!canControl) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(brain.prefs.phoneControl && canControl, { togglePhoneControl(it) }, enabled = canControl || !hasSu)
                }
                Row(Modifier.fillMaxWidth().clickable { openAccessibilitySettings() }, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr("Спец. возможности", "Accessibility service"))
                        val a11yDesc = when {
                            a11yActive -> tr("Включено: нажатия, свайпы, кириллица и навигация активны", "Enabled: taps, swipes, Cyrillic text and navigation active")
                            hasSu -> tr("Выключено: нужно для кириллицы, обзора задач и работы без root", "Disabled: needed for Cyrillic text, recents and non-root fallback")
                            else -> tr("Выключено: требуется для управления телефоном без root", "Disabled: required to control the phone without root")
                        }
                        Text(
                            a11yDesc,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (!a11yActive && !hasSu) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(a11yActive, { openAccessibilitySettings() })
                }

                Row(Modifier.fillMaxWidth().clickable { openOverlaySettings() }, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr("Поверх других приложений", "Display over other apps"))
                        val overlayDesc = if (overlayActive) {
                            tr("Разрешено: для отображения плавающего окна управления", "Allowed: to show the floating control overlay")
                        } else {
                            tr("Не разрешено: требуется для плавающего окна управления", "Not allowed: required for the floating control overlay")
                        }
                        Text(
                            overlayDesc,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (!overlayActive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(overlayActive, { openOverlaySettings() })
                }
                OutlinedButton({ showDebugLog = true }) { Text(tr("Журнал отладки (app.log)", "Debug log (app.log)")) }
                OutlinedButton({ brain.screens.add("config") }) { Text(tr("Настройки opencode (opencode.json)", "opencode settings (opencode.json)")) }
                OutlinedButton({ brain.restart() }, enabled = !brain.restarting) {
                    if (brain.restarting) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (brain.restarting) tr("Перезапуск…", "Restarting…") else tr("Перезапустить opencode", "Restart opencode"))
                }
                OutlinedButton({ wipe = true }, enabled = brain.sessions.isNotEmpty()) { Text(tr("Удалить все чаты", "Delete every chat")) }
            }

            Section(tr("О приложении", "About"))
            Column(Modifier.padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Logo(44)
                    Column(Modifier.padding(start = 14.dp)) {
                        Text("OpencodeM ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text("opencode", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                val engineVersion = if (brain.ready) brain.engine.version else null
                Text(tr("Внутри работает opencode ${engineVersion ?: "…"} (MIT) на официальном Bun. Ключи и чаты хранятся только на телефоне.",
                    "Inside runs opencode ${engineVersion ?: "…"} (MIT) on the official Bun. Keys and chats stay on the phone."),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton({ uri.openUri("https://opencode.ai") }) { Text("opencode.ai") }
                    TextButton({ uri.openUri("https://models.dev") }) { Text("models.dev") }
                }
            }

            Section(tr("Обновления", "Updates"))
            Column(Modifier.padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val updater = brain.updater
                when (val st = updater.status) {
                    is UpdateStatus.Idle, is UpdateStatus.UpToDate -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                if (st is UpdateStatus.UpToDate) tr("У вас последняя версия", "You have the latest version")
                                else tr("Версия ${BuildConfig.VERSION_NAME}", "Version ${BuildConfig.VERSION_NAME}"),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Button(onClick = { scope.launch { updater.check(manual = true) } }) {
                                Text(tr("Проверить", "Check"))
                            }
                        }
                    }
                    is UpdateStatus.Checking -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text(tr("Проверка обновлений...", "Checking for updates..."), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    is UpdateStatus.Available -> {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    tr("Доступно обновление: v${st.version}", "Update available: v${st.version}"),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                if (st.notes.isNotBlank()) {
                                    Text(
                                        st.notes,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                                Button(
                                    onClick = { scope.launch { updater.downloadAndInstall(st) } },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(tr("Скачать и установить", "Download & Install"))
                                }
                            }
                        }
                    }
                    is UpdateStatus.Downloading -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            Text(
                                tr("Загрузка обновления: ${(st.progress * 100).toInt()}%",
                                   "Downloading update: ${(st.progress * 100).toInt()}%"),
                                style = MaterialTheme.typography.bodySmall
                            )
                            LinearProgressIndicator(
                                progress = { st.progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    is UpdateStatus.ReadyToInstall -> {
                        Button(
                            onClick = { scope.launch { updater.install(st.file) } },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(tr("Установить v${st.version}", "Install v${st.version}"))
                        }
                    }
                    is UpdateStatus.Error -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                tr("Ошибка: ${st.message}", "Error: ${st.message}"),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                            OutlinedButton(onClick = { scope.launch { updater.check(manual = true) } }) {
                                Text(tr("Повторить", "Retry"))
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    if (wipe) AlertDialog(
        onDismissRequest = { wipe = false },
        title = { Text(tr("Удалить все чаты?", "Delete every chat?")) },
        text = { Text(tr("Вернуть их будет нельзя.", "They can't be brought back.")) },
        confirmButton = { TextButton({ brain.sessions.toList().forEach { brain.delete(it) }; wipe = false }) { Text(tr("Удалить", "Delete")) } },
        dismissButton = { TextButton({ wipe = false }) { Text(tr("Отмена", "Cancel")) } },
    )

    if (showDebugLog) DebugLogDialog(brain) { showDebugLog = false }
}

@Composable
private fun DebugLogDialog(brain: Brain, close: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var source by remember { mutableStateOf("app") }
    var text by remember { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(source, tick) {
        text = withContext(Dispatchers.IO) {
            if (source == "app") AppLog.readTail(96_000) else tailOf(brain.engine.log, 96_000)
        }.ifBlank { tr("(пусто)", "(empty)") }
    }
    AlertDialog(
        onDismissRequest = close,
        title = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(source == "app", { source = "app" }, label = { Text("app.log") })
                FilterChip(source == "engine", { source = "engine" }, label = { Text("opencode.log") })
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val vScroll = rememberScrollState()
                val hScroll = rememberScrollState()
                LaunchedEffect(text) { vScroll.scrollTo(vScroll.maxValue) }
                SelectionContainer {
                    Text(
                        text,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 380.dp)
                            .verticalScroll(vScroll)
                            .horizontalScroll(hScroll),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ tick++ }) { Text(tr("Обновить", "Refresh")) }
                    TextButton({ clipboard.setText(AnnotatedString(text)) }) { Text(tr("Копировать", "Copy")) }
                    if (source == "app") TextButton({ AppLog.clear(); tick++ }) { Text(tr("Очистить", "Clear")) }
                }
            }
        },
        confirmButton = { TextButton(close) { Text(tr("Закрыть", "Close")) } },
    )
}
