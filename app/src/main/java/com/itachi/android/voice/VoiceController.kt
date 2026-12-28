package com.itachi.android.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Calm, non-spammy Android voice controller:
 * - Does NOT loop or pop up Google Speech dialog repeatedly on silence/timeout!
 * - Only opens the system voice dialog if SpeechRecognizer is truly unavailable on the device
 *   or when the user explicitly requests it.
 * - Lazy-initializes TextToSpeech ONLY when speak() is actually called (so Google TTS never steals focus!).
 */
class VoiceController(
    private val context: Context,
    private val onTranscript: (String) -> Unit,
    private val onStateChange: (listening: Boolean, speaking: Boolean) -> Unit,
    private val onError: (String) -> Unit,
    private val onFallbackDialogNeeded: ((languageTag: String) -> Unit)? = null,
    private val onErrorCode: ((Int) -> Unit)? = null,
    private val onSpeechDone: (() -> Unit)? = null
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsInitializing = false
    private var pendingSpeak: Pair<String, String>? = null
    private var activeLangTag = "en-IN"

    private val _listening = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = _listening.asStateFlow()

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private val _partialText = MutableStateFlow("")
    val partialText: StateFlow<String> = _partialText.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private fun ensureTts() {
        if (ttsReady || ttsInitializing) return
        ttsInitializing = true
        runCatching {
            tts = TextToSpeech(context) { status ->
                ttsInitializing = false
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.setSpeechRate(1.02f)
                    tts?.setPitch(0.95f)
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            _speaking.value = true
                            onStateChange(_listening.value, true)
                        }

                        override fun onDone(utteranceId: String?) {
                            _speaking.value = false
                            _rmsLevel.value = 0f
                            onStateChange(_listening.value, false)
                            onSpeechDone?.invoke()
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            _speaking.value = false
                            _rmsLevel.value = 0f
                            onStateChange(_listening.value, false)
                            onSpeechDone?.invoke()
                        }
                    })
                    pendingSpeak?.let { (txt, lg) ->
                        pendingSpeak = null
                        speakNow(txt, lg)
                    }
                }
            }
        }.onFailure {
            ttsInitializing = false
        }
    }

    fun startListening(languageTag: String = "en-IN", preferDialog: Boolean = false) {
        activeLangTag = languageTag
        mainHandler.post {
            hush()
            destroyRecognizer()

            if (preferDialog) {
                onFallbackDialogNeeded?.invoke(languageTag)
                return@post
            }

            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onError("Voice recognition service is unavailable. Type your command or install Google app.")
                return@post
            }

            _partialText.value = "Listening…"
            _listening.value = true
            onStateChange(true, _speaking.value)

            val created = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
            if (created == null) {
                _listening.value = false
                _partialText.value = ""
                onStateChange(false, _speaking.value)
                onError("Could not start microphone service.")
                return@post
            }

            recognizer = created.apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _listening.value = true
                        _partialText.value = "Speak now…"
                        onStateChange(true, _speaking.value)
                    }

                    override fun onBeginningOfSpeech() {
                        _partialText.value = "Hearing you…"
                    }

                    override fun onRmsChanged(rmsdB: Float) {
                        val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        _rmsLevel.value = norm
                    }

                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        _rmsLevel.value = 0f
                        _partialText.value = "Processing…"
                    }

                    override fun onError(error: Int) {
                        destroyRecognizer()
                        _listening.value = false
                        _partialText.value = ""
                        _rmsLevel.value = 0f
                        onStateChange(false, _speaking.value)
                        if (onErrorCode != null) {
                            onErrorCode.invoke(error)
                        } else {
                            val msg = when (error) {
                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard. Tap mic when ready."
                                SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that. Tap mic and speak clearly."
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is needed."
                                SpeechRecognizer.ERROR_NETWORK,
                                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Internet needed for voice recognition."
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Mic busy — wait a moment and tap again."
                                else -> "Voice stopped ($error). You can also type your command."
                            }
                            onError(msg)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        destroyRecognizer()
                        _listening.value = false
                        _rmsLevel.value = 0f
                        _partialText.value = ""
                        onStateChange(false, _speaking.value)
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val spoken = matches?.firstOrNull()?.trim().orEmpty()
                        if (spoken.isNotEmpty()) {
                            onTranscript(spoken)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        if (p.isNotEmpty()) _partialText.value = p
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = buildRecognizerIntent(languageTag)
            runCatching { recognizer?.startListening(intent) }.onFailure {
                destroyRecognizer()
                _listening.value = false
                _partialText.value = ""
                onStateChange(false, _speaking.value)
                onError("Could not start microphone.")
            }
        }
    }

    fun buildRecognizerIntent(languageTag: String): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 3500L)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to ITACHI")
        }
    }

    private fun destroyRecognizer() {
        runCatching { recognizer?.stopListening() }
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    fun stopListening() {
        mainHandler.post {
            destroyRecognizer()
            _listening.value = false
            _partialText.value = ""
            _rmsLevel.value = 0f
            onStateChange(false, _speaking.value)
        }
    }

    fun speak(text: String, lang: String = "en") {
        if (text.isBlank()) return
        mainHandler.post {
            if (!ttsReady) {
                pendingSpeak = text to lang
                ensureTts()
                return@post
            }
            speakNow(text, lang)
        }
    }

    private fun speakNow(text: String, lang: String) {
        val locale = when (lang) {
            "bn" -> Locale("bn", "IN")
            "hi" -> Locale("hi", "IN")
            "hinglish" -> Locale("en", "IN")
            else -> Locale("en", "US")
        }
        val avail = tts?.isLanguageAvailable(locale) ?: TextToSpeech.LANG_NOT_SUPPORTED
        if (avail >= TextToSpeech.LANG_AVAILABLE) {
            tts?.language = locale
        } else {
            tts?.language = Locale.US
        }
        val clean = text.replace(Regex("[*`#]+"), "").take(900)
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "itachi_${System.currentTimeMillis()}")
    }

    fun hush() {
        mainHandler.post {
            pendingSpeak = null
            runCatching { tts?.stop() }
            _speaking.value = false
            _rmsLevel.value = 0f
            onStateChange(_listening.value, false)
        }
    }

    fun release() {
        stopListening()
        hush()
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
    }
}
