package com.itachi.android.voice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import com.itachi.android.ItachiApp
import com.itachi.android.MainActivity

/**
 * Always-On background foreground service that listens for "Hey Itachi" / "Itachi" / "হে ইতাচি" / "ইতাচি"
 * and switches ITACHI into active command mode.
 */
class ItachiVoiceService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var running = false
    private var commandModeUntil = 0L

    private val wakeRx = Regex(
        "(?i)\\b(hey\\s+itachi|ok\\s+itachi|itachi|hitachi|itaachi|hey\\s+jarvis|jarvis)\\b|(হে\\s*ইতাচি|ইতাচি|ইটাচি|হিটাচি|জারভিস|हे\\s*इताची|इताची|जार्विस)"
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createChannel()
        startForegroundSafe()
        running = true
        scheduleRestart(400L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            running = false
            (application as? ItachiApp)?.kernel?.settings?.setFlag("voice.always_on", false)
            (application as? ItachiApp)?.kernel?.refreshAll()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "ITACHI Always-On Wake Word",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps ITACHI listening for 'Hey Itachi' in the background."
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun startForegroundSafe() {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ItachiVoiceService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("ITACHI Always-On Active")
            .setContentText("Say \"Hey Itachi\" or \"ইতাচি\" to activate")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        handler.removeCallbacks(listenTask)
        if (running) {
            handler.postDelayed(listenTask, delayMs.coerceAtLeast(3000L))
        }
    }

    private val listenTask = Runnable {
        if (!running) return@Runnable
        val app = application as? ItachiApp ?: return@Runnable
        // Pause wake loop while user is actively using inline mic or ITACHI is speaking
        if (app.kernel.state.value.isListening || app.kernel.state.value.isSpeaking) {
            scheduleRestart(1500L)
            return@Runnable
        }
        startWakeRecognizer()
    }

    private fun destroyRecognizer() {
        runCatching { recognizer?.stopListening() }
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun startWakeRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            scheduleRestart(5000L)
            return
        }
        destroyRecognizer()
        val lang = (application as? ItachiApp)?.kernel?.settings?.get("voice.lang", "en-IN") ?: "en-IN"
        val rec = runCatching { SpeechRecognizer.createSpeechRecognizer(this) }.getOrNull() ?: run {
            scheduleRestart(3000L)
            return
        }
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                destroyRecognizer()
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    running = false
                    stopSelf()
                    return
                }
                val wait = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 6000L else 4000L
                scheduleRestart(wait)
            }

            override fun onResults(results: Bundle?) {
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                destroyRecognizer()
                if (spoken.isNotEmpty()) handleHeard(spoken)
                scheduleRestart(3500L)
            }

            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }
        runCatching { rec.startListening(intent) }.onFailure {
            destroyRecognizer()
            scheduleRestart(3000L)
        }
    }

    private fun handleHeard(spoken: String) {
        val app = application as? ItachiApp ?: return
        val now = System.currentTimeMillis()
        val wakeMatch = wakeRx.find(spoken)
        if (wakeMatch != null) {
            app.kernel.sounds.play("wake", 0.7f)
            val afterWake = spoken.substring(wakeMatch.range.last + 1)
                .trim(' ', ',', '.', '!', '?', '।', ':')
            // Bring ITACHI cockpit to front
            runCatching {
                startActivity(
                    Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(EXTRA_WAKE_TRIGGERED, afterWake.isEmpty())
                    }
                )
            }
            if (afterWake.isNotEmpty()) {
                app.kernel.ask(afterWake, via = "wake")
                commandModeUntil = 0L
            } else {
                commandModeUntil = now + 12_000L
                app.kernel.showNotice("Yes, sir? Listening for your command…")
                app.kernel.voice.speak("Yes, I'm listening.", app.kernel.settings.get("voice.lang", "en-IN").take(2))
            }
        } else if (now < commandModeUntil) {
            commandModeUntil = 0L
            app.kernel.ask(spoken, via = "wake")
        }
    }

    override fun onDestroy() {
        running = false
        isRunning = false
        handler.removeCallbacks(listenTask)
        destroyRecognizer()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "itachi_wake_channel"
        const val NOTIF_ID = 7701
        const val ACTION_STOP = "com.itachi.android.STOP_WAKE"
        const val EXTRA_WAKE_TRIGGERED = "wake_triggered"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, ItachiVoiceService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, ItachiVoiceService::class.java)) }
        }
    }
}
