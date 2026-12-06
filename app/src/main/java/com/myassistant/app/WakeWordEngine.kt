package com.myassistant.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.SpeechService

/**
 * Listens offline, all the time, for "Hey Teju" using a small Vosk model.
 * Nothing leaves the phone. When it hears the wake phrase it stops (to free the
 * microphone) and calls [onWake]; the assistant restarts it afterwards.
 */
class WakeWordEngine(
    private val ctx: Context,
    private val onWake: () -> Unit,
    private val onHeard: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var service: SpeechService? = null
    private var phrases: List<String> = emptyList()

    val ready get() = model != null
    val active get() = service != null

    fun load(done: (Boolean) -> Unit) {
        if (model != null) return done(true)
        val dir = ModelDownloader.modelDir(ctx) ?: return done(false)
        Thread {
            val m = try {
                LibVosk.setLogLevel(LogLevel.WARNINGS)
                Model(dir.absolutePath)
            } catch (e: Throwable) {
                null
            }
            main.post { model = m; done(m != null) }
        }.start()
    }

    fun start(phrases: List<String>) {
        val m = model ?: return
        if (service != null) return
        this.phrases = phrases
        try {
            val r = Recognizer(m, 16000f)
            recognizer = r
            service = SpeechService(r, 16000f).also { it.startListening(listener) }
        } catch (e: Exception) {
            stop()
        }
    }

    fun stop() {
        val s = service
        service = null
        if (s != null) try { s.stop(); s.shutdown() } catch (_: Exception) {}
        try { recognizer?.close() } catch (_: Exception) {}
        recognizer = null
    }

    fun release() {
        stop()
        try { model?.close() } catch (_: Exception) {}
        model = null
    }

    fun matches(text: String): Boolean {
        val t = " " + Prefs.normalize(text) + " "
        return phrases.any { it.isNotBlank() && t.contains(" $it ") }
    }

    private fun check(text: String, final: Boolean) {
        if (service == null || text.isBlank()) return
        if (final) onHeard(text)
        if (matches(text)) {
            stop()
            onHeard("✓ $text")
            onWake()
        }
    }

    private fun field(json: String?, key: String) =
        try { JSONObject(json ?: "{}").optString(key, "") } catch (e: Exception) { "" }

    private val listener = object : org.vosk.android.RecognitionListener {
        override fun onPartialResult(hypothesis: String?) = check(field(hypothesis, "partial"), false)
        override fun onResult(hypothesis: String?) = check(field(hypothesis, "text"), true)
        override fun onFinalResult(hypothesis: String?) = check(field(hypothesis, "text"), true)
        override fun onError(exception: Exception?) { stop() }
        override fun onTimeout() {}
    }
}
