package com.itachi.android.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import com.itachi.android.core.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Real-time bidirectional Gemini Live Audio client over BidiGenerateContent WebSocket:
 * - Captures 16 kHz PCM16 mono mic audio (with hardware echo cancellation & noise suppression)
 * - Plays 24 kHz PCM16 mono Gemini native audio via AudioTrack (natural human-like voice!)
 * - Supports instant barge-in interruption, live transcripts, and full Guardian-protected tool calls
 * - Automatically falls back across compatible Live models (gemini-live-1 -> gemini-4-live -> native-audio -> 2.0-flash-exp)
 */
class GeminiLiveClient(
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
    private val onTranscript: (who: String, text: String, turnComplete: Boolean) -> Unit,
    private val onLevel: (Float) -> Unit,
    private val onState: (connected: Boolean, speaking: Boolean) -> Unit,
    private val onToolCall: suspend (name: String, argsJson: String) -> String,
    private val onStatus: (String) -> Unit,
    private val onFatalFallback: (reason: String) -> Unit
) {
    private val wsHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket stays open indefinitely
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var audioTrack: AudioTrack? = null
    private var micThread: Thread? = null
    private var playThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val setupDone = AtomicBoolean(false)
    private val isSpeaking = AtomicBoolean(false)
    private val playQueue = LinkedBlockingQueue<ByteArray>(250)

    private val inputBuf = StringBuilder()
    private val outputBuf = StringBuilder()

    private var modelQueue: List<String> = emptyList()
    private var modelIndex = 0
    private var activeSystemPrompt = ""
    private var activeToolDecls: JSONArray = JSONArray()

    val isActive: Boolean get() = running.get()

    fun start(systemPrompt: String, openAiToolDecls: JSONArray) {
        val key = settings.getSecret("gemini")
        if (key.isNullOrBlank()) {
            onFatalFallback("No Gemini API key configured.")
            return
        }
        stop()

        activeSystemPrompt = systemPrompt
        activeToolDecls = convertToolsToGemini(openAiToolDecls)

        val customLive = settings.get("voice.live_model", "").removePrefix("models/").trim()
        modelQueue = buildList {
            if (customLive.isNotBlank()) add(customLive)
            add("gemini-live-1")
            add("gemini-4-live")
            add("gemini-2.5-flash-native-audio-preview-12-2025")
            add("gemini-2.0-flash-exp")
        }.distinct()
        modelIndex = 0
        running.set(true)
        connectCurrentModel(key)
    }

    private fun convertToolsToGemini(openAiTools: JSONArray): JSONArray {
        val decls = JSONArray()
        for (i in 0 until openAiTools.length()) {
            val fn = openAiTools.optJSONObject(i)?.optJSONObject("function") ?: continue
            val d = JSONObject()
                .put("name", fn.optString("name"))
                .put("description", fn.optString("description"))
            fn.optJSONObject("parameters")?.let { d.put("parameters", it) }
            decls.put(d)
        }
        return if (decls.length() > 0) JSONArray().put(JSONObject().put("functionDeclarations", decls)) else JSONArray()
    }

    private fun connectCurrentModel(key: String) {
        if (!running.get()) return
        val model = modelQueue.getOrNull(modelIndex) ?: run {
            stop()
            onFatalFallback("No Gemini Live audio model available for this API key.")
            return
        }
        setupDone.set(false)
        onStatus("Connecting Gemini Live ($model)…")

        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$key"
        val req = Request.Builder().url(url).build()

        socket = wsHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val voiceName = settings.get("voice.gemini", "Charon").ifBlank { "Charon" }
                val setupBody = JSONObject()
                    .put("model", "models/$model")
                    .put(
                        "systemInstruction",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", activeSystemPrompt)))
                    )
                    .put(
                        "generationConfig",
                        JSONObject()
                            .put("responseModalities", JSONArray().put("AUDIO"))
                            .put(
                                "speechConfig",
                                JSONObject().put(
                                    "voiceConfig",
                                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName))
                                )
                            )
                    )
                    .put(
                        "realtimeInputConfig",
                        JSONObject().put(
                            "automaticActivityDetection",
                            JSONObject()
                                .put("prefixPaddingMs", 160)
                                .put("silenceDurationMs", 550)
                        )
                    )
                    .put("inputAudioTranscription", JSONObject())
                    .put("outputAudioTranscription", JSONObject())

                if (activeToolDecls.length() > 0) {
                    setupBody.put("tools", activeToolDecls)
                }

                webSocket.send(JSONObject().put("setup", setupBody).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(webSocket, text, model)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!running.get()) return
                val code = response?.code ?: 0
                if (!setupDone.get() && (code == 404 || code == 400 || modelIndex + 1 < modelQueue.size)) {
                    modelIndex++
                    if (modelIndex < modelQueue.size) {
                        connectCurrentModel(key)
                        return
                    }
                }
                val reason = when (code) {
                    401, 403 -> "Gemini refused the API key for Live Audio."
                    429 -> "Gemini Live free quota limit reached."
                    else -> "Gemini Live error: ${t.message ?: "HTTP $code"}"
                }
                stop()
                onFatalFallback(reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!running.get()) return
                if (!setupDone.get() && modelIndex + 1 < modelQueue.size) {
                    modelIndex++
                    connectCurrentModel(key)
                    return
                }
                stop()
                val msg = if (reason.isNotBlank()) "Gemini Live closed: $reason" else "Gemini Live session ended."
                if (code != 1000) onFatalFallback(msg) else onStatus(msg)
            }
        })
    }

    private fun handleServerMessage(ws: WebSocket, raw: String, activeModel: String) {
        runCatching {
            val root = JSONObject(raw)

            if (root.has("setupComplete")) {
                setupDone.set(true)
                settings.set("voice.live_model", activeModel)
                onStatus("Gemini Live active ($activeModel)")
                onState(true, false)
                startAudioIo()
                return
            }

            root.optJSONObject("serverContent")?.let { sc ->
                // Barge-in interruption clears queued speaker audio immediately
                if (sc.optBoolean("interrupted", false)) {
                    flushSpeaker()
                    isSpeaking.set(false)
                    onState(true, false)
                }

                sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let { chunk ->
                    inputBuf.append(chunk)
                    onTranscript("owner", inputBuf.toString().trim(), false)
                }

                sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let { chunk ->
                    outputBuf.append(chunk)
                    onTranscript("itachi", outputBuf.toString().trim(), false)
                }

                sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                    for (i in 0 until parts.length()) {
                        val p = parts.getJSONObject(i)
                        val b64 = p.optJSONObject("inlineData")?.optString("data")
                        if (!b64.isNullOrBlank()) {
                            val pcm = Base64.decode(b64, Base64.DEFAULT)
                            if (pcm.isNotEmpty()) {
                                if (!isSpeaking.getAndSet(true)) {
                                    onState(true, true)
                                }
                                playQueue.offer(pcm)
                            }
                        }
                    }
                }

                if (sc.optBoolean("turnComplete", false)) {
                    val userText = inputBuf.toString().trim()
                    val aiText = outputBuf.toString().trim()
                    inputBuf.clear()
                    outputBuf.clear()
                    if (userText.isNotEmpty()) onTranscript("owner", userText, true)
                    if (aiText.isNotEmpty()) onTranscript("itachi", aiText, true)
                }
            }

            root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
                for (i in 0 until calls.length()) {
                    val fc = calls.getJSONObject(i)
                    val id = fc.optString("id", "live_call_$i")
                    val name = fc.optString("name")
                    val argsStr = fc.optJSONObject("args")?.toString() ?: "{}"
                    scope.launch {
                        val result = runCatching { onToolCall(name, argsStr) }
                            .getOrElse { "Tool failed: ${it.message}" }
                        val resp = JSONObject().put(
                            "toolResponse",
                            JSONObject().put(
                                "functionResponses",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", id)
                                        .put("name", name)
                                        .put("response", JSONObject().put("result", result.take(5000)))
                                )
                            )
                        )
                        socket?.send(resp.toString())
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioIo() {
        startSpeakerThread()
        startMicThread()
    }

    private fun startSpeakerThread() {
        if (playThread?.isAlive == true) return
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4800)

        audioTrack = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply { play() }
        }.getOrNull()

        playThread = Thread({
            while (running.get()) {
                val chunk = try {
                    playQueue.poll(180, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }
                if (chunk == null) {
                    if (isSpeaking.getAndSet(false)) {
                        onState(true, false)
                        onLevel(0f)
                    }
                    continue
                }
                runCatching {
                    audioTrack?.write(chunk, 0, chunk.size)
                }
                onLevel(computePcmRms(chunk))
            }
        }, "itachi-live-spk").apply {
            isDaemon = true
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicThread() {
        if (micThread?.isAlive == true) return
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        }.getOrNull() ?: run {
            stop()
            onFatalFallback("Microphone hardware unavailable for Gemini Live.")
            return
        }

        audioRecord = rec
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
            }
        }
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
            }
        }

        runCatching { rec.startRecording() }.onFailure {
            stop()
            onFatalFallback("Could not start microphone for Gemini Live.")
            return
        }

        micThread = Thread({
            val buf = ByteArray(1600) // ~50 ms @ 16kHz PCM16
            while (running.get() && setupDone.get()) {
                val read = runCatching { rec.read(buf, 0, buf.size) }.getOrDefault(-1)
                if (read > 0) {
                    val rms = computePcmRms(buf, read)
                    if (!isSpeaking.get()) {
                        onLevel(rms)
                    }
                    // Skip sending near-silence echo while ITACHI is speaking on open speaker if no hardware AEC
                    val hasAec = echoCanceler?.enabled == true
                    if (!isSpeaking.get() || hasAec || rms > 0.28f) {
                        val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                        val msg = JSONObject().put(
                            "realtimeInput",
                            JSONObject().put(
                                "audio",
                                JSONObject()
                                    .put("data", b64)
                                    .put("mimeType", "audio/pcm;rate=16000")
                            )
                        )
                        socket?.send(msg.toString())
                    }
                }
            }
        }, "itachi-live-mic").apply {
            isDaemon = true
            start()
        }
    }

    private fun computePcmRms(bytes: ByteArray, length: Int = bytes.size): Float {
        if (length < 2) return 0f
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < length) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort() / 32768.0
            sum += sample * sample
            count++
            i += 2
        }
        return if (count == 0) 0f else (sqrt(sum / count) * 4.2).toFloat().coerceIn(0f, 1f)
    }

    private fun flushSpeaker() {
        playQueue.clear()
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        }
    }

    fun sendText(text: String) {
        if (!setupDone.get()) return
        val msg = JSONObject().put("realtimeInput", JSONObject().put("text", text))
        socket?.send(msg.toString())
    }

    fun stop() {
        running.set(false)
        setupDone.set(false)
        isSpeaking.set(false)
        playQueue.clear()
        inputBuf.clear()
        outputBuf.clear()
        runCatching { socket?.close(1000, "closed by owner") }
        socket = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
            audioTrack?.release()
        }
        audioTrack = null
        micThread = null
        playThread = null
        onState(false, false)
        onLevel(0f)
    }
}
