package com.myassistant.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

/**
 * Runs in the background: listens for "Hey Teju", then listens for your command,
 * does it, and talks back. Shows a floating bubble you can also tap to talk.
 */
class AssistantService : LifecycleService(), TextToSpeech.OnInitListener, Host {

    companion object {
        const val ACTION_STOP = "com.myassistant.app.STOP"
        @Volatile var running = false
        /** The setup screen listens to this to show what the wake-word engine hears. */
        @Volatile var heardListener: ((String) -> Unit)? = null
    }

    override val ctx: Context get() = this

    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { Prefs(this) }
    private lateinit var wm: WindowManager
    private lateinit var bubble: TextView
    private lateinit var bubbleLp: WindowManager.LayoutParams
    private lateinit var handler: CommandHandler
    private lateinit var camera: CameraHelper
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var wake: WakeWordEngine? = null
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var cameraBusy = false
    private var wakeMuted = false
    private var pendingAnswer: ((String) -> Unit)? = null
    private var tone: ToneGenerator? = null

    // ---------------- lifecycle ----------------

    override fun onCreate() {
        super.onCreate()
        running = true
        startInForeground()
        wm = getSystemService(WindowManager::class.java)
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 80) } catch (e: Exception) { null }
        tts = TextToSpeech(this, this)
        camera = CameraHelper(this)
        handler = CommandHandler(this)
        showBubble()
        initWake()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) stopSelf()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        wake?.release()
        recognizer?.destroy()
        tts?.shutdown()
        tone?.release()
        handler.destroy()
        camera.stopRecording()
        if (::bubble.isInitialized) try { wm.removeView(bubble) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("assistant", "Assistant", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AssistantService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, "assistant")
            .setContentTitle("${prefs.name} is listening")
            .setContentText("Say \"Hey ${prefs.name}\" or tap the bubble")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true).build()
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (granted(Manifest.permission.CAMERA)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        ServiceCompat.startForeground(this, 1, n, types)
    }

    // ---------------- speaking ----------------

    override fun onInit(status: Int) {
        val t = tts ?: return
        if (status != TextToSpeech.SUCCESS) return
        val want = Locale.forLanguageTag(prefs.language)
        val res = t.setLanguage(want)
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) t.setLanguage(Locale.getDefault())
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { main.post { afterSpeech(utteranceId) } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { main.post { afterSpeech(utteranceId) } }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { main.post { afterSpeech(null) } }
        })
        ttsReady = true
        say("${prefs.name} is ready")
    }

    private fun afterSpeech(id: String?) {
        if (id == "ask" && pendingAnswer != null) startCommandListening()
        else resumeWakeSoon()
    }

    override fun say(text: String) {
        main.post {
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            if (ttsReady) {
                pauseWake()
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "say")
            }
        }
    }

    override fun ask(question: String, onAnswer: (String) -> Unit) {
        main.post {
            pendingAnswer = onAnswer
            Toast.makeText(this, question, Toast.LENGTH_SHORT).show()
            pauseWake()
            if (ttsReady) tts?.speak(question, TextToSpeech.QUEUE_FLUSH, null, "ask")
            else startCommandListening()
        }
    }

    private fun beep() {
        try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120) } catch (_: Exception) {}
    }

    // ---------------- wake word ----------------

    private fun initWake() {
        val engine = WakeWordEngine(
            this,
            onWake = { main.post { onWakeDetected() } },
            onHeard = { t -> heardListener?.invoke(t) },
        )
        wake = engine
        engine.load { ok ->
            updateBubble()
            if (ok) resumeWakeSoon(1500)
            else say("Tap the bubble to talk. To use Hey ${prefs.name}, download the voice model in the app.")
        }
    }

    private val resumeRunnable = Runnable {
        val w = wake ?: return@Runnable
        if (wakeMuted || listening || cameraBusy || camera.isRecording || pendingAnswer != null) return@Runnable
        if (tts?.isSpeaking == true) { resumeWakeSoon(); return@Runnable }
        if (!granted(Manifest.permission.RECORD_AUDIO)) return@Runnable
        w.start(prefs.wakePhrases())
        updateBubble()
    }

    private fun resumeWakeSoon(delayMs: Long = 500) {
        main.removeCallbacks(resumeRunnable)
        main.postDelayed(resumeRunnable, delayMs)
    }

    private fun pauseWake() {
        main.removeCallbacks(resumeRunnable)
        wake?.stop()
    }

    private fun onWakeDetected() {
        if (listening) return
        pauseWake()
        beep()
        main.postDelayed({ startCommandListening() }, 200)
    }

    // ---------------- listening for a command ----------------

    private fun startCommandListening() {
        if (listening) return
        pauseWake()
        tts?.stop()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            say("Speech recognition isn't available. Install or update the Google app.")
            return
        }
        listening = true
        updateBubble()
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onResults(results: Bundle) {
                    finishListening()
                    val list = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    heardListener?.invoke("🎤 " + (list.firstOrNull() ?: ""))
                    val answer = pendingAnswer
                    pendingAnswer = null
                    if (answer != null) answer(list.firstOrNull().orEmpty())
                    else if (list.isEmpty()) say("I didn't catch that")
                    else handler.handle(list)
                    resumeWakeSoon(800)
                }

                override fun onError(error: Int) {
                    finishListening()
                    val answer = pendingAnswer
                    pendingAnswer = null
                    when {
                        answer != null -> answer("")
                        error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                            Toast.makeText(this@AssistantService, "Didn't catch that", Toast.LENGTH_SHORT).show()
                        error == SpeechRecognizer.ERROR_CLIENT -> {}
                        else -> say("Sorry, I couldn't hear you")
                    }
                    resumeWakeSoon(800)
                }
            })
            startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.language)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            )
        }
    }

    private fun finishListening() {
        listening = false
        updateBubble()
    }

    // ---------------- camera (for the command handler) ----------------

    override suspend fun takePhoto(front: Boolean): Uri? {
        if (!granted(Manifest.permission.CAMERA)) { say("Please allow the camera in the Teju app"); return null }
        cameraBusy = true
        pauseWake()
        try {
            return camera.takePhoto(front) {
                say("Ready. 3, 2, 1")
                delay(2700)
            }
        } finally {
            cameraBusy = false
            resumeWakeSoon()
        }
    }

    override suspend fun recordVideo(front: Boolean, seconds: Int): Uri? {
        if (!granted(Manifest.permission.CAMERA)) { say("Please allow the camera in the Teju app"); return null }
        cameraBusy = true
        pauseWake()
        try {
            say("Recording for $seconds seconds. Tap the bubble to stop early.")
            delay(3200)
            tts?.stop()
            return camera.recordVideo(front, seconds) { main.post { updateBubble() } }
        } finally {
            cameraBusy = false
            updateBubble()
            resumeWakeSoon()
        }
    }

    override fun stopRecording(): Boolean = camera.stopRecording()

    // ---------------- floating bubble ----------------

    private fun showBubble() {
        bubble = TextView(this).apply {
            text = prefs.name.take(1).uppercase()
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        }
        val size = (60 * resources.displayMetrics.density).toInt()
        bubbleLp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = 20; y = 400 }

        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f
        var moved = false; var downAt = 0L
        bubble.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = bubbleLp.x; startY = bubbleLp.y; touchX = e.rawX; touchY = e.rawY
                    moved = false; downAt = SystemClock.uptimeMillis()
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - touchX).toInt(); val dy = (e.rawY - touchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    if (moved) {
                        bubbleLp.x = startX + dx; bubbleLp.y = startY + dy
                        try { wm.updateViewLayout(bubble, bubbleLp) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    if (SystemClock.uptimeMillis() - downAt > 700) toggleWakeMute() else onBubbleTap()
                }
            }
            true
        }
        try { wm.addView(bubble, bubbleLp) } catch (_: Exception) {}
        updateBubble()
    }

    private fun onBubbleTap() {
        when {
            camera.isRecording -> camera.stopRecording()
            listening -> { recognizer?.stopListening() }
            else -> { tts?.stop(); beep(); startCommandListening() }
        }
    }

    private fun toggleWakeMute() {
        wakeMuted = !wakeMuted
        if (wakeMuted) { pauseWake(); say("Hey ${prefs.name} is off. Tap me to talk.") }
        else say("Hey ${prefs.name} is on")
        updateBubble()
    }

    private fun updateBubble() {
        if (!::bubble.isInitialized) return
        val color = when {
            camera.isRecording -> "#E53935"            // red: recording video
            listening -> "#2E7D32"                     // green: listening to your command
            wakeMuted || wake?.ready != true -> "#757575" // grey: tap-to-talk only
            else -> "#6C4CF1"                          // purple: waiting for "Hey Teju"
        }
        (bubble.background as? GradientDrawable)?.setColor(Color.parseColor(color))
        bubble.alpha = if (listening) 1f else 0.85f
    }
}
