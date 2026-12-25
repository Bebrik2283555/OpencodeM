package com.opencode

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.opencode.AppLog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import com.opencode.data.catalogModels
import com.opencode.data.customProviderIds
import com.opencode.data.disabledProviderIds
import com.opencode.data.removeProviderReferences
import com.opencode.data.Ask
import com.opencode.data.CustomModelConfig
import com.opencode.data.CustomProviderData
import com.opencode.data.Integration
import com.opencode.data.Message
import com.opencode.data.Model
import com.opencode.data.Part
import com.opencode.data.Prefs
import com.opencode.data.Session
import com.opencode.data.canReconcileActivity
import com.opencode.data.staleActivity
import com.opencode.data.jsonOf
import com.opencode.data.objects
import com.opencode.data.str
import com.opencode.data.strings
import com.opencode.engine.Api
import com.opencode.engine.tailOf
import com.opencode.engine.ClaudeCode
import com.opencode.engine.Engine
import com.opencode.engine.Linux
import com.opencode.engine.EngineService
import com.opencode.engine.PhoneOverlayManager
import com.opencode.engine.OpencodeAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Everything the screens show and do. The work itself is opencode's, running inside the app. */
class Brain(private val ctx: Application, private val viewModelScope: CoroutineScope,
            private val onState: (Brain) -> Unit = {}) {
    private val app get() = ctx
    val engine = Engine(app)
    val api = Api(engine)
    val claude = ClaudeCode(app, engine)
    val linux = Linux(app, engine)
    val local = com.opencode.engine.Local(app)
    val updater = com.opencode.data.Updater(app)
    val terminals = mutableStateListOf<com.opencode.engine.TerminalSession>()
    fun newTerminal(mode: String): com.opencode.engine.TerminalSession {
        require(mode in listOf("native", "alpine"))
        check(mode != "alpine" || linux.installed) { "Install Alpine first" }
        val env = System.getenv().toMap() + engine.baseEnv() + linux.env(true) + mapOf("TERM" to "xterm-256color", "MARGY_CALL_RUNTIME" to mode)
        val terminal = com.opencode.engine.TerminalSession("$mode ${terminals.size + 1}",
            env.getValue("MARGY_SHELL"), projectDir().absolutePath, env, viewModelScope)
        terminals += terminal
        updateService()
        return terminal
    }
    fun closeTerminal(terminal: com.opencode.engine.TerminalSession) { terminal.close(); terminals.remove(terminal); updateService() }
    /** What went wrong starting the models on the phone, if anything. */
    var localError by mutableStateOf<String?>(null)
        private set

    init {
        engine.extraEnv = { linux.rootChroot = prefs.alpineRoot; claude.env() + linux.env(prefs.linux) + mapOf("OPENCODE_CONFIG_CONTENT" to builtIn(),
            "MARGY_DEFAULT_RUNTIME" to prefs.runtime, "MARGY_PHONE_CONTROL" to prefs.phoneControl.toString(),
            "MARGY_PERMISSION_MODE" to prefs.permissionMode) }
        engine.beforeStart = {
            claude.writeResolv()
            linux.writeResolv(claude.dns())
            writePrompt()
        }
    }

    val linuxActive get() = prefs.linux && linux.installed
    /** null while starting, "" when ready, else what went wrong. */
    var engineError by mutableStateOf<String?>(null)
        private set
    val ready get() = engineError == ""

    var prefs by mutableStateOf(Prefs.load(app).also { Lang.mode = it.language })
        private set
    var integrations by mutableStateOf<List<Integration>>(emptyList())
        private set
    var models by mutableStateOf<List<Model>>(emptyList())
        private set
    var defaultModel by mutableStateOf<String?>(null)
        private set
    var sessions by mutableStateOf<List<Session>>(emptyList())
        private set
    var agents by mutableStateOf<List<JSONObject>>(emptyList())
        private set
    var commands by mutableStateOf<List<JSONObject>>(emptyList())
        private set
    var disabledProviders by mutableStateOf<Set<String>>(emptySet())
        private set
    var customProviders by mutableStateOf<Set<String>>(emptySet())
        private set
    private val configLock = Mutex()
    private val cacheLock = Mutex()
    private val reloadLock = Mutex()
    private var configRevision = 0L
    private var reloadPending = false
    private val providerChanges = Channel<Unit>(Channel.CONFLATED)
    private var catalogRefresh: Job? = null
    var open by mutableStateOf<String?>(prefs.launcherChat())
        private set
    var messages by mutableStateOf<List<Message>>(emptyList())
        private set
    val busy = mutableStateMapOf<String, Boolean>()
    val sending = mutableStateMapOf<String, Boolean>()
    var creating by mutableStateOf(false)
        private set
    val queue = mutableStateMapOf<String, List<JSONObject>>()
    private val lastActivity = mutableMapOf<String, Long>()
    private var sessionsVersion = 0L
    private val sessionsLock = Mutex()
    private val activityLock = Mutex()
    private val asksLock = Mutex()
    private val providersLock = Mutex()
    private val queueLock = Mutex()
    private val prefsLock = Mutex()
    private var listener: Job? = null
    private var bootJob: Job? = null
    private var engineGeneration = 0
    var restarting by mutableStateOf(false)
        private set
    val downloads = mutableStateMapOf<String, Float>()
    private val downloadJobs = mutableMapOf<String, Job>()
    private var localRefresh: Job? = null
    var localRevision by mutableStateOf(0)
        private set
    var downloadError by mutableStateOf<String?>(null)
        private set
    var localStatus by mutableStateOf<String?>(null)
        private set
    var engineStopped by mutableStateOf(false)
        private set
    var transferBusy by mutableStateOf(false)
        private set
    var transferStatus by mutableStateOf<String?>(null)
        private set
    fun backup(uri: Uri, restore: Boolean) {
        if (transferBusy) return
        transferBusy = true
        viewModelScope.launch {
            try {
                val backup = com.opencode.data.Backup(ctx, this@Brain)
                transferStatus = if (restore) tr("Восстановлено чатов: ${backup.restore(uri)}", "Chats restored")
                    else { backup.export(uri); tr("Копия сохранена", "Backup saved") }
            } catch (e: Exception) { transferStatus = e.message ?: e.toString() }
            finally { transferBusy = false }
        }
    }
    private val sessionsCache get() = File(ctx.cacheDir, "sessions.json")
    private val modelsCache get() = File(ctx.cacheDir, "models.json")
    var asks by mutableStateOf<List<Ask>>(emptyList())
        private set
    var forms by mutableStateOf<List<JSONObject>>(emptyList())
        private set
    val hiddenForms = mutableStateMapOf<String, Boolean>()
    val formErrors = mutableStateMapOf<String, String>()
    val formAnswers = mutableMapOf<String, JSONObject>()
    /** Errors from actions (sending, connecting), shown once. */
    var notice by mutableStateOf<String?>(null)
    /** Brief bottom confirmation message (snackbar), shown once. */
    var toast by mutableStateOf<String?>(null)

    val screens = mutableStateListOf<String>()
    private val drafts = mutableMapOf<String, com.opencode.data.Draft>()
    val editors = mutableMapOf<String, com.opencode.data.Editor>()
    fun draft(id: String? = open) = drafts.getOrPut(id ?: "new") {
        val raw = ctx.getSharedPreferences("drafts", 0).getString(id ?: "new", null)
        com.opencode.data.Draft(runCatching { JSONObject(raw.orEmpty()) }.getOrDefault(JSONObject()))
    }
    fun saveDraft(id: String? = open) {
        ctx.getSharedPreferences("drafts", 0).edit().putString(id ?: "new", draft(id).json().toString()).apply()
    }

    /**
     * Text streamed for the answer being written, in the order it began. Text and reasoning
     * are counted apart in opencode (each starts at ordinal 0), so a piece is known by all three.
     */
    private class Live(val message: String, val reasoning: Boolean, val ordinal: Int, val text: String)
    private data class LiveKey(val message: String, val reasoning: Boolean, val ordinal: Int)
    private val live = mutableStateListOf<Live>()
    private val livePending = LinkedHashMap<LiveKey, String>()
    private var liveFlush: Job? = null
    private val history = HistoryCache<List<Message>>(viewModelScope)
    var historyLoading by mutableStateOf(false)
        private set
    private var refetchMessages: Job? = null
    private var refetchSessions: Job? = null

    init {
        AppLog.i("BOOT", "Brain.init open=$open startupChat=${prefs.startupChat} lastSession=${prefs.lastSession} model=${prefs.model} phoneControl=${prefs.phoneControl} alpineRoot=${prefs.alpineRoot} perm=${prefs.permissionMode}")
        bootJob = viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { JSONArray(sessionsCache.readText()).objects().map { Session.from(it) } }
                    .onFailure { if (sessionsCache.exists()) AppLog.w("BOOT", "Failed to read sessionsCache", it) }
                    .getOrNull()
            }?.let {
                sessions = it
                AppLog.d("BOOT", "Loaded sessionsCache count=${it.size}")
            }
            runCatching {
                val cached = withContext(Dispatchers.IO) {
                    if (modelsCache.exists()) JSONArray(modelsCache.readText()).objects().map { Model.from(it) }
                    else emptyList()
                }
                val config = readConfig()
                disabledProviders = config.disabledProviderIds()
                val providers = config.optJSONObject("providers") ?: JSONObject()
                customProviders = providers.customProviderIds()
                models = catalogModels(cached, null, null, providers, cached.map { it.provider }.toSet(), disabledProviders)
            }.onFailure { AppLog.w("BOOT", "Failed to read modelsCache", it) }
            boot()
        }
        viewModelScope.launch {
            for (change in providerChanges) {
                delay(150)
                providerChanges.tryReceive()
                val revision = configRevision
                try {
                    reloadEngine()
                    if (revision == configRevision) {
                        reloadPending = false
                        refreshAll()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (revision == configRevision) {
                        reloadPending = false
                        notice = tr("Настройки сохранены, движок не обновился. ", "Settings saved, engine reload failed. ") + e.message
                    }
                }
            }
        }
        viewModelScope.launch {
            delay(6000)
            updater.check(manual = false)
        }
        viewModelScope.launch {
            while (true) {
                delay(5000)
                val now = SystemClock.elapsedRealtime()
                if (ready && busy.any { (id, running) -> running && staleActivity(now, lastActivity[id], sending[id] == true) }) {
                    // Silence is normal during long tools/model loading: ask the server before clearing busy.
                    guard { loadActivity(); open?.let { loadQueue(it) }; loadAsks() }
                }
            }
        }
        viewModelScope.launch {
            while (true) {
                delay(1000)
                val model = currentModel()
                localStatus = if (open != null && busy[open] == true && model != null && isLocal(model)) {
                    runCatching { local.progress(model.id) }.getOrDefault(tr("Ожидает локальную модель…", "Waiting for local model…"))
                } else null
            }
        }
    }


    private suspend fun boot() {
        history.clear()
        val tBoot = SystemClock.elapsedRealtime()
        AppLog.i("BOOT", "boot() start: open=$open startupChat=${prefs.startupChat} lastSession=${prefs.lastSession} sessions=${sessions.size} msgs=${messages.size} phoneControl=${prefs.phoneControl}")
        engineStopped = false
        engineError = null
        withContext(Dispatchers.IO) {
            // leftovers from the removed Margy account/sync feature
            File(ctx.filesDir, "margy.token").delete()
            File(ctx.filesDir, "sync.json").delete()
            val protected = savedAttachments()
            val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
            for (dir in listOf(File(ctx.cacheDir, "attachments"), File(ctx.cacheDir, "camera"), File(engine.home, ".cache/phone-screens"))) {
                dir.listFiles().orEmpty().filter { it.isFile && it.lastModified() < cutoff && it.absolutePath !in protected }.forEach { it.delete() }
            }
        }
        // the local server goes first: opencode is told its address when it starts
        localError = try { local.start(prefs.localContext, 0); null }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            AppLog.w("BOOT", "local.start failed: ${e.message}", e)
            e.message ?: e.toString()
        }
        try {
            engine.start()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PhoneOverlayManager.shutdown()
            AppLog.w("BOOT", "engine.start attempt 1 failed, retrying after 1.5s", e)
            // The previous opencode may still be releasing its database; one clean retry.
            engine.stop()
            delay(1500)
            try {
                engine.start()
            } catch (retry: CancellationException) {
                throw retry
            } catch (retry: Exception) {
                AppLog.e("BOOT", "engine.start attempt 2 failed", retry)
                PhoneOverlayManager.shutdown()
                engineError = retry.message ?: retry.toString()
                return
            }
        }
        engineError = ""
        AppLog.i("BOOT", "engineError=\"\" (UI ready=true) at +${SystemClock.elapsedRealtime() - tBoot}ms BEFORE refreshAll: open=$open msgs=${messages.size} startupChat=${prefs.startupChat} lastSession=${prefs.lastSession}")
        updateService()
        listener = viewModelScope.launch { listen() }
        open?.let { id ->
            historyLoading = messages.isEmpty()
            viewModelScope.launch { guard { loadMessages(id) } }
        }
        val previousList = sessionsVersion
        val initialQuery = locationQuery()
        refreshAll { if (sessionsVersion != previousList) warmHistory() }
        if (initialQuery != locationQuery()) refreshLocation()
        AppLog.i("BOOT", "refreshAll() done at +${SystemClock.elapsedRealtime() - tBoot}ms: sessions=${sessions.size} models=${models.size} asks=${asks.size} forms=${forms.size} curOpen=$open msgs=${messages.size}")
        // Launch policy was applied before the first frame. Never undo a notification,
        // user navigation or a send that happened while the engine was starting.
        val current = open ?: return
        if (sessionsVersion != previousList && session(current) == null && sending[current] != true) {
            openSession(null)
        } else {
            guard { loadAsks(); loadQueue(current) }
        }
    }

    private fun warmHistory() {
        // Warm only the most recent idle chats, sequentially, without waiting for the model catalog.
        val recent = sessions.filter { it.parent == null && it.id != open }.take(4)
        viewModelScope.launch {
            for (s in recent) {
                delay(250)
                if (!ready) break
                if (open == s.id || busy[s.id] == true || session(s.id) == null || history[s.id] != null) continue
                try { readHistory(s.id) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { AppLog.w("SESS", "History prefetch failed", e) }
            }
        }
    }

    fun restart() {
        if (restarting) return
        restarting = true
        engineGeneration++
        notice = null
        refetchMessages?.cancel()
        history.clear()
        PhoneOverlayManager.shutdown()
        AppLog.i("BOOT", "Brain.restart() called: open=$open engineStopped=$engineStopped busy=${busy.filterValues { it }.keys}")
        bootJob?.cancel()
        engineStopped = false
        listener?.cancel()
        engineError = null
        updateService()
        bootJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { engine.stop(); local.stop() }
                boot()
            } finally { restarting = false }
        }
    }

    fun stopEngine() {
        engineGeneration++
        restarting = false
        PhoneOverlayManager.shutdown()
        AppLog.i("BOOT", "Brain.stopEngine() called: open=$open busy=${busy.filterValues { it }.keys}")
        bootJob?.cancel()
        bootJob = null
        listener?.cancel()
        listener = null
        terminals.toList().forEach { closeTerminal(it) }
        downloadJobs.values.forEach { it.cancel() }
        downloadJobs.clear()
        downloads.clear()
        busy.clear()
        engineError = tr("Движок остановлен. Нажмите «Ещё раз», чтобы запустить снова.", "Engine stopped. Tap 'Retry' to start again.")
        engineStopped = true
        updateService()
        viewModelScope.launch { withContext(Dispatchers.IO) { engine.stop(); local.stop() } }
    }

    fun engineTimedOut() {
        PhoneOverlayManager.shutdown()
        AppLog.w("BOOT", "Brain.engineTimedOut() open=$open")
        busy.clear()
        engineError = tr("Android остановил фоновый режим. Откройте приложение.", "Android stopped the background service. Open the app.")
        engineStopped = true
        updateService()
    }

    fun close() {
        PhoneOverlayManager.release()
        terminals.toList().forEach { it.close() }
        viewModelScope.cancel()
        engine.stop()
        local.stop()
    }

    private suspend fun guard(background: Boolean = false, block: suspend () -> Unit) {
        val generation = engineGeneration
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e("ERR", "guard caught exception (open=$open)", e)
            if (generation == engineGeneration && ready && !background) notice = e.message ?: e.toString()
        }
    }

    suspend fun refreshAll() = refreshAll {}

    private suspend fun refreshAll(afterSessions: () -> Unit) = coroutineScope {
        launch { guard(background = true) { loadSessions(); loadActivity() }; afterSessions() }
        launch { guard(background = true) { loadProviders() } }
        launch { guard(background = true) { loadAsks() } }
        launch { guard(background = true) { loadAgents() } }
    }

    private fun newChatFolder() = draft(null).folder.takeIf { it.isNotBlank() }?.let { File(it) }
        ?: activeProject?.takeIf { it.isNotBlank() }?.let { File(it) } ?: folder()

    fun locationQuery(directory: String = session()?.directory ?: newChatFolder().absolutePath) = "?location[directory]=${Api.enc(directory)}"

    // History is still readable after a project folder is removed. Only the
    // read-only catalog falls back to the workspace, never commands or edits.
    private fun catalogQuery(): String {
        val directory = session()?.directory ?: newChatFolder().absolutePath
        return locationQuery(if (File(directory).isDirectory) directory else engine.workspace.absolutePath)
    }

    suspend fun loadAgents() {
        val query = catalogQuery()
        val nextAgents = api.get("/api/agent$query").getJSONArray("data").objects()
        val nextCommands = api.get("/api/command$query").getJSONArray("data").objects()
        if (query == catalogQuery()) {
            agents = nextAgents
            commands = nextCommands
        }
    }

    private fun applyCatalog(config: JSONObject, connections: List<Integration>, fetched: List<Model>?, selected: Model?) {
        val providers = config.optJSONObject("providers") ?: JSONObject()
        val custom = providers.customProviderIds()
        val removed = customProviders - custom
        disabledProviders = config.disabledProviderIds()
        customProviders = custom
        val builtIns = connections.filter { it.id !in removed && it.id !in custom }
        integrations = (builtIns + custom.map { id ->
            val old = connections.firstOrNull { it.id == id }
            Integration(id, providers.optJSONObject(id)?.str("name") ?: id,
                old?.methods.orEmpty(), old?.connections.orEmpty())
        }).sortedBy { it.name.lowercase() }
        val localId = com.opencode.engine.Local.PROVIDER
        val installed = local.installed().toSet()
        val available = integrations.mapTo(mutableSetOf(localId)) { it.id }
        val order = prefs.modelOrder.mapValues { (_, ids) -> ids.withIndex().associate { it.value to it.index } }
        models = catalogModels(models, fetched, selected, providers, available, disabledProviders)
            .filterNot { it.provider == localId && it.id !in installed }
            .sortedWith(compareBy<Model> { it.provider }
                .thenBy { m -> order[m.provider]?.get(m.id) ?: Int.MAX_VALUE }
                .thenByDescending { it.released }.thenBy { it.name.lowercase() })
        val nextOrder = models.groupBy { it.provider }.mapValues { entry -> entry.value.map { it.id } }
        defaultModel = (if (fetched == null) defaultModel else selected?.ref)?.takeIf { model(it) != null }
        fun keep(ref: String) = ref.substringBefore('/') !in removed &&
            (ref.substringBefore('/') !in custom || model(ref) != null)
        val next = prefs.copy(modelOrder = nextOrder, model = prefs.model?.takeIf(::keep),
            favourites = prefs.favourites.filter(::keep), recent = prefs.recent.filter(::keep),
            variants = prefs.variants.filterKeys(::keep))
        if (prefs != next) update { next }
    }

    suspend fun loadProviders() = providersLock.withLock {
        if (reloadPending) return@withLock
        val revision = configRevision
        val query = catalogQuery()
        val connections = api.get("/api/integration$query").getJSONArray("data").objects().map { Integration.from(it) }
        val raw = api.get("/api/model$query").getJSONArray("data")
        val fetched = withContext(Dispatchers.IO) { raw.objects().map { Model.from(it) } }
        val selected = api.get("/api/model/default$query").optJSONObject("data")?.let { Model.from(it) }
        val config = readConfig()
        if (revision != configRevision || query != catalogQuery()) return@withLock
        applyCatalog(config, connections, fetched, selected)
        cacheLock.withLock {
            if (revision == configRevision) {
                val refs = models.mapTo(hashSetOf()) { it.ref }
                withContext(Dispatchers.IO) {
                    runCatching {
                        val kept = raw.objects().filter { "${it.str("providerID")}/${it.str("id")}" in refs }
                        modelsCache.writeText(JSONArray(kept).toString())
                    }.onFailure { AppLog.w("BOOT", "Cannot cache models", it) }
                }
            }
        }
    }

    private suspend fun loadSessions() = sessionsLock.withLock {
        val raw = api.get("/api/session").getJSONArray("data")
        val list = raw.objects()
            .map { Session.from(it) }
        val updated = list.associate { it.id to it.updated }
        for (old in sessions) {
            if (old.updated != updated[old.id] && old.id != open) history.invalidate(old.id)
        }
        sessionsVersion++
        sessions = list.sortedByDescending { it.updated }
        AppLog.d("SESS", "loadSessions count=${list.size} open=$open")
        val ids = list.mapTo(HashSet()) { it.id }
        busy.keys.retainAll(ids)
        sending.keys.retainAll(ids)
        lastActivity.keys.retainAll(ids)
        queue.keys.retainAll(ids)
        for (s in list) if (s.id !in busy) busy[s.id] = s.busy
        updateService()
        withContext(Dispatchers.IO) { runCatching { sessionsCache.writeText(raw.toString()) } }
    }

    private suspend fun loadActivity() = activityLock.withLock {
        val before = lastActivity.toMap()
        val active = api.get("/api/session/active").getJSONObject("data")
        for (id in busy.keys.toSet() + active.keys().asSequence().toSet()) {
            if (!canReconcileActivity(sending[id] == true, before[id], lastActivity[id])) continue
            val was = busy[id] == true
            val now = active.has(id)
            if (was != now) AppLog.d("SESS", "loadActivity busy[$id]: $was -> $now")
            if (was != now) {
                history.invalidate(id)
                if (id == open) soonMessages(settled = !now)
            }
            if (was && !now) PhoneOverlayManager.finishSession(id)
            busy[id] = now
            lastActivity[id] = SystemClock.elapsedRealtime()
        }
        updateService()
    }

    private suspend fun loadQueue(id: String) = queueLock.withLock {
        try {
            queue[id] = api.get("/api/session/$id/inbox").getJSONArray("data").objects().filter { it.str("type") == "user" }
        } catch (e: com.opencode.engine.ApiError) {
            // The final execution event can arrive just before deletion.
            if (e.code != 404) throw e
            queue.remove(id)
        }
    }

    /** Removes a queued message from the server and hands it back so the composer can restore it. */
    fun takeQueued(id: String, item: JSONObject, onTaken: (JSONObject) -> Unit) = viewModelScope.launch {
        guard {
            api.delete("/api/session/$id/inbox/${item.getString("id")}")
            loadQueue(id)
            onTaken(item)
        }
    }

    private suspend fun readHistory(id: String) = history.read(id, fetch = {
        val start = SystemClock.elapsedRealtime()
        val list = withContext(Dispatchers.IO) {
            api.get("/api/session/$id/message?limit=200").getJSONArray("data").objects()
                .mapNotNull { Message.from(it, ::attachment) }.asReversed()
        }
        AppLog.d("SESS", "history($id) count=${list.size} ms=${SystemClock.elapsedRealtime() - start}")
        list
    }, retain = { busy[id] != true })

    private suspend fun loadMessages(id: String, force: Boolean = true) {
        if (force) history.invalidate(id)
        try {
            val list = readHistory(id) ?: return
            if (open == id) messages = list
        } catch (e: Exception) {
            if (open == id && e !is CancellationException) historyLoading = false
            throw e
        }
        if (open == id) historyLoading = false
    }

    /** The picture itself when it is still on the phone, else its bytes from opencode written to the cache once. */
    private fun attachment(message: String, index: Int, f: JSONObject): String? {
        f.optJSONObject("source")?.str("uri")?.takeIf { it.startsWith("file://") }?.removePrefix("file://")
            ?.let { if (File(it).exists()) return it }
        val data = f.str("data") ?: return null
        val name = f.str("name")?.substringAfterLast('/')?.substringAfterLast('\\')?.take(100)
            ?: "attachment." + (android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(f.str("mime").orEmpty()) ?: "bin")
        val out = File(ctx.cacheDir, "attachments/${message.replace(Regex("[^a-zA-Z0-9_-]"), "_")}_${index}_${name.replace(Regex("[\\p{Cntrl}]"), "_")}")
        if (!out.exists()) runCatching {
            out.parentFile?.mkdirs()
            out.writeBytes(android.util.Base64.decode(data, android.util.Base64.DEFAULT))
        }
        if (out.exists()) out.setLastModified(System.currentTimeMillis())
        return out.absolutePath.takeIf { out.exists() }
    }

    private suspend fun loadAsks() = asksLock.withLock {
        val directories = (sessions.filter { busy[it.id] == true || it.id == open }.mapNotNull { it.directory } + folder().absolutePath).distinct()
        val permissions = mutableListOf<Ask>()
        val pending = mutableListOf<JSONObject>()
        for (directory in directories) {
            if (!File(directory).isDirectory) continue
            permissions += api.get("/api/permission/request${locationQuery(directory)}").optJSONArray("data").objects().map { Ask.from(it) }
            pending += api.get("/api/form${locationQuery(directory)}").optJSONArray("data").objects()
        }
        asks = permissions.distinctBy { it.id }
        forms = pending.distinctBy { it.str("id") }
        PhoneOverlayManager.waitingForUser((asks.map { it.session } + forms.mapNotNull { it.str("sessionID") }).toSet())
        val formIds = forms.mapNotNull { it.str("id") }.toSet()
        hiddenForms.keys.retainAll(formIds)
        formAnswers.keys.retainAll(formIds)
        updateService()
    }

    private fun soonMessages(settled: Boolean = false) {
        val id = open ?: return
        refetchMessages?.cancel()
        refetchMessages = viewModelScope.launch {
            delay(120)
            guard { loadMessages(id) }
            // once a turn is over the stored messages hold everything that streamed
            if (settled && open == id && busy[id] != true) clearLive()
        }
    }

    private fun soonSessions() {
        refetchSessions?.cancel()
        refetchSessions = viewModelScope.launch {
            delay(300)
            guard { loadSessions() }
        }
    }

    private val eventChannel = Channel<JSONObject>(Channel.UNLIMITED)

    /** opencode's event stream: deltas go straight to the screen, anything lasting triggers a re-read. */
    private suspend fun listen() {
        val worker = viewModelScope.launch {
            for (e in eventChannel) runCatching { onEvent(e) }
        }
        try {
            while (true) {
                try {
                    api.events { e -> eventChannel.trySend(e) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.w("SSE", "events() disconnected/failed: ${e.javaClass.simpleName}: ${e.message}")
                }
                history.clear()
                delay(1000)
                if (!engine.running) {
                    val tail = tailOf(engine.log, 1200)
                    AppLog.e("ENGINE", "opencode died while listening: $tail")
                    PhoneOverlayManager.shutdown()
                    engineError = tr("opencode остановился", "opencode stopped") + "\n" + tail
                    return
                }
                updateService()
                guard(background = true) { loadSessions(); loadActivity(); loadAsks(); open?.let { loadQueue(it) } }
                soonMessages()
            }
        } finally {
            worker.cancel()
        }
    }

    private fun onEvent(e: JSONObject) {
        val type = e.str("type") ?: return
        val data = e.optJSONObject("data") ?: JSONObject()
        val sid = data.str("sessionID")
        if (type != "session.text.delta" && type != "session.reasoning.delta") {
            AppLog.d("SSE", "event type=$type sid=$sid open=$open")
        }
        if (sid != null && type.startsWith("session.")) lastActivity[sid] = SystemClock.elapsedRealtime()
        val changesHistory = type.startsWith("session.") && !type.startsWith("session.inbox.") &&
            type !in setOf("session.created", "session.renamed", "session.model.selected", "session.moved",
                "session.text.delta", "session.reasoning.delta")
        if (sid != null && changesHistory) history.invalidate(sid)
        when {
            type == "session.text.delta" || type == "session.reasoning.delta" -> {
                if (sid != open) return
                val message = data.str("assistantMessageID") ?: return
                val reasoning = type == "session.reasoning.delta"
                val ordinal = data.optInt("ordinal")
                val delta = data.str("delta") ?: ""
                queueLive(message, reasoning, ordinal, delta)
                return
            }
            type == "session.execution.started" && sid != null -> { busy[sid] = true; updateService() }
            type.startsWith("session.execution.") && sid != null -> {
                PhoneOverlayManager.finishSession(sid)
                busy[sid] = false
                updateService()
                soonSessions()
                viewModelScope.launch { guard(background = true) { loadQueue(sid) } }
                if (sid == open) { soonMessages(settled = true); return }
            }
            type.startsWith("session.inbox.") && sid != null -> {
                viewModelScope.launch { guard(background = true) { loadQueue(sid) } }
            }
            type == "session.deleted" && sid != null -> {
                queue.remove(sid)
                if (sid == open) openSession(null)
                soonSessions()
                return
            }
            type == "session.created" || type == "session.renamed" ||
                type == "session.model.selected" || type == "session.moved" -> soonSessions()
            type.startsWith("permission.") || type.startsWith("form.") || type.startsWith("session.form") -> {
                viewModelScope.launch { guard(background = true) { loadAsks() } }
            }
            type.startsWith("integration.") || type.startsWith("credential.") || type.startsWith("config.") ||
                type.startsWith("provider.") || type.startsWith("model.") || type.startsWith("catalog.") -> {
                catalogRefresh?.cancel()
                catalogRefresh = viewModelScope.launch { delay(200); guard(background = true) { loadProviders() } }
            }
        }
        if (sid != null && sid == open && changesHistory) soonMessages()
    }

    private fun updateService() {
        onState(this)
    }

    fun downloadModel(id: String, urls: List<String>) {
        if (id in downloadJobs) return
        downloadError = null
        downloads[id] = 0f
        updateService()
        downloadJobs[id] = viewModelScope.launch {
            try {
                var updated = 0L
                local.download(id, urls) { done, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - updated >= 200 || done == total) {
                        updated = now
                        downloads[id] = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                    }
                }
                localRevision++
                localRefresh?.cancel()
                localRefresh = viewModelScope.launch {
                    // Completing a download must not interrupt an answer in another chat.
                    while (busy.values.any { it } || sending.values.any { it } || creating) delay(1000)
                    restart()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { kotlin.coroutines.coroutineContext.ensureActive(); downloadError = e.message ?: e.toString() }
            finally { downloads.remove(id); downloadJobs.remove(id); updateService() }
        }
    }

    fun cancelDownload(id: String) {
        downloadJobs[id]?.cancel()
        viewModelScope.launch(Dispatchers.IO) { local.cancelDownload(id) }
    }

    fun removeLocalModel(id: String) {
        val ref = "${com.opencode.engine.Local.PROVIDER}/$id"
        val used = currentModel()?.ref == ref || defaultModel == ref || sessions.any { it.model == ref }
        local.remove(id)
        localRevision++
        models = models.filterNot { it.ref == ref }
        if (defaultModel == ref) defaultModel = null
        viewModelScope.launch {
            cacheLock.withLock { withContext(Dispatchers.IO) {
                runCatching {
                    // keep the raw API objects: Model.json() would drop variants, images and cost
                    val cached = org.json.JSONArray(modelsCache.readText())
                    val kept = org.json.JSONArray()
                    for (i in 0 until cached.length()) {
                        val o = cached.optJSONObject(i) ?: continue
                        if (o.str("providerID") == com.opencode.engine.Local.PROVIDER && o.str("id") == id) continue
                        kept.put(o)
                    }
                    modelsCache.writeText(kept.toString())
                }
            } }
            // Deleting a file must not interrupt an answer in another chat.
            while (busy.values.any { it } || sending.values.any { it } || creating) delay(1000)
            if (used) restart()
        }
    }

    fun currentContextTokens(): Long {
        val compactionIndex = messages.indexOfLast { it.role == "compaction" && it.done }
        if (compactionIndex >= 0) {
            val postAssistant = messages.subList(compactionIndex + 1, messages.size)
                .lastOrNull { it.role == "assistant" && it.tokensIn > 0 }
            if (postAssistant != null) {
                return postAssistant.tokensIn + postAssistant.tokensCacheRead + postAssistant.tokensCacheWrite
            }
            val comp = messages[compactionIndex]
            val summaryTokens = (comp.text.length / 3.5).toLong().coerceAtLeast(300L)
            val postUserTokens = messages.subList(compactionIndex + 1, messages.size)
                .filter { it.user }
                .sumOf { (it.text.length / 3.5).toLong().coerceAtLeast(10L) }
            return summaryTokens + postUserTokens + 600L
        }
        val lastAssistant = messages.lastOrNull { it.role == "assistant" && it.tokensIn > 0 } ?: return 0L
        return lastAssistant.tokensIn + lastAssistant.tokensCacheRead + lastAssistant.tokensCacheWrite
    }

    private fun clearLive() {
        liveFlush?.cancel()
        liveFlush = null
        livePending.clear()
        live.clear()
    }

    private fun queueLive(message: String, reasoning: Boolean, ordinal: Int, delta: String) {
        val key = LiveKey(message, reasoning, ordinal)
        livePending[key] = (livePending[key] ?: "") + delta
        if (liveFlush?.isActive == true) return
        liveFlush = viewModelScope.launch {
            delay(70)
            for ((k, text) in livePending) {
                val at = live.indexOfFirst { it.message == k.message && it.reasoning == k.reasoning && it.ordinal == k.ordinal }
                if (at < 0) live += Live(k.message, k.reasoning, k.ordinal, text)
                else live[at] = Live(k.message, k.reasoning, k.ordinal, live[at].text + text)
            }
            livePending.clear()
        }
    }

    /** The open chat's messages with whatever is still streaming laid over them. */
    fun shown(): List<Message> {
        if (live.isEmpty()) return messages
        val byMessage = live.toList().groupBy { it.message }
        fun part(l: Live): Part = if (l.reasoning) Part.Reasoning(l.text, 0) else Part.Text(l.text)
        val out = messages.map { m ->
            val pieces = byMessage[m.id] ?: return@map m
            val parts = m.parts.toMutableList()
            for (l in pieces) {
                // the ordinal-th stored part of the same kind, if opencode has kept it already
                val same = parts.withIndex().filter { (_, p) -> if (l.reasoning) p is Part.Reasoning else p is Part.Text }
                val stored = same.getOrNull(l.ordinal)
                if (stored == null) parts += part(l)
                else {
                    val old = when (val p = stored.value) { is Part.Text -> p.text; is Part.Reasoning -> p.text; else -> "" }
                    if (old.length < l.text.length) parts[stored.index] = part(l)
                }
            }
            Message(m.id, m.role, parts = parts, model = m.model, error = m.error, tokensIn = m.tokensIn,
                tokensOut = m.tokensOut, done = m.done)
        }.toMutableList()
        for ((id, pieces) in byMessage) if (out.none { it.id == id }) {
            out += Message(id, "assistant", parts = pieces.map { part(it) }, done = false)
        }
        return out
    }

    // ---- models ----

    fun model(ref: String?) = models.firstOrNull { it.ref == ref }

    fun providerName(id: String) = if (id == com.opencode.engine.Local.PROVIDER) tr("На телефоне", "On the phone")
        else integrations.firstOrNull { it.id == id }?.name ?: id

    fun session(id: String? = open) = sessions.firstOrNull { it.id == id }

    fun isModelAvailable(m: Model?): Boolean = m != null && m.enabled && m.provider !in disabledProviders

    fun currentModel(): Model? = session()?.model?.let { model(it)?.takeIf { m -> isModelAvailable(m) } }
        ?: model(prefs.model)?.takeIf { isModelAvailable(it) }
        ?: model(defaultModel)?.takeIf { isModelAvailable(it) }
        ?: models.firstOrNull { isModelAvailable(it) }

    fun variantOf(m: Model) = prefs.variants[m.ref]?.takeIf { it in m.variants } ?: ""

    fun update(change: (Prefs) -> Prefs) {
        val prev = prefs
        prefs = change(prev)
        if (prev.startupChat != prefs.startupChat || prev.lastSession != prefs.lastSession ||
            prev.phoneControl != prefs.phoneControl || prev.permissionMode != prefs.permissionMode ||
            prev.model != prefs.model || prev.folder != prefs.folder || prev.alpineRoot != prefs.alpineRoot ||
            prev.language != prefs.language || prev.theme != prefs.theme) {
            AppLog.i("PREFS", "update: startupChat=${prev.startupChat}->${prefs.startupChat} last=${prev.lastSession}->${prefs.lastSession} phone=${prev.phoneControl}->${prefs.phoneControl} perm=${prev.permissionMode}->${prefs.permissionMode} model=${prev.model}->${prefs.model} folder='${prev.folder}'->'${prefs.folder}'")
        }
        Lang.mode = prefs.language
        val now = prefs
        viewModelScope.launch { prefsLock.withLock { withContext(Dispatchers.IO) {
            runCatching { Prefs.save(ctx, now) }.onFailure { AppLog.e("PREFS", "Prefs.save failed", it) }
        } } }
    }

    private fun ref(m: Model) = jsonOf("id" to m.id, "providerID" to m.provider, "variant" to variantOf(m).ifEmpty { null })

    fun pick(m: Model) {
        update { it.copy(model = m.ref, recent = (listOf(m.ref) + it.recent.filter { r -> r != m.ref }).take(8)) }
        val id = open ?: return
        viewModelScope.launch { guard { api.post("/api/session/$id/model", jsonOf("model" to ref(m))); loadSessions() } }
    }

    fun setVariant(m: Model, v: String) {
        update { it.copy(variants = if (v.isEmpty()) it.variants - m.ref else it.variants + (m.ref to v)) }
        val id = open ?: return
        if (session()?.model == m.ref) viewModelScope.launch { guard { api.post("/api/session/$id/model", jsonOf("model" to ref(m))) } }
    }

    fun isLocal(m: Model) = m.provider == com.opencode.engine.Local.PROVIDER

    /** opencode's own agent with tools, or the plain chat for models on the phone unless asked otherwise. */
    fun agentFor(m: Model) = session()?.agent ?: if (isLocal(m) && !prefs.localTools) "chat" else prefs.agent

    fun toggleProvider(id: String, on: Boolean) {
        viewModelScope.launch { guard { setProviderEnabled(id, on) } }
    }

    fun toggleModel(provider: String, model: String, on: Boolean) {
        viewModelScope.launch { guard { setModelEnabled(provider, model, on) } }
    }

    fun pickAgent(id: String) {
        update { it.copy(agent = id, localTools = id != "chat") }
        val sid = open ?: return
        viewModelScope.launch { guard { api.post("/api/session/$sid/agent", jsonOf("agent" to id)); loadSessions() } }
    }

    fun rootSession(id: String?): String? {
        var current = id ?: return null
        val seen = mutableSetOf<String>()
        while (seen.add(current)) current = session(current)?.parent ?: return current
        return id
    }

    fun setLocalTools(on: Boolean) {
        update { it.copy(localTools = on) }
        val id = open ?: return
        val m = currentModel() ?: return
        viewModelScope.launch { guard { api.post("/api/session/$id/agent", jsonOf("agent" to agentFor(m))); loadSessions() } }
    }

    fun favourite(m: Model) = update {
        it.copy(favourites = if (m.ref in it.favourites) it.favourites - m.ref else it.favourites + m.ref)
    }

    // ---- chats ----

    suspend fun moveSession(id: String, directory: String) {
        check(busy[id] != true) { tr("Сначала остановите ответ", "Stop the answer first") }
        val folder = if (directory.isBlank()) engine.workspace else File(directory)
        check(folder.isAbsolute) { tr("Укажите полный путь к папке", "Use an absolute directory path") }
        check(directory.isBlank() || folder.path.startsWith(ctx.filesDir.path) || filesGranted) {
            tr("Нужен доступ ко всем файлам", "All-files access is required")
        }
        withContext(Dispatchers.IO) {
            check(folder.isDirectory || folder.mkdirs()) { tr("Папка недоступна", "Directory is unavailable") }
        }
        api.post("/api/session/$id/move", jsonOf("directory" to folder.absolutePath))
        loadSessions()
        if (open == id) {
            activeProject = folder.absolutePath
            refreshLocation()
        }
    }

    fun openSession(id: String?) {
        val caller = Throwable().stackTrace.drop(1).firstOrNull {
            it.className.startsWith("com.opencode") && it.methodName != "openSession"
        }?.let { "${it.fileName}:${it.lineNumber} ${it.methodName}" } ?: "unknown"
        AppLog.i("NAV", "openSession($id) prevOpen=$open prevMsgs=${messages.size} prevLive=${live.size} startupChat=${prefs.startupChat} screens=${screens.toList()} caller=$caller")
        val previousLocation = catalogQuery()
        refetchMessages?.cancel()
        open = id
        update { it.copy(lastSession = id) }
        val cached = id?.let { history[it] }
        messages = cached.orEmpty()
        historyLoading = id != null && cached == null
        clearLive()
        updateService()
        if (!ready) return
        if (id != null) {
            session(id)?.directory?.takeIf { File(it).isDirectory }?.let { activeProject = it }
            if (cached == null) viewModelScope.launch { guard { loadMessages(id, force = false) } }
            else AppLog.d("SESS", "history($id) cache hit")
            viewModelScope.launch { guard(background = true) { loadQueue(id) } }
        }
        if (catalogQuery() != previousLocation) refreshLocation()
        else viewModelScope.launch { guard(background = true) { loadAsks() } }
    }

    fun refreshLocation() {
        if (!ready) return
        viewModelScope.launch { guard(background = true) { loadProviders() } }
        viewModelScope.launch { guard(background = true) { loadAgents() } }
        viewModelScope.launch { guard(background = true) { loadAsks() } }
    }

    fun rename(s: Session, title: String) = viewModelScope.launch {
        guard { api.call("PATCH", "/api/session/${s.id}", jsonOf("title" to title.trim())); loadSessions() }
    }

    fun delete(s: Session) = viewModelScope.launch {
        guard {
            api.delete("/api/session/${s.id}")
            history.invalidate(s.id)
            queue.remove(s.id)
            busy.remove(s.id)
            if (open == s.id) openSession(null)
            loadSessions()
        }
    }

    fun send(text: String, pictures: List<String>, onSent: () -> Unit = {}) {
        if (session()?.parent != null) return
        val m = currentModel()
        val value = text.trim()
        val shell = value.startsWith("!")
        if (m == null && !shell) return
        val target = open
        val selectedSkills = draft(target).skills.toList()
        val selectedAgents = draft(target).agents.toList()
        if (creating || (target != null && sending[target] == true)) return
        if (target == null) creating = true else sending[target] = true
        AppLog.i("CHAT", "send target=$target shell=$shell pics=${pictures.size} model=${m?.ref} textLen=${value.length}")
        viewModelScope.launch {
            var id = target
            try { guard {
                if (id == null) {
                    val chosen = newChatFolder()
                    if (!chosen.isDirectory) check(withContext(Dispatchers.IO) { chosen.mkdirs() }) {
                        tr("Не удалось создать папку ${chosen.absolutePath}. Проверьте разрешение «Доступ ко всем файлам».",
                            "Could not create ${chosen.absolutePath}. Check the all-files permission.")
                    }
                    val dir = chosen
                    id = api.post("/api/session", jsonOf("model" to m?.let { ref(it) }, "agent" to (m?.let { agentFor(it) } ?: prefs.agent),
                        "location" to jsonOf("directory" to dir.absolutePath))).getJSONObject("data").getString("id")
                } else if (m != null && (session(id)?.model != m.ref || session(id)?.variant.orEmpty() != variantOf(m))) {
                    api.post("/api/session/$id/model", jsonOf("model" to ref(m)))
                }
                sending[id] = true
                val body = promptBody(value, pictures, selectedSkills, selectedAgents)
                when {
                    shell -> api.post("/api/session/$id/shell", jsonOf("command" to value.drop(1).trim()))
                    value.startsWith("/") && commands.any { it.str("name") == value.drop(1).substringBefore(' ').substringBefore('\n') } -> {
                        val name = value.drop(1).substringBefore(' ').substringBefore('\n')
                        body.put("name", name).put("text", value.drop(name.length + 1).trimStart())
                        api.post("/api/session/$id/command", body)
                    }
                    else -> prompt(id, value, pictures, selectedSkills, selectedAgents)
                }
                draft(target).skills.clear(); draft(target).agents.clear()
                onSent()
                saveDraft(target)
                if (target == null && open == target) {
                    AppLog.i("CHAT", "send created session $id -> switching open null->$id")
                    open = id
                    update { it.copy(lastSession = id) }
                    messages = emptyList()
                    clearLive()
                }
                loadQueue(id)
                loadSessions()
                loadMessages(id)
            } } finally {
                id?.let { sending.remove(it) }
                creating = false
                guard { loadActivity() }
            }
        }
    }

    private fun promptBody(text: String, pictures: List<String>, skills: List<String>, agents: List<String>): JSONObject {
        val files = JSONArray()
        for (p in pictures) files.put(jsonOf("uri" to "file://$p", "name" to File(p).name))
        return jsonOf("text" to text.trim(), "files" to files.takeIf { it.length() > 0 }, "delivery" to "queue",
            "skills" to JSONArray(skills.map { jsonOf("id" to it) }), "agents" to JSONArray(agents.map { jsonOf("name" to it) }))
    }

    private suspend fun prompt(id: String, text: String, pictures: List<String>, skills: List<String> = emptyList(), agents: List<String> = emptyList()) {
        busy[id] = true
        lastActivity[id] = SystemClock.elapsedRealtime()
        updateService()
        api.post("/api/session/$id/prompt", promptBody(text, pictures, skills, agents))
    }

    fun stop() {
        val id = open ?: return
        stopSession(id)
    }

    fun stopSession(id: String) {
        PhoneOverlayManager.finishSession(id)
        viewModelScope.launch { guard {
            api.post("/api/session/$id/interrupt")
            busy[id] = false
            updateService()
            loadActivity()
            loadAsks()
        } }
    }

    /** Rolls the chat back to before a message of the person's, then sends it again, changed or not. */
    fun resumeSession(id: String) = viewModelScope.launch {
        if (session(id)?.parent != null) return@launch
        guard {
            val next = api.get("/api/session/$id/inbox").optJSONArray("data")?.optJSONObject(0)?.str("id")
            if (next != null) api.call("PATCH", "/api/session/$id/inbox/$next", jsonOf("delivery" to "steer"))
            else api.post("/api/session/$id/prompt", jsonOf("text" to tr("Продолжи", "Continue"), "delivery" to "queue"))
            loadActivity()
        }
    }

    suspend fun forkSession(id: String) {
        val made = api.post("/api/session/$id/fork").getJSONObject("data").getString("id")
        loadSessions(); openSession(made)
    }

    suspend fun compactSession(id: String) {
        val request = api.post("/api/session/$id/compact").getJSONObject("data").getString("id")
        // The inbox ID is also the ID of the projected compaction message.
        val complete = kotlinx.coroutines.withTimeoutOrNull(180_000) {
            while (true) {
                delay(900)
                val message = try {
                    api.get("/api/session/$id/message/$request").getJSONObject("data")
                } catch (e: com.opencode.engine.ApiError) {
                    if (e.code == 404) continue
                    throw e
                }
                when (message.str("status")) {
                    "completed" -> return@withTimeoutOrNull true
                    "failed" -> error(message.optJSONObject("error")?.str("message")
                        ?: tr("Сжатие завершилось с ошибкой", "Compaction failed"))
                }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }
        loadMessages(id); loadActivity()
        check(complete == true) { tr("Запрос принят, сжатие ещё не подтверждено", "Request accepted, compaction not yet confirmed") }
    }
    suspend fun stageRevert(id: String, message: String) { api.post("/api/session/$id/revert/stage", jsonOf("messageID" to message)); loadMessages(id); loadSessions() }
    suspend fun clearRevert(id: String) { api.delete("/api/session/$id/revert"); loadMessages(id); loadSessions() }
    suspend fun commitRevert(id: String) { api.post("/api/session/$id/revert/commit"); loadMessages(id); loadSessions() }

    fun resend(user: Message, text: String = user.text, pictures: List<String> = user.files) {
        val id = open ?: return
        if (session(id)?.parent != null) return
        if (busy[id] == true || sending[id] == true) return
        sending[id] = true
        viewModelScope.launch {
            try { guard {
                api.post("/api/session/$id/revert/stage", jsonOf("messageID" to user.id))
                api.post("/api/session/$id/revert/commit")
                clearLive()
                prompt(id, text, pictures.filter { File(it).exists() })
                loadMessages(id)
            } } finally { sending.remove(id); guard { loadActivity() } }
        }
    }

    fun again() {
        val last = messages.lastOrNull { it.user } ?: return
        resend(last)
    }

    fun reply(ask: Ask, decision: String) = viewModelScope.launch {
        AppLog.i("PERM", "reply ask=${ask.id} action=${ask.action} decision=$decision session=${ask.session}")
        guard {
            api.post("/api/session/${ask.session}/permission/${ask.id}/reply", jsonOf("decision" to decision))
            loadAsks()
        }
    }

    fun answer(form: JSONObject, answer: JSONObject) = settleForm(form, answer)

    fun dismiss(form: JSONObject) = settleForm(form, null)

    private fun settleForm(form: JSONObject, answer: JSONObject?) {
        val id = form.getString("id")
        if (hiddenForms[id] == true) return
        if (answer != null) formAnswers[id] = answer
        formErrors.remove(id)
        hiddenForms[id] = true
        viewModelScope.launch {
            try {
                val path = "/api/session/${form.getString("sessionID")}/form/$id"
                if (answer == null) api.delete(path) else api.post("$path/reply", jsonOf("answer" to answer))
                formAnswers.remove(id)
                guard(background = true) { loadAsks() }
            } catch (e: CancellationException) {
                hiddenForms.remove(id)
                throw e
            } catch (e: Exception) {
                AppLog.e("FORM", "settleForm($id) failed", e)
                formErrors[id] = e.message ?: e.toString()
                hiddenForms.remove(id)
                if (open == form.str("sessionID") && forms.none { it.str("id") == id }) forms = listOf(form) + forms
            }
        }
    }

    // ---- export and import, in opencode's own transfer format ----

    suspend fun exportSession(id: String, to: Uri) {
        val data = api.get("/api/experimental/session/$id/export").getJSONObject("data")
        withContext(Dispatchers.IO) {
            ctx.contentResolver.openOutputStream(to, "wt")!!.use { it.write(data.toString(1).toByteArray()) }
        }
    }

    fun importSession(from: Uri) = viewModelScope.launch {
        guard {
            val text = withContext(Dispatchers.IO) {
                ctx.contentResolver.openInputStream(from)!!.use { it.readBytes().toString(Charsets.UTF_8) }
            }
            val o = JSONObject(text).let { it.optJSONObject("data") ?: it }
            if (!o.has("info") || !o.has("messages")) error(tr("Это не выгрузка диалога opencode", "This isn't an opencode chat export"))
            val body = jsonOf("info" to o.getJSONObject("info"), "messages" to o.getJSONArray("messages"),
                "location" to jsonOf("directory" to folder().absolutePath))
            val made = try {
                api.post("/api/experimental/session/import", body)
            } catch (e: com.opencode.engine.ApiError) {
                if (e.code == 409) error(tr("Этот диалог уже есть в приложении", "This chat is already in the app")) else throw e
            }
            loadSessions()
            made.optJSONObject("data")?.str("id")?.let { openSession(it) }
        }
    }

    // ---- providers ----

    suspend fun connectKey(integration: String, key: String) {
        api.post("/api/integration/${Api.enc(integration)}/connect/key", jsonOf("key" to key.trim()))
        loadProviders()
    }

    suspend fun disconnect(integration: String) {
        val creds = api.get("/api/credential").optJSONArray("data").objects().filter { it.str("integrationID") == integration }
        for (c in creds) api.delete("/api/credential/${Api.enc(c.str("id") ?: continue)}")
        loadProviders()
    }

    /** Starts a sign-in through the browser; returns the attempt (url, instructions, mode). */
    suspend fun oauth(integration: String, method: String?): JSONObject =
        api.post("/api/integration/${Api.enc(integration)}/connect/oauth", jsonOf("methodID" to method)).getJSONObject("data")

    suspend fun oauthStatus(integration: String, attempt: String): String =
        api.get("/api/integration/${Api.enc(integration)}/connect/oauth/${Api.enc(attempt)}").optJSONObject("data")?.str("status") ?: "pending"

    suspend fun oauthComplete(integration: String, attempt: String, code: String) {
        api.post("/api/integration/${Api.enc(integration)}/connect/oauth/${Api.enc(attempt)}/complete", jsonOf("code" to code.trim()))
    }

    /** Tells opencode the person chose Claude Code, once `claude auth login` has gone through. */
    suspend fun connectClaude() {
        api.post("/api/integration/${ClaudeCode.ID}/connect/external", jsonOf("methodID" to ClaudeCode.METHOD))
        // opencode asks Claude Code for its models in the background; they come a few seconds later
        repeat(20) {
            loadProviders()
            if (models.any { it.provider == ClaudeCode.ID }) return
            delay(1500)
        }
    }

    /** opencode's own limits: the Go allowance and Console budgets, when signed in to an opencode account. */
    suspend fun opencodeLimits(): JSONObject? = api.get("/api/experimental/usage/limits").optJSONObject("data")

    // ---- skills and MCP servers ----

    val skillsDir get() = File(engine.config, "skills")

    suspend fun skills(): List<JSONObject> = api.get("/api/skill${locationQuery()}").optJSONArray("data").objects()

    suspend fun mcpServers(): List<JSONObject> = api.get("/api/mcp${locationQuery()}").optJSONArray("data").objects()

    /** A skill from a file: a SKILL.md alone, or a zip with one (and its scripts and references). */
    suspend fun installSkill(uri: Uri, name: String) {
        withContext(Dispatchers.IO) {
            val bytes = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            if (name.endsWith(".zip", true) || (bytes.size > 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte())) {
                val staging = File.createTempFile("skill-", "", ctx.cacheDir).apply { delete(); mkdirs() }
                try {
                    val files = com.opencode.data.unpack(bytes.inputStream(), staging)
                    val skillFile = files.filter { it.name.equals("SKILL.md", true) }
                        .minByOrNull { it.toPath().nameCount }
                        ?: error(tr("В архиве нет SKILL.md", "There's no SKILL.md in the archive"))
                    val root = skillFile.parentFile ?: staging
                    val folderName = if (root != staging) root.name else name.substringBeforeLast('.').ifBlank { "skill" }
                    val safeName = folderName.lowercase().replace(Regex("[^a-z0-9._-]+"), "-")
                    val folder = com.opencode.data.skillFolder(skillsDir, safeName)
                    folder.deleteRecursively()
                    root.copyRecursively(folder, overwrite = true)
                } finally {
                    staging.deleteRecursively()
                }
            } else {
                val text = bytes.toString(Charsets.UTF_8)
                val title = Regex("(?m)^name:\\s*[\"']?([^\"'\\n]+)").find(text)?.groupValues?.get(1)?.trim()
                    ?: name.substringBeforeLast('.').takeIf { it != "SKILL" } ?: "skill"
                val folder = com.opencode.data.skillFolder(skillsDir, title.lowercase().replace(Regex("[^a-z0-9._-]+"), "-"))
                folder.mkdirs()
                File(folder, "SKILL.md").writeText(text)
            }
        }
        reload()
    }

    /** Only the skills that live in the app's own skills folder can be removed from here. */
    fun removable(skillPath: String) = runCatching {
        val file = File(skillPath).canonicalFile
        file.name.equals("SKILL.md", true) && file.parentFile?.parentFile == skillsDir.canonicalFile
    }.getOrDefault(false)

    suspend fun removeSkill(skillPath: String) {
        if (!removable(skillPath)) return
        withContext(Dispatchers.IO) { File(skillPath).parentFile?.deleteRecursively() }
        reload()
    }

    suspend fun readConfig(): JSONObject = withContext(Dispatchers.IO) {
        val text = configFile.takeIf { it.exists() }?.readText().orEmpty()
        if (text.isBlank()) JSONObject().put("\$schema", "https://opencode.ai/config.json")
        else JSONObject(text.lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n"))
    }

    suspend fun addMcp(name: String, server: JSONObject) = editConfig { c ->
        val mcp = c.optJSONObject("mcp") ?: JSONObject().also { c.put("mcp", it) }
        val servers = mcp.optJSONObject("servers") ?: JSONObject().also { mcp.put("servers", it) }
        servers.put(name, server)
    }

    suspend fun saveAgent(id: String, value: JSONObject?) = editConfig { config ->
        require(id.matches(Regex("[a-zA-Z0-9._/-]+")) && !id.contains("..")) { "Invalid agent ID" }
        val agents = config.optJSONObject("agents") ?: JSONObject().also { config.put("agents", it) }
        val current = agents.optJSONObject(id) ?: JSONObject()
        if (value == null) current.put("disabled", true) else {
            value.keys().forEach { key -> current.put(key, value.get(key)) }
            if (!value.has("model")) current.remove("model")
            current.remove("disabled")
        }
        agents.put(id, current)
    }

    suspend fun savePermissions(rules: JSONArray) = editConfig { config ->
        config.put("permissions", rules)
    }

    /** Provider switches live in top-level policies: action provider.use, effect deny. */
    suspend fun setProviderEnabled(id: String, on: Boolean) = editConfig(providerChange = true) { config ->
        val all = config.optJSONArray("policies")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()
        val kept = all.filterNot { it.str("action") == "provider.use" && it.str("resource") == id && it.str("effect") == "deny" }
        val next = if (on) kept else kept + jsonOf("action" to "provider.use", "resource" to id, "effect" to "deny")
        config.put("policies", JSONArray(next))
    }

    suspend fun setModelEnabled(provider: String, model: String, on: Boolean) = editConfig(providerChange = true) { config ->
        val providers = config.optJSONObject("providers") ?: JSONObject().also { config.put("providers", it) }
        val entry = providers.optJSONObject(provider) ?: JSONObject().also { providers.put(provider, it) }
        val models = entry.optJSONObject("models") ?: JSONObject().also { entry.put("models", it) }
        val modelEntry = models.optJSONObject(model) ?: JSONObject().also { models.put(model, it) }
        if (on) modelEntry.remove("disabled") else modelEntry.put("disabled", true)
    }

    suspend fun getCustomProvider(id: String): CustomProviderData? = withContext(Dispatchers.IO) {
        val config = readConfig()
        val prov = config.optJSONObject("providers")?.optJSONObject(id) ?: return@withContext null
        val name = prov.optString("name", id)
        val settings = prov.optJSONObject("settings")
        val baseURL = settings?.optString("baseURL") ?: ""
        val apiKey = settings?.optString("apiKey") ?: ""
        val modelsObj = prov.optJSONObject("models")
        val models = mutableListOf<CustomModelConfig>()
        if (modelsObj != null) {
            for (key in modelsObj.keys()) {
                val m = modelsObj.optJSONObject(key) ?: continue
                val mName = m.optString("name", key)
                val mContext = m.optJSONObject("limit")?.optLong("context")?.takeIf { it > 0 } ?: 131072L
                val mOutput = m.optJSONObject("limit")?.optLong("output")?.takeIf { it > 0 } ?: 8192L
                val mImages = "image" in m.optJSONObject("capabilities")?.optJSONArray("input").strings()
                models.add(CustomModelConfig(key, mName, mContext, mOutput, mImages))
            }
        }
        CustomProviderData(id, name, baseURL, apiKey, models)
    }

    suspend fun saveCustomProvider(id: String, name: String, baseURL: String, key: String, models: List<CustomModelConfig>, oldId: String? = null) = editConfig(providerChange = true) { config ->
        require(id.matches(Regex("[a-zA-Z0-9._-]+"))) { "Invalid provider ID" }
        val uri = runCatching { java.net.URI(baseURL) }.getOrNull()
        require(uri?.scheme in listOf("http", "https") && !uri?.host.isNullOrBlank() &&
            models.isNotEmpty() && models.all { it.id.isNotBlank() && it.context > 0 && it.output > 0 }) { "Invalid base URL or model" }
        require(models.distinctBy { it.id }.size == models.size) { tr("ID моделей должны различаться", "Duplicate model ID") }
        val providers = config.optJSONObject("providers") ?: JSONObject().also { config.put("providers", it) }
        require(id == oldId || (id != com.opencode.engine.Local.PROVIDER && !providers.has(id) && integrations.none { it.id == id })) {
            tr("Этот ID провайдера уже занят", "Provider ID already in use")
        }
        val existingProv = oldId?.let { providers.getJSONObject(it) }
        if (oldId != null && oldId != id) config.removeProviderReferences(oldId, id)
        val existingModels = existingProv?.optJSONObject("models")
        val entries = JSONObject()
        for (m in models) {
            val inputCaps = JSONArray().put("text")
            if (m.images) inputCaps.put("image")
            val entry = existingModels?.optJSONObject(m.id) ?: JSONObject()
            val limit = entry.optJSONObject("limit") ?: JSONObject()
            val caps = entry.optJSONObject("capabilities") ?: jsonOf("tools" to true, "output" to JSONArray().put("text"))
            entry.put("name", m.name.ifBlank { m.id })
                .put("limit", limit.put("context", m.context).put("output", m.output))
                .put("capabilities", caps.put("input", inputCaps))
            entries.put(m.id, entry)
        }
        val provider = existingProv ?: jsonOf("package" to "@opencode/ai/providers/openai-compatible")
        val settings = provider.optJSONObject("settings") ?: JSONObject()
        provider.put("name", name.ifBlank { id })
            .put("settings", settings.put("baseURL", baseURL.trimEnd('/')).put("apiKey", key))
            .put("models", entries)
        providers.put(id, provider)
    }

    fun removeProvider(id: String) {
        viewModelScope.launch {
            guard {
                editConfig(providerChange = true) { config ->
                    require(id in config.getJSONObject("providers").customProviderIds())
                    config.removeProviderReferences(id)
                }
                toast = tr("Провайдер удалён", "Provider deleted")
                // Credentials are separate from the key stored in the custom provider settings.
                disconnect(id)
            }
        }
    }

    suspend fun toggleMcp(name: String, enabled: Boolean) = editConfig { config ->
        val server = config.optJSONObject("mcp")?.optJSONObject("servers")?.optJSONObject(name)
            ?: error(tr("Этот MCP настроен плагином или проектом; измените его конфигурацию", "This MCP is configured by a plugin or project; edit its source configuration"))
        server.put("disabled", !enabled)
    }

    suspend fun removeMcp(name: String) = editConfig { c ->
        c.optJSONObject("mcp")?.let { mcp ->
            mcp.optJSONObject("servers")?.remove(name)
            // Older OpencodeM wrote the V1 flat layout; let users remove those entries too.
            if (mcp.optJSONObject(name)?.has("type") == true) mcp.remove(name)
        }
    }

    // ---- the app's own instructions ----

    private val promptFile get() = File(engine.home, ".config/opencode/app.md")

    /** What the model is told about OpencodeM, kept apart from the person's own AGENTS.md. */
    private fun writePrompt() {
        promptFile.parentFile?.mkdirs()
        val base = ctx.assets.open("app.md").use { it.readBytes().toString(Charsets.UTF_8) }
        val extra = ctx.assets.open(if (linuxActive) "linux.md" else "android.md").use { it.readBytes().toString(Charsets.UTF_8) }
        promptFile.writeText(base + "\n" + extra)
        runtimePlugin.parentFile?.mkdirs()
        ctx.assets.open("margy-runtime.mjs").use { input -> runtimePlugin.outputStream().use { input.copyTo(it) } }
        ctx.assets.open("phone-tools.mjs").use { input -> File(runtimePlugin.parentFile, "phone-tools.mjs").outputStream().use { input.copyTo(it) } }
    }

    private val runtimePlugin get() = File(engine.home, ".config/opencode/runtime-plugin/index.js")

    private fun builtIn(): String {
        val o = jsonOf("instructions" to JSONArray().put(promptFile.absolutePath))
        o.put("plugins", JSONArray().put(jsonOf("package" to runtimePlugin.parentFile!!.absolutePath,
            "options" to jsonOf("appPrompt" to promptFile.absolutePath))))
        local.provider(prefs.localContext)?.let { o.put("providers", jsonOf(com.opencode.engine.Local.PROVIDER to it)) }
        // A plain conversation without tools: opencode then sends ~600 tokens instead of ~6000, which on a
        // phone's processor is the difference between seconds and minutes before the first word.
        o.put("agents", jsonOf("chat" to jsonOf(
            "description" to "Conversation without tools",
            "system" to "You are a helpful chat assistant in OpencodeM on Android. Answer in the user's language. You have no tools in this mode.",
            "mode" to "primary",
            "permissions" to JSONArray().put(jsonOf("action" to "*", "resource" to "*", "effect" to "deny")),
        )))
        return o.toString()
    }

    // ---- root ----

    /** Whether su is present on the device. */
    val hasSu: Boolean get() = File("/system/bin/su").exists() || File("/system/xbin/su").exists()

    /** Whether accessibility service is connected and active. */
    val hasAccessibility: Boolean get() = OpencodeAccessibilityService.isAvailable

    /** Proactively requests or tests root access (prompting Magisk overlay or checking KernelSU/APatch). */
    suspend fun requestRootAccess(): Boolean = withContext(Dispatchers.IO) {
        if (!hasSu) {
            AppLog.w("ROOT", "requestRootAccess: su binary missing")
            return@withContext false
        }
        runCatching {
            val p = ProcessBuilder("/system/bin/su", "-c", "id").start()
            val ok = p.waitFor(25, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
            if (!ok) runCatching { p.destroy() }
            AppLog.i("ROOT", "requestRootAccess ok=$ok exit=${if (ok) 0 else runCatching { p.exitValue() }.getOrNull()}")
            ok
        }.onFailure { AppLog.e("ROOT", "requestRootAccess failed", it) }.getOrDefault(false)
    }

    // ---- folders ----

    /** The phone's shared storage, where the person's own files are. */
    val phone: File get() = android.os.Environment.getExternalStorageDirectory()

    /** Whether the app may reach every file; re-read when the person comes back from the system settings. */
    var filesGranted by mutableStateOf(allFiles())
        private set

    fun checkFiles() { filesGranted = allFiles() }

    private fun allFiles() = Build.VERSION.SDK_INT < 30 || android.os.Environment.isExternalStorageManager()

    /** Where a new chat works: the chosen folder when the app may reach it, else its own workspace. */
    fun folder(): File {
        val f = prefs.folder.takeIf { it.isNotBlank() }?.let { File(it) }
        return if (f != null && filesGranted && (f.isDirectory || f.mkdirs())) f else engine.workspace
    }

    /** Maps a SAF tree URI to a real path; opencode needs a filesystem path, not a content URI. */
    fun pathOfTree(uri: Uri): String? = try {
        ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val doc = android.provider.DocumentsContract.getTreeDocumentId(uri)
        val volume = doc.substringBefore(':', "")
        val relative = doc.substringAfter(':', "")
        val root: File? = if (volume.equals("primary", ignoreCase = true)) {
            android.os.Environment.getExternalStorageDirectory()
        } else if (Build.VERSION.SDK_INT >= 30) {
            ctx.getSystemService(android.os.storage.StorageManager::class.java)
                .storageVolumes.firstOrNull { v -> v.uuid?.equals(volume, ignoreCase = true) == true }
                ?.directory
        } else null
        root?.let { File(it, relative).absolutePath }
    } catch (e: Exception) { AppLog.w("FS", "pathOfTree failed for $uri: ${e.message}"); null }

    fun folderLabel(path: String?): String = when {
        path == null || path == engine.workspace.absolutePath -> tr("Папка приложения", "App folder")
        path == phone.absolutePath -> tr("Память телефона", "Phone storage")
        path.startsWith(phone.absolutePath + "/") -> path.removePrefix(phone.absolutePath + "/")
        else -> path
    }

    fun projectLabel(path: String?): String {
        val p = path?.takeIf { it.isNotBlank() } ?: activeProject ?: prefs.folder.takeIf { it.isNotBlank() }
        if (p == null || p == engine.workspace.absolutePath) return tr("Основной проект", "Default project")
        val f = File(p)
        return if (f.name.isNotBlank()) f.name else folderLabel(p)
    }

    var activeProject by mutableStateOf<String?>(null)

    fun projectDir(): File = activeProject?.takeIf { it.isNotBlank() }?.let { File(it) }
        ?: session()?.directory?.takeIf { it.isNotBlank() }?.let { File(it) }
        ?: folder()

    fun allProjects(): List<File> {
        val list = LinkedHashMap<String, File>()
        fun add(f: File) { if (f.absolutePath !in prefs.hiddenProjects) list.putIfAbsent(f.absolutePath, f) }
        add(engine.workspace)
        if (prefs.folder.isNotBlank()) add(File(prefs.folder))
        prefs.projects.forEach { add(File(it)) }
        for (s in sessions) s.directory?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
        return list.values.toList()
    }

    fun addProject(dir: File) {
        val path = dir.absolutePath
        if (path != engine.workspace.absolutePath) {
            update { it.copy(projects = (it.projects + path).distinct(), hiddenProjects = it.hiddenProjects - path) }
        }
    }

    fun removeProject(path: String) {
        if (path == engine.workspace.absolutePath) return
        update { it.copy(projects = it.projects - path, hiddenProjects = (it.hiddenProjects + path).distinct(),
            folder = if (it.folder == path) "" else it.folder) }
        if (draft(null).folder == path) { draft(null).folder = ""; saveDraft(null) }
        if (activeProject == path) activeProject = null
    }

    fun newSessionIn(directory: String) {
        AppLog.i("NAV", "newSessionIn($directory) prevOpen=$open")
        activeProject = directory
        draft(null).folder = directory
        saveDraft(null)
        openSession(null)
    }

    // ---- opencode's own files ----

    val configFile get() = File(engine.config, "opencode.json")
    val rulesFile get() = File(engine.config, "AGENTS.md")

    private suspend fun writeConfig(text: String) = withContext(Dispatchers.IO) {
        engine.config.mkdirs()
        val temp = File.createTempFile(".opencode-", ".tmp", engine.config)
        try {
            temp.writeText(text)
            java.nio.file.Files.move(temp.toPath(), configFile.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
        cacheLock.withLock { modelsCache.delete() }
    }

    internal suspend fun editConfig(providerChange: Boolean = false, edit: (JSONObject) -> Unit) {
        viewModelScope.async {
            configLock.withLock {
                val config = readConfig()
                edit(config)
                writeConfig(config.toString(2))
                configRevision++
                if (providerChange) {
                    applyCatalog(config, integrations, null, null)
                    reloadPending = true
                    providerChanges.trySend(Unit)
                }
            }
            if (!providerChange) reload()
        }.await()
    }

    suspend fun saveConfig(text: String) {
        if (text.isNotBlank()) JSONObject(text.lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n"))
        viewModelScope.async {
            configLock.withLock { writeConfig(text); configRevision++ }
            reload()
        }.await()
    }

    suspend fun saveRules(text: String) {
        withContext(Dispatchers.IO) { engine.config.mkdirs(); rulesFile.writeText(text) }
        reload()
    }

    private suspend fun reloadEngine() {
        reloadLock.withLock { api.post("/api/location/reload") }
    }

    suspend fun reload() {
        val revision = configRevision
        try { reloadEngine() }
        finally { if (revision == configRevision) reloadPending = false }
        refreshAll()
    }

    // ---- pictures ----

    suspend fun importAttachment(uri: Uri): String = withContext(Dispatchers.IO) {
        if (ctx.contentResolver.getType(uri)?.startsWith("image/") == true) return@withContext importPicture(uri) ?: error("Could not import image")
        val name = ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }?.substringAfterLast('/')?.substringAfterLast('\\')?.take(150)?.takeIf { it !in listOf("", ".", "..") }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.take(150)?.takeIf { it !in listOf("", ".", "..") }
            ?: "attachment"
        val folder = File(ctx.filesDir, "media/${UUID.randomUUID()}").apply { mkdirs() }
        val out = File(folder, name)
        try {
            ctx.contentResolver.openInputStream(uri)!!.use { input -> out.outputStream().use { output ->
                val bytes = ByteArray(65536)
                var size = 0L
                while (true) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val count = input.read(bytes); if (count < 0) break
                    size += count; check(size <= 50L * 1024 * 1024) { "Attachment exceeds 50 MB" }
                    output.write(bytes, 0, count)
                }
            } }
            out.absolutePath
        } catch (e: Exception) { out.delete(); folder.delete(); throw e }
    }

    fun cameraFile(): File = File(ctx.cacheDir, "camera/${UUID.randomUUID()}.jpg").also { it.parentFile!!.mkdirs() }
    fun cameraUri(file: File): Uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)

    private fun savedAttachments() = com.opencode.data.savedDraftFiles(ctx.getSharedPreferences("drafts", 0).all.values)

    private suspend fun attachmentCache(): Sequence<File> {
        val liveFiles = withContext(Dispatchers.Main.immediate) {
            drafts.values.flatMap { it.files } +
                queue.values.flatten().flatMap { item ->
                    item.optJSONObject("payload")?.optJSONArray("files").objects()
                        .mapNotNull { it.str("uri")?.removePrefix("file://") }
                }
        }
        val protected = savedAttachments() + liveFiles
        return sequenceOf(File(ctx.cacheDir, "attachments"), File(ctx.filesDir, "media"))
            .flatMap { it.walkBottomUp() }.filter { it.absolutePath !in protected }
    }

    suspend fun cacheSize(): Long = withContext(Dispatchers.IO) {
        attachmentCache().filter { it.isFile }.sumOf { it.length() }
    }

    suspend fun clearAttachmentCache() {
        history.clear()
        withContext(Dispatchers.IO) {
            // Non-empty directories containing drafts survive a non-recursive delete.
            attachmentCache().forEach { it.delete() }
        }
        open?.let { loadMessages(it) }
    }

    /** Copies a picture into the app, no bigger than models look at anyway. */
    suspend fun importPicture(uri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { d, info, _ ->
                val side = maxOf(info.size.width, info.size.height)
                if (side > 1568) {
                    val k = 1568f / side
                    d.setTargetSize((info.size.width * k).toInt(), (info.size.height * k).toInt())
                }
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            val dir = File(ctx.filesDir, "media").apply { mkdirs() }
            val out = File(dir, UUID.randomUUID().toString() + ".jpg")
            out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            if (uri.path?.startsWith("/camera/") == true) File(ctx.cacheDir, "camera/${uri.lastPathSegment}").delete()
            out.absolutePath
        }.getOrNull()
    }
}
