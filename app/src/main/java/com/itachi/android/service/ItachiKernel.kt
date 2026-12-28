package com.itachi.android.service

import android.content.Context
import com.itachi.android.ai.CloudAi
import com.itachi.android.ai.ResearchEngine
import com.itachi.android.ai.ToolRegistry
import com.itachi.android.ai.ToolRunState
import com.itachi.android.core.ApprovalItem
import com.itachi.android.core.AssistantMood
import com.itachi.android.core.Certainty
import com.itachi.android.core.ChatMessage
import com.itachi.android.core.DailyPlan
import com.itachi.android.core.Guardian
import com.itachi.android.core.IntentMatch
import com.itachi.android.core.IntentRouter
import com.itachi.android.core.ItachiDb
import com.itachi.android.core.LedgerEntry
import com.itachi.android.core.MemoryEntry
import com.itachi.android.core.MemoryStore
import com.itachi.android.core.Origin
import com.itachi.android.core.Outcome
import com.itachi.android.core.Phrase
import com.itachi.android.core.Planner
import com.itachi.android.core.ResearchCard
import com.itachi.android.core.SettingsStore
import com.itachi.android.core.StepProgress
import com.itachi.android.core.TaskStatus
import com.itachi.android.core.WorkStore
import com.itachi.android.core.WorkTask
import com.itachi.android.system.DeviceActions
import com.itachi.android.system.DeviceTelemetry
import com.itachi.android.system.DocEngine
import com.itachi.android.system.PermissionHelper
import com.itachi.android.system.PermissionStatus
import com.itachi.android.system.ReminderReceiver
import com.itachi.android.system.SpreadsheetData
import com.itachi.android.system.TelemetrySnapshot
import com.itachi.android.system.WordDocData
import com.itachi.android.voice.GeminiLiveClient
import com.itachi.android.voice.ItachiVoiceService
import com.itachi.android.voice.SoundEngine
import com.itachi.android.voice.VoiceController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

data class ItachiUiState(
    val mood: AssistantMood = AssistantMood.IDLE,
    val deepFocus: Boolean = false,
    val statusLine: String = "Core ready",
    val lastAnswer: String = "",
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
    val partialSpeech: String = "",
    val audioLevel: Float = 0f,
    val halted: Boolean = false,
    val aiReady: Boolean = false,
    val aiProviderName: String = "Google Gemini",
    val aiModelName: String = "",
    val telemetry: TelemetrySnapshot = TelemetrySnapshot(),
    val plan: DailyPlan = DailyPlan(emptyList(), 0, 0, null),
    val tasks: List<WorkTask> = emptyList(),
    val messages: List<ChatMessage> = emptyList(),
    val memories: List<MemoryEntry> = emptyList(),
    val pendingApprovals: List<ApprovalItem> = emptyList(),
    val ledger: List<LedgerEntry> = emptyList(),
    val ledgerIntact: Boolean = true,
    val researchCard: ResearchCard? = null,
    val stepProgress: StepProgress? = null,
    val openSettingsRequested: Boolean = false,
    val openPermissionsRequested: Boolean = false,
    val openDocsRequested: Boolean = false,
    val alwaysOnEnabled: Boolean = false,
    val continuousMode: Boolean = false,
    val geminiLiveActive: Boolean = false,
    val permissions: PermissionStatus = PermissionStatus(),
    val sheet: SpreadsheetData = SpreadsheetData(),
    val wordDoc: WordDocData = WordDocData(),
    val noticeText: String? = null
)

/**
 * Central orchestrator mirroring ITACHI's Kernel + Assistant loop.
 * Coordinates Database, Memory, Planner, Guardian, Cloud AI, Research, Voice, Sounds, and Telemetry.
 */
class ItachiKernel(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val db = ItachiDb(context)
    val settings = SettingsStore(context, db)
    val memory = MemoryStore(db)
    val work = WorkStore(db, memory)
    val guardian = Guardian(db, settings)
    val telemetry = DeviceTelemetry(context)
    val device = DeviceActions(context)
    val docs = DocEngine(context)
    val ai = CloudAi(settings)
    val research = ResearchEngine(ai)
    val tools = ToolRegistry(
        context = context,
        memory = memory,
        work = work,
        guardian = guardian,
        device = device,
        telemetry = telemetry,
        research = research,
        docs = docs,
        onSheetUpdate = { cell, value -> updateSheetCell(cell, value) },
        onWordUpdate = { title, body -> saveWordDoc(title, body) },
        onOpenDocs = { _state.update { it.copy(openDocsRequested = true) } }
    )
    val sounds = SoundEngine(context, settings)

    private var activeJob: Job? = null
    private var continuousRestartJob: Job? = null
    private var continuousBusyCount = 0
    private val undoStack = ArrayDeque<Pair<String, () -> Unit>>()
    var onVoiceDialogFallback: ((languageTag: String) -> Unit)? = null

    val liveClient: GeminiLiveClient by lazy {
        GeminiLiveClient(
            settings = settings,
            scope = scope,
            onTranscript = { who, text, turnComplete ->
                if (turnComplete) {
                    val lang = IntentRouter.language(text)
                    work.addTurn(who, text, lang, via = "gemini-live")
                    if (who == "itachi") {
                        _state.update { it.copy(lastAnswer = text, partialSpeech = "") }
                    }
                    refreshAll()
                } else {
                    _state.update {
                        if (who == "owner") it.copy(partialSpeech = text)
                        else it.copy(lastAnswer = text)
                    }
                }
            },
            onLevel = { lvl ->
                _state.update { it.copy(audioLevel = lvl) }
            },
            onState = { connected, speaking ->
                _state.update { s ->
                    val mood = when {
                        s.halted -> AssistantMood.ERROR
                        speaking -> AssistantMood.SPEAKING
                        connected -> AssistantMood.LISTENING
                        s.deepFocus -> AssistantMood.DEEP_FOCUS
                        else -> AssistantMood.IDLE
                    }
                    s.copy(
                        geminiLiveActive = connected,
                        isListening = connected && !speaking,
                        isSpeaking = speaking,
                        mood = mood,
                        statusLine = if (connected) "Gemini Live Audio" else if (s.continuousMode) "Live Listen ON" else "Core ready"
                    )
                }
            },
            onToolCall = { name, argsJson ->
                val lang = settings.get("voice.lang", "en-IN").take(2)
                val runState = ToolRunState()
                val res = tools.execute(name, argsJson, "gemini-live", lang, runState) { sub ->
                    _state.update { it.copy(statusLine = sub) }
                }
                if (runState.researchCard != null) {
                    _state.update { it.copy(researchCard = runState.researchCard) }
                }
                refreshAll()
                res
            },
            onStatus = { status ->
                _state.update { it.copy(statusLine = status) }
            },
            onFatalFallback = { reason ->
                scope.launch {
                    showNotice("$reason — switching to standard mic.")
                    if (_state.value.continuousMode && !_state.value.halted) {
                        val langPref = settings.get("voice.lang", "en-IN")
                        voice.startListening(langPref)
                    }
                }
            }
        )
    }

    private val _state = MutableStateFlow(ItachiUiState())
    val state: StateFlow<ItachiUiState> = _state.asStateFlow()

    val voice: VoiceController = VoiceController(
        context = context,
        onTranscript = { text -> ask(text, via = "voice") },
        onStateChange = { listening, speaking ->
            _state.update { s ->
                val mood = when {
                    s.halted -> AssistantMood.ERROR
                    listening -> AssistantMood.LISTENING
                    speaking -> AssistantMood.SPEAKING
                    s.deepFocus -> AssistantMood.DEEP_FOCUS
                    else -> AssistantMood.IDLE
                }
                s.copy(isListening = listening, isSpeaking = speaking, mood = mood)
            }
        },
        onError = { msg ->
            showNotice(msg)
        },
        onFallbackDialogNeeded = { langTag ->
            onVoiceDialogFallback?.invoke(langTag)
        },
        onErrorCode = { code ->
            handleVoiceError(code)
        },
        onSpeechDone = {
            if (_state.value.continuousMode && !_state.value.halted) {
                scheduleContinuousListen(750L)
            }
        }
    )

    init {
        refreshAll()
        startTelemetryLoop()
        startVoiceMirror()
        seedFirstRunHintIfEmpty()
        sounds.play("startup", 0.5f)
    }

    private fun seedFirstRunHintIfEmpty() {
        if (work.all(includeDone = true).isEmpty() && settings.get("seeded_v1").isEmpty()) {
            settings.set("seeded_v1", "1")
            val now = System.currentTimeMillis()
            work.add("Configure AI API key in Settings", dueAt = now + 2 * 3_600_000L, minutes = 5, stage = "setup", source = "itachi")
            work.add("Try voice command: \"What's my plan today?\"", dueAt = now + 5 * 3_600_000L, minutes = 5, stage = "demo", source = "itachi")
            refreshAll()
        }
    }

    private fun startTelemetryLoop() {
        scope.launch {
            while (isActive) {
                val snap = runCatching { telemetry.snapshot() }.getOrDefault(TelemetrySnapshot())
                _state.update { it.copy(telemetry = snap) }
                delay(2500)
            }
        }
    }

    private fun startVoiceMirror() {
        scope.launch {
            voice.partialText.collect { p -> _state.update { it.copy(partialSpeech = p) } }
        }
        scope.launch {
            voice.rmsLevel.collect { lvl -> _state.update { it.copy(audioLevel = lvl) } }
        }
    }

    fun refreshAll() {
        val tasks = work.all(includeDone = false)
        val plan = Planner.makePlan(tasks)
        val messages = work.recentTurns(40)
        val mems = memory.allActive(60)
        val approvals = guardian.pending()
        val ledger = guardian.history(60)
        val intact = guardian.verifyLedger() == null
        val p = ai.chosen
        val resCard = work.latestResearch()
        val deep = settings.flag("deep_focus", false)
        val alwaysOn = settings.flag("voice.always_on", false) || ItachiVoiceService.isRunning
        val perms = runCatching { PermissionHelper.status(context) }.getOrDefault(PermissionStatus())
        val sheet = runCatching { docs.loadSheet() }.getOrDefault(SpreadsheetData())
        val word = runCatching { docs.loadWord() }.getOrDefault(WordDocData())
        _state.update {
            it.copy(
                tasks = tasks,
                plan = plan,
                messages = messages,
                memories = mems,
                pendingApprovals = approvals,
                ledger = ledger,
                ledgerIntact = intact,
                aiReady = ai.isReady(p),
                aiProviderName = p.name,
                aiModelName = ai.model(p),
                halted = guardian.halted,
                deepFocus = deep,
                alwaysOnEnabled = alwaysOn,
                permissions = perms,
                sheet = sheet,
                wordDoc = word,
                researchCard = resCard ?: it.researchCard,
                statusLine = when {
                    guardian.halted -> "Emergency stop active"
                    ai.isReady(p) -> "${p.name.substringBefore(" (")} ready"
                    else -> "Offline · Fast commands active"
                }
            )
        }
    }

    fun toggleDeepFocus(on: Boolean? = null) {
        val next = on ?: !_state.value.deepFocus
        settings.setFlag("deep_focus", next)
        sounds.play(if (next) "advanced" else "relax", 0.55f)
        _state.update {
            it.copy(
                deepFocus = next,
                mood = if (next) AssistantMood.DEEP_FOCUS else AssistantMood.IDLE,
                statusLine = if (next) "Deep focus active" else if (it.aiReady) "${it.aiProviderName.substringBefore(" (")} ready" else "Core ready"
            )
        }
    }

    fun consumeOpenSettings() {
        _state.update { it.copy(openSettingsRequested = false) }
    }

    fun consumeOpenPermissions() {
        _state.update { it.copy(openPermissionsRequested = false) }
    }

    fun consumeOpenDocs() {
        _state.update { it.copy(openDocsRequested = false) }
    }

    fun setAlwaysOn(enabled: Boolean) {
        settings.setFlag("voice.always_on", enabled)
        if (enabled) {
            runCatching { ItachiVoiceService.start(context) }
                .onSuccess { showNotice("Always-On active! Say \"Hey Itachi\" or \"ইতাচি\".") }
                .onFailure { showNotice("Grant Microphone permission first.") }
        } else {
            ItachiVoiceService.stop(context)
            showNotice("Always-On wake listener stopped.")
        }
        _state.update { it.copy(alwaysOnEnabled = enabled) }
    }

    fun updateSheetCell(cellRef: String, value: String) {
        val next = docs.updateCell(_state.value.sheet, cellRef, value)
        sounds.play("tick", 0.5f)
        _state.update { it.copy(sheet = next) }
    }

    fun addSheetRow() {
        val next = docs.addRow(_state.value.sheet)
        sounds.play("task", 0.5f)
        _state.update { it.copy(sheet = next) }
    }

    fun saveWordDoc(title: String, body: String): WordDocData {
        val doc = WordDocData(title.trim().ifBlank { "Untitled Document" }, body)
        docs.saveWord(doc)
        sounds.play("done", 0.5f)
        _state.update { it.copy(wordDoc = doc) }
        return doc
    }

    fun showNotice(text: String?) {
        _state.update { it.copy(noticeText = text) }
        if (text != null) {
            scope.launch {
                delay(4500)
                _state.update { if (it.noticeText == text) it.copy(noticeText = null) else it }
            }
        }
    }

    private fun scheduleContinuousListen(delayMs: Long) {
        continuousRestartJob?.cancel()
        if (!_state.value.continuousMode || _state.value.halted) return
        continuousRestartJob = scope.launch {
            delay(delayMs)
            if (_state.value.continuousMode && !_state.value.isListening && !_state.value.isSpeaking && !_state.value.halted) {
                val langPref = settings.get("voice.lang", "en-IN")
                voice.startListening(langPref)
            }
        }
    }

    private fun handleVoiceError(code: Int) {
        if (!_state.value.continuousMode) {
            val msg = when (code) {
                android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard. Tap mic when ready."
                android.speech.SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that. Tap mic and speak clearly."
                android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is needed."
                android.speech.SpeechRecognizer.ERROR_NETWORK,
                android.speech.SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Internet needed for voice recognition."
                android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Mic busy — wait a moment and tap again."
                else -> "Voice stopped ($code). You can also type your command."
            }
            showNotice(msg)
            return
        }
        when (code) {
            android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                setContinuousMode(false)
                showNotice("Microphone permission is needed for Live Listen.")
            }
            android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                continuousBusyCount++
                if (continuousBusyCount >= 4) {
                    setContinuousMode(false)
                    showNotice("Live Listen paused: microphone is busy.")
                } else {
                    scheduleContinuousListen(2200L)
                }
            }
            android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
            android.speech.SpeechRecognizer.ERROR_NO_MATCH -> {
                continuousBusyCount = 0
                scheduleContinuousListen(1400L)
            }
            else -> {
                continuousBusyCount++
                if (continuousBusyCount >= 4) {
                    setContinuousMode(false)
                    showNotice("Live Listen paused due to voice error ($code).")
                } else {
                    scheduleContinuousListen(2500L)
                }
            }
        }
    }

    fun setContinuousMode(enabled: Boolean) {
        continuousRestartJob?.cancel()
        continuousBusyCount = 0
        val useLive = settings.flag("voice.use_gemini_live", default = true) && settings.hasSecret("gemini")
        _state.update {
            it.copy(
                continuousMode = enabled,
                statusLine = when {
                    enabled && useLive -> "Starting Gemini Live…"
                    enabled -> "Live Listen ON"
                    it.aiReady -> "${it.aiProviderName.substringBefore(" (")} ready"
                    else -> "Core ready"
                }
            )
        }
        if (enabled) {
            voice.stopListening()
            voice.hush()
            sounds.play("activate", 0.55f)
            if (useLive) {
                val sir = settings.get("address", "sir").ifBlank { "sir" }
                val about = settings.get("about", "").takeIf { it.isNotBlank() }?.let { " Owner profile: $it." } ?: ""
                val sys = "You are ITACHI, a natural, calm, Jarvis-like voice assistant on Android.$about Address the owner as \"$sir\" at most once. Reply naturally in the same language the user speaks (Bengali, Hindi, Hinglish, or English). Keep answers short and conversational. Use tools whenever asked to open apps, control the phone, manage tasks, edit Excel/Word, call, message, email, or research."
                showNotice("Gemini Live Audio connecting (natural voice)…")
                liveClient.start(sys, tools.declarations())
            } else {
                showNotice("Live Listen ON — just speak! Add a Gemini key for natural Live voice.")
                val langPref = settings.get("voice.lang", "en-IN")
                voice.startListening(langPref)
            }
        } else {
            sounds.play("dismiss", 0.5f)
            liveClient.stop()
            voice.stopListening()
            showNotice("Live Listen stopped.")
        }
    }

    fun startVoice() {
        val langPref = settings.get("voice.lang", "en-IN")
        sounds.play("listen", 0.6f)
        voice.startListening(langPref)
    }

    fun stopVoiceOrInterrupt() {
        continuousRestartJob?.cancel()
        activeJob?.cancel()
        liveClient.stop()
        voice.hush()
        voice.stopListening()
        sounds.play("dismiss", 0.5f)
        _state.update {
            it.copy(
                continuousMode = false,
                geminiLiveActive = false,
                mood = if (it.deepFocus) AssistantMood.DEEP_FOCUS else AssistantMood.IDLE,
                stepProgress = null,
                statusLine = "Stopped"
            )
        }
    }

    fun emergencyStop() {
        continuousRestartJob?.cancel()
        activeJob?.cancel()
        liveClient.stop()
        voice.hush()
        voice.stopListening()
        guardian.emergencyStop("button")
        sounds.play("warn", 0.7f)
        _state.update { it.copy(continuousMode = false, geminiLiveActive = false) }
        refreshAll()
        showNotice("Emergency stop active. Say or type 'resume' to continue.")
    }

    fun resumeFromStop() {
        guardian.resume(Origin.OWNER)
        sounds.play("activate", 0.6f)
        refreshAll()
        showNotice("Resumed normal operation.")
    }

    fun addQuickTask(title: String) {
        if (title.isBlank()) return
        work.add(title.trim())
        sounds.play("task", 0.55f)
        refreshAll()
    }

    fun completeTask(taskId: String) {
        work.setStatus(taskId, TaskStatus.DONE)
        undoStack.addLast("Complete task" to { work.setStatus(taskId, TaskStatus.TODO) })
        sounds.play("done", 0.55f)
        refreshAll()
    }

    fun decideApproval(id: String, approve: Boolean) {
        guardian.decide(id, approve, Origin.OWNER)
        sounds.play(if (approve) "done" else "dismiss", 0.6f)
        refreshAll()
        showNotice(if (approve) "Action approved." else "Action declined.")
    }

    fun ask(rawText: String, via: String = "typed") {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val lang = IntentRouter.language(text)
        work.addTurn("owner", text, lang, via)
        refreshAll()

        val intent = IntentRouter.read(text)
        if (intent?.name == "stop") {
            stopVoiceOrInterrupt()
            reply("Stopped.", lang, via, verified = true)
            return
        }

        activeJob?.cancel()
        activeJob = scope.launch {
            _state.update {
                it.copy(
                    mood = AssistantMood.THINKING,
                    statusLine = "Processing..."
                )
            }
            val result = try {
                when {
                    intent != null -> handleFast(intent, text)
                    IntentRouter.isResearchRequest(text) -> handleResearch(text, lang)
                    ai.available -> handleDeep(text, lang)
                    else -> {
                        val msg = loc(
                            lang,
                            "That needs an AI model. Add a free Gemini key in Settings -> AI. Direct commands like 'plan today', 'open YouTube', 'flashlight on', 'add task', and 'status' still work offline.",
                            "এর জন্য একটি AI মডেল দরকার। Settings -> AI তে গিয়ে একটি ফ্রি Gemini Key দিন। তবে 'আজকের প্ল্যান', 'টর্চ অন', 'সেটিংস' ইত্যাদি সরাসরি কাজ করবে।",
                            "Iske liye AI model chahiye. Settings -> AI mein Gemini key add kijiye. Seedhe commands abhi bhi chalenge.",
                            "इसके लिए AI मॉडल चाहिए। Settings -> AI में Gemini की जोड़िए।"
                        )
                        Triple(msg, false, false)
                    }
                }
            } catch (e: Exception) {
                sounds.play("warn", 0.6f)
                Triple("Error: ${e.message ?: "Something went wrong."}", false, false)
            }
            reply(result.first, lang, via, deep = result.second, verified = result.third)
        }
    }

    private fun loc(lang: String, en: String, bn: String, hinglish: String, hi: String): String = when (lang) {
        "bn" -> bn
        "hi" -> hi
        "hinglish" -> hinglish
        else -> en
    }

    private fun reply(text: String, lang: String, via: String, deep: Boolean = false, verified: Boolean = false) {
        work.addTurn("itachi", text, lang, via, deep = deep, verified = verified)
        _state.update {
            it.copy(
                lastAnswer = text,
                mood = if (it.deepFocus) AssistantMood.DEEP_FOCUS else AssistantMood.IDLE,
                statusLine = if (guardian.halted) "Emergency stop active" else if (it.continuousMode) "Live Listen ON" else "Core ready"
            )
        }
        refreshAll()
        val shouldSpeak = (settings.flag("voice.autospeak", default = true) || _state.value.continuousMode) && text.isNotBlank()
        if (shouldSpeak) {
            voice.speak(text, lang)
        } else if (_state.value.continuousMode && !_state.value.halted) {
            scheduleContinuousListen(900L)
        }
    }

    private suspend fun handleFast(intent: IntentMatch, rawText: String): Triple<String, Boolean, Boolean> {
        val g = intent.lang
        val now = System.currentTimeMillis()
        return when (intent.name) {
            "resume" -> {
                resumeFromStop()
                Triple(loc(g, "I'm working again.", "আমি আবার কাজ শুরু করেছি।", "Main wapas kaam par hoon.", "मैं फिर से काम पर हूँ।"), false, true)
            }

            "undo" -> {
                val item = undoStack.removeLastOrNull()
                if (item == null) {
                    Triple(loc(g, "Nothing to undo.", "আনডু করার কিছু নেই।", "Undo karne ko kuch nahi hai.", "वापस करने को कुछ नहीं है।"), false, false)
                } else {
                    item.second()
                    refreshAll()
                    sounds.play("done", 0.55f)
                    Triple(loc(g, "Undone: ${item.first}.", "আগের অবস্থায় ফিরিয়ে দিলাম।", "Wapas kar diya.", "वापस कर दिया।"), false, true)
                }
            }

            "docs.open" -> {
                _state.update { it.copy(openDocsRequested = true) }
                sounds.play("panel", 0.55f)
                Triple(loc(g, "Opening Office workspace.", "এক্সেল ও ওয়ার্ড ওয়ার্কস্পেস খুলছি।", "Office workspace khol raha hoon.", "ऑफिस वर्कस्पेस खोल रहा हूँ।"), false, true)
            }

            "sheet.set" -> {
                val cell = intent["cell"].orEmpty()
                val value = intent["value"].orEmpty()
                updateSheetCell(cell, value)
                _state.update { it.copy(openDocsRequested = true) }
                Triple("Updated cell $cell to $value.", false, true)
            }

            "call.answer" -> {
                val o = device.answerIncomingCall()
                Triple(o.message, false, o.verified)
            }

            "call.end" -> {
                val o = device.endCurrentCall()
                Triple(o.message, false, o.verified)
            }

            "call.place" -> {
                val o = device.placeCallDirect(intent["number"].orEmpty())
                Triple(o.message, false, o.verified)
            }

            "whatsapp" -> {
                val o = device.openWhatsAppMessage(intent["phone"].orEmpty(), intent["text"].orEmpty())
                Triple(o.message, false, o.verified)
            }

            "mail" -> {
                val o = device.composeEmail(intent["to"].orEmpty(), "Message from ITACHI", intent["body"].orEmpty())
                Triple(o.message, false, o.verified)
            }

            "always_on" -> {
                val on = intent["on"] == "1"
                setAlwaysOn(on)
                Triple(if (on) "Always-On wake listener enabled. Say 'Hey Itachi'." else "Always-On stopped.", false, true)
            }

            "permissions.open" -> {
                _state.update { it.copy(openPermissionsRequested = true) }
                sounds.play("panel", 0.55f)
                Triple(loc(g, "Opening permissions center.", "পারমিশন সেন্টার খুলছি।", "Permissions khol raha hoon.", "परमिशन सेंटर खोल रहा हूँ।"), false, true)
            }

            "settings.open" -> {
                _state.update { it.copy(openSettingsRequested = true) }
                sounds.play("panel", 0.55f)
                Triple(loc(g, "Opening settings.", "সেটিংস খুলছি।", "Settings khol raha hoon.", "सेटिंग्स खोल रहा हूँ।"), false, true)
            }

            "nav.home" -> {
                val o = device.pressHome()
                Triple(o.message, false, o.verified)
            }

            "nav.back" -> {
                val o = device.pressBack()
                Triple(o.message, false, o.verified)
            }

            "nav.recents" -> {
                val o = device.openRecents()
                Triple(o.message, false, o.verified)
            }

            "nav.notifications" -> {
                val o = device.openNotifications()
                Triple(o.message, false, o.verified)
            }

            "nav.screenshot" -> {
                val o = device.takeScreenshot()
                Triple(o.message, false, o.verified)
            }

            "nav.lock" -> {
                val o = device.lockScreen()
                Triple(o.message, false, o.verified)
            }

            "screen.scroll" -> {
                val o = device.scrollScreen(intent["dir"] != "up")
                Triple(o.message, false, o.verified)
            }

            "screen.press" -> {
                val o = device.tapOnScreen(intent["label"].orEmpty())
                Triple(o.message, false, o.verified)
            }

            "deep_focus" -> {
                val on = intent["on"] == "1"
                toggleDeepFocus(on)
                val msg = if (on) {
                    loc(g, "Deep focus engaged.", "ডিপ ফোকাস চালু হয়েছে।", "Deep focus on.", "डीप फोकस चालू।")
                } else {
                    loc(g, "Returned to standard aperture.", "সাধারণ মোডে ফিরে এসেছি।", "Standard mode wapas.", "स्टैंडर्ड मोड वापस।")
                }
                Triple(msg, on, true)
            }

            "time" -> {
                val c = Phrase.clock(now)
                val d = Phrase.fullDate(now)
                Triple(loc(g, "It's $c, $d.", "এখন $c, $d।", "$c ho rahe hain, $d.", "$c हो रहे हैं, $d।"), false, true)
            }

            "agenda" -> {
                val plan = Planner.makePlan(work.all())
                val next = plan.nextTask
                val msg = if (next == null) {
                    loc(g, "Your schedule is clear today.", "আজ কোনো পেন্ডিং টাস্ক নেই।", "Aaj koi pending task nahi hai.", "आज कोई काम बाकी नहीं है।")
                } else {
                    loc(
                        g,
                        "${plan.outlooks.size} tasks queued (${Phrase.length(plan.totalMinutes)}). First: ${next.task.title}.",
                        "আজ ${plan.outlooks.size}টি কাজ আছে (${Phrase.length(plan.totalMinutes)})। প্রথমটি: ${next.task.title}।",
                        "${plan.outlooks.size} tasks hain. Pehla: ${next.task.title}.",
                        "${plan.outlooks.size} काम बाकी हैं। पहला: ${next.task.title}।"
                    )
                }
                sounds.play("reveal", 0.55f)
                Triple(msg, false, true)
            }

            "status" -> {
                val s = telemetry.snapshot()
                val intact = if (guardian.verifyLedger() == null) "intact" else "warning"
                Triple(
                    "Core online. CPU ${s.cpuPercent}%, RAM ${s.ramPercent}%, Battery ${s.batteryPercent}% (${s.batteryTempC}°C), Network ${s.networkLabel}. Ledger $intact.",
                    false,
                    true
                )
            }

            "help" -> Triple(
                loc(
                    g,
                    "Try: 'what's my plan today', 'add task: edit video tomorrow', 'remind me in 15 minutes to drink water', 'remember my favorite color is blue', 'open YouTube', 'flashlight on', 'research quantum computing', or just ask anything.",
                    "চেষ্টা করুন: 'আজকের প্ল্যান', 'টাস্ক যোগ করো: ভিডিও এডিট', 'মনে রাখো আমার নাম...', 'টর্চ অন', 'ইউটিউব খোলো', 'রিসার্চ করো...' অথবা যেকোনো প্রশ্ন করুন।",
                    "Try: 'aaj ka plan', 'add task', 'flashlight on', 'open YouTube', 'research ...'",
                    "कहें: 'आज का प्लान', 'टास्क जोड़ो', 'टॉर्च ऑन', 'रिसर्च करो'।"
                ),
                false,
                true
            )

            "flashlight" -> {
                val on = intent["on"] == "1"
                val o = device.setTorch(on)
                sounds.play(if (o.ok) "done" else "warn", 0.55f)
                Triple(o.message, false, o.verified)
            }

            "volume" -> {
                val op = intent["op"] ?: "down"
                val o = device.adjustVolume(op)
                sounds.play("tick", 0.55f)
                Triple(o.message, false, o.verified)
            }

            "media" -> {
                val op = intent["op"] ?: "pause"
                val o = device.mediaKey(op)
                sounds.play("tick", 0.55f)
                Triple(o.message, false, o.verified)
            }

            "task.add" -> {
                val raw = intent["title"].orEmpty()
                val parsed = IntentRouter.parseWhen(raw, now)
                val title = parsed.cleanText.ifBlank { raw }
                val t = work.add(title, dueAt = parsed.atMillis, source = "owner")
                undoStack.addLast("Add \"$title\"" to { work.setStatus(t.id, TaskStatus.DROPPED) })
                sounds.play("task", 0.55f)
                Triple(loc(g, "Added task \"$title\".", "টাস্ক যোগ হয়েছে: \"$title\"।", "Task add ho gaya: $title.", "टास्क जुड़ गया: $title।"), false, true)
            }

            "remind" -> {
                val raw = intent["raw"].orEmpty()
                val parsed = IntentRouter.parseWhen(raw, now)
                val at = parsed.atMillis ?: (now + 30 * 60_000L)
                val text = parsed.cleanText.ifBlank { raw }
                val rem = work.addReminder(at, text, g)
                ReminderReceiver.schedule(context, rem.id, rem.at, rem.text)
                sounds.play("done", 0.55f)
                Triple("Reminder set for ${Phrase.day(at)} at ${Phrase.clock(at)}: $text.", false, true)
            }

            "video.new" -> {
                val title = intent["title"].orEmpty()
                val (_, steps) = work.startVideoProject(title, now + 3 * 86_400_000L)
                sounds.play("done", 0.55f)
                Triple("Planned video project \"$title\" with ${steps.size} stages.", false, true)
            }

            "remember" -> {
                val fact = intent["fact"].orEmpty()
                val ownerEnt = memory.entity("person", "Owner")
                memory.learn(ownerEnt.id, "note ${fact.hashCode().toString(16).take(6)}", fact, Certainty.CONFIRMED, 1.0, Origin.OWNER, "you told me")
                sounds.play("done", 0.55f)
                Triple(loc(g, "I'll remember that.", "মনে রাখব।", "Yaad rakhunga.", "याद रखूँगा।"), false, true)
            }

            "recall" -> {
                val topic = intent["topic"].orEmpty()
                val hits = memory.search(topic, 5)
                if (hits.isEmpty()) {
                    Triple(loc(g, "I don't have anything saved about that yet.", "এ বিষয়ে কিছু মনে রাখা নেই।", "Iske baare mein kuch saved nahi hai.", "इसके बारे में कुछ सेव नहीं है।"), false, false)
                } else {
                    Triple(hits.joinToString(". ") { "${it.entity.name}: ${it.fact.value}" }, false, true)
                }
            }

            "search" -> {
                val q = intent["q"].orEmpty()
                val where = intent["where"] ?: "google"
                val o = device.searchWeb(q, where)
                sounds.play("reveal", 0.5f)
                Triple(o.message, false, o.verified)
            }

            "url.open" -> {
                val o = device.openUrl(intent["url"].orEmpty())
                Triple(o.message, false, o.verified)
            }

            "app.open" -> {
                val o = device.openApp(intent["app"].orEmpty())
                sounds.play(if (o.ok) "done" else "warn", 0.55f)
                Triple(o.message, false, o.verified)
            }

            else -> Triple("Understood.", false, false)
        }
    }

    private suspend fun handleResearch(query: String, lang: String): Triple<String, Boolean, Boolean> {
        sounds.play("research", 0.6f)
        _state.update {
            it.copy(
                mood = AssistantMood.DEEP_FOCUS,
                stepProgress = StepProgress("Researching", listOf("Gathering sources", "Analysing claims", "Building card"), 0)
            )
        }
        val card = research.research(query, lang) { step ->
            val idx = if (step.startsWith("Analys")) 1 else 0
            _state.update {
                it.copy(
                    statusLine = step,
                    stepProgress = StepProgress("Researching", listOf("Gathering sources", "Analysing claims", "Building card"), idx)
                )
            }
        }
        work.saveResearch(card)
        sounds.play("done", 0.6f)
        _state.update {
            it.copy(
                researchCard = card,
                stepProgress = StepProgress("Research complete", listOf("Gathering sources", "Analysing claims", "Building card"), 3, "done")
            )
        }
        return Triple(card.answer, true, true)
    }

    private suspend fun handleDeep(text: String, lang: String): Triple<String, Boolean, Boolean> {
        val deep = _state.value.deepFocus || IntentRouter.needsDepth(text)
        if (deep) {
            sounds.play("advanced", 0.55f)
            _state.update { it.copy(mood = AssistantMood.DEEP_FOCUS, statusLine = "Deep reasoning...") }
        }
        val sir = settings.get("address", "sir").ifBlank { "sir" }
        val about = settings.get("about", "").takeIf { it.isNotBlank() }?.let { " Owner profile: $it." } ?: ""
        val langLabel = when (lang) {
            "bn" -> "Bengali (বাংলা script)"
            "hi" -> "Hindi (Devanagari script)"
            "hinglish" -> "natural Hinglish (Latin letters)"
            else -> "English"
        }
        val sys = """
            You are ITACHI, a personal Jarvis-like agentic AI assistant on Android.$about
            Calm, precise, helpful, concise. Address the owner as "$sir" at most once.
            Always reply in $langLabel matching how the owner spoke.
            Reply in ${if (deep) "up to 120 words" else "1 to 3 crisp sentences"}. No markdown asterisks or clutter.
            Act through tools whenever asked to control the device, add tasks, set reminders, remember facts, check weather, or research.
            Report only real tool results; never claim an action succeeded unless a tool verified it.
            If a tool returns WAITING FOR OWNER APPROVAL, say so plainly and stop.
        """.trimIndent()

        val msgs = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", sys))
            val recent = work.recentTurns(10)
            for (m in recent) {
                put(JSONObject().put("role", if (m.who == "owner") "user" else "assistant").put("content", m.text.take(700)))
            }
            if (recent.lastOrNull()?.text != text) {
                put(JSONObject().put("role", "user").put("content", text))
            }
        }

        val toolDecls = tools.declarations()
        val runState = ToolRunState()
        val stepsList = mutableListOf<String>()
        var finalText = ""

        for (step in 0 until 5) {
            val resp = ai.chat(msgs, tools = toolDecls, deep = deep, maxTokens = if (deep) 1200 else 700)
            if (resp.toolCalls.isEmpty()) {
                finalText = resp.text.trim()
                break
            }

            // Record assistant tool_calls turn
            val assistantTurn = JSONObject().put("role", "assistant")
            if (resp.text.isNotBlank()) assistantTurn.put("content", resp.text)
            val tcArr = JSONArray()
            for (tc in resp.toolCalls) {
                val tcObj = JSONObject()
                    .put("id", tc.id)
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject().put("name", tc.name).put("arguments", tc.argsJson)
                    )
                if (!tc.thoughtSignature.isNullOrBlank()) {
                    tcObj.put("thought_signature", tc.thoughtSignature)
                }
                tcArr.put(tcObj)
            }
            assistantTurn.put("tool_calls", tcArr)
            msgs.put(assistantTurn)

            for (tc in resp.toolCalls) {
                val label = ToolRegistry.doingLabel(tc.name)
                stepsList.add(label)
                _state.update {
                    it.copy(
                        statusLine = label,
                        stepProgress = StepProgress(text.take(38), stepsList.toList(), stepsList.lastIndex)
                    )
                }
                val result = tools.execute(tc.name, tc.argsJson, text, lang, runState) { sub ->
                    _state.update { it.copy(statusLine = sub) }
                }
                msgs.put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", tc.id)
                        .put("content", result.take(3500))
                )
            }
            if (runState.approvalId != null) {
                sounds.play("warn", 0.6f)
                finalText = "${runState.approvalSummary ?: "Action"} requires your approval on screen."
                break
            }
        }

        if (runState.researchCard != null) {
            _state.update { it.copy(researchCard = runState.researchCard) }
        }
        val clean = finalText.replace(Regex("[*`#]+"), "").trim()
            .ifBlank { "Done." }

        if (runState.verifiedCount > 0 && runState.failedCount == 0 && runState.approvalId == null) {
            sounds.play("done", 0.6f)
        }
        _state.update {
            it.copy(
                stepProgress = if (stepsList.isNotEmpty()) {
                    StepProgress(text.take(38), stepsList.toList(), stepsList.size, if (runState.failedCount > 0) "failed" else "done")
                } else null
            )
        }
        return Triple(clean, deep, runState.verifiedCount > 0)
    }

    fun release() {
        liveClient.stop()
        voice.release()
        sounds.release()
        db.close()
    }
}
